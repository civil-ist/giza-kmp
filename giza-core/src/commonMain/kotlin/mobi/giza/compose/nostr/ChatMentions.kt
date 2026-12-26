package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.extensions.toNpub

/**
 * NIP-27 (`nostr:npub1…` / `nostr:nprofile1…`) mention helpers for group chat.
 *
 * Messages carry standard NIP-27 tokens in their `content` and matching `["p", hex]`
 * tags on the inner `kind:9` rumor so any Nostr/Marmot client — human or agent —
 * can resolve mentions by public key rather than by mutable display names.
 */
object ChatMentions {

    /** Active `@query` span right before the composer caret. */
    data class MentionQuery(
        val startIndex: Int,
        val endIndexExclusive: Int,
        val query: String,
    )

    /** Parsed NIP-27 profile mention inside a message string. */
    data class MentionSpan(
        val startIndex: Int,
        val endIndexExclusive: Int,
        val pubkeyHex: HexKey,
    )

    private val nip27ProfileRegex = Regex(
        "nostr:(?:npub1|nprofile1)[023456789acdefghjklmnpqrstuvwxyz]+",
        RegexOption.IGNORE_CASE,
    )

    const val TRAILING_HANDLE_PUNCTUATION = ".,;:!?)]}\"'"

    /** Returns true when [content] (ignoring outer whitespace) is a standalone valid JSON object. */
    fun isStandaloneJsonObject(content: String): Boolean {
        val trimmed = content.trim()
        if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return false
        return runCatching { Json.parseToJsonElement(trimmed) is JsonObject }.getOrDefault(false)
    }

    /**
     * Returns character index ranges of fenced code blocks (backtick or tilde fences,
     * including nested or unclosed fences) and inline backtick code spans in [content].
     */
    fun protectedCodeRanges(content: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        val n = content.length
        var i = 0
        while (i < n) {
            val atLineStart = i == 0 || content[i - 1] == '\n'
            if (atLineStart) {
                var indent = 0
                while (i + indent < n && indent < 3 && content[i + indent] == ' ') {
                    indent++
                }
                val fenceStart = i + indent
                if (fenceStart < n && (content[fenceStart] == '`' || content[fenceStart] == '~')) {
                    val fenceChar = content[fenceStart]
                    var fenceLen = 0
                    while (fenceStart + fenceLen < n && content[fenceStart + fenceLen] == fenceChar) {
                        fenceLen++
                    }
                    if (fenceLen >= 3) {
                        var lineEnd = content.indexOf('\n', fenceStart + fenceLen)
                        if (lineEnd == -1) lineEnd = n
                        val info = content.substring(fenceStart + fenceLen, lineEnd)
                        val validFence = fenceChar != '`' || !info.contains('`')
                        if (validFence) {
                            var cursor = if (lineEnd < n) lineEnd + 1 else n
                            var blockEnd = n
                            while (cursor < n) {
                                var closeIndent = 0
                                while (cursor + closeIndent < n && closeIndent < 3 && content[cursor + closeIndent] == ' ') {
                                    closeIndent++
                                }
                                val closeStart = cursor + closeIndent
                                var closeLen = 0
                                while (closeStart + closeLen < n && content[closeStart + closeLen] == fenceChar) {
                                    closeLen++
                                }
                                var nextNl = content.indexOf('\n', closeStart + closeLen)
                                if (nextNl == -1) nextNl = n
                                val trailing = content.substring(closeStart + closeLen, nextNl)
                                if (closeLen >= fenceLen && trailing.all { it == ' ' || it == '\t' || it == '\r' }) {
                                    blockEnd = if (nextNl < n) nextNl + 1 else n
                                    break
                                }
                                cursor = if (nextNl < n) nextNl + 1 else n
                            }
                            ranges.add(i until blockEnd)
                            i = blockEnd
                            continue
                        }
                    }
                }
            }

            if (content[i] == '`') {
                var tickLen = 0
                while (i + tickLen < n && content[i + tickLen] == '`') {
                    tickLen++
                }
                val delimiter = "`".repeat(tickLen)
                var searchFrom = i + tickLen
                var closeIndex = -1
                while (searchFrom < n) {
                    val found = content.indexOf(delimiter, searchFrom)
                    if (found == -1) break
                    val beforeOk = found == i + tickLen || content[found - 1] != '`'
                    val afterOk = found + tickLen >= n || content[found + tickLen] != '`'
                    if (beforeOk && afterOk) {
                        closeIndex = found
                        break
                    }
                    var runEnd = found + tickLen
                    while (runEnd < n && content[runEnd] == '`') runEnd++
                    searchFrom = runEnd
                }
                if (closeIndex != -1) {
                    val spanEnd = closeIndex + tickLen
                    ranges.add(i until spanEnd)
                    i = spanEnd
                    continue
                } else {
                    i += tickLen
                    continue
                }
            }
            i++
        }
        return ranges
    }

    /**
     * Finds unambiguous plain `@handle` mentions in [text] matching exactly one active,
     * non-deleted, non-self participant's `userName` or `displayName` (case-insensitively).
     *
     * Skips fenced code blocks, inline code spans, standalone JSON objects, mid-word `@`
     * (e.g., emails), ambiguous handles shared by multiple members, and existing NIP-27 tokens.
     * When [requireTrailingBoundary] is true, only resolves tokens followed by whitespace
     * or trailing punctuation so typing a prefix does not convert mid-word.
     */
    fun findResolvableHandleMentions(
        text: CharSequence,
        participants: List<LocalParticipant>,
        activeUserPublicKey: HexKey,
        requireTrailingBoundary: Boolean = false,
    ): List<MentionSpan> {
        val raw = text.toString()
        if (raw.isEmpty() || '@' !in raw) return emptyList()
        if (isStandaloneJsonObject(raw)) return emptyList()

        val handleCandidates = linkedMapOf<String, MutableSet<HexKey>>()
        for (member in participants) {
            if (member.participant.deletedAt != null) continue
            val pubkey = member.participant.participantPublicKey.lowercase()
            if (pubkey.equals(activeUserPublicKey, ignoreCase = true)) continue
            val profile = member.profile ?: continue
            val handles = listOfNotNull(profile.userName?.trim(), profile.displayName?.trim())
                .filter { it.isNotEmpty() && it.none(Char::isWhitespace) }
            for (handle in handles) {
                handleCandidates.getOrPut(handle.lowercase()) { linkedSetOf() }.add(pubkey)
            }
        }
        val uniqueHandles = handleCandidates
            .filterValues { it.size == 1 }
            .mapValues { it.value.first() }
        if (uniqueHandles.isEmpty()) return emptyList()

        val protectedRanges = protectedCodeRanges(raw)
        val existingNip27 = findMentionSpans(raw)
        val spans = mutableListOf<MentionSpan>()
        val n = raw.length
        var i = 0
        while (i < n) {
            if (raw[i] == '@' && (i == 0 || raw[i - 1].isWhitespace())) {
                var runEnd = i + 1
                while (runEnd < n && !raw[runEnd].isWhitespace()) {
                    runEnd++
                }
                if (runEnd > i + 1) {
                    var candidateEnd = runEnd
                    var matchedPubkey: HexKey? = null
                    while (candidateEnd > i + 1) {
                        val candidate = raw.substring(i + 1, candidateEnd).lowercase()
                        val hit = uniqueHandles[candidate]
                        if (hit != null) {
                            matchedPubkey = hit
                            break
                        }
                        if (raw[candidateEnd - 1] !in TRAILING_HANDLE_PUNCTUATION) {
                            break
                        }
                        candidateEnd--
                    }
                    if (matchedPubkey != null) {
                        val boundaryOk = !requireTrailingBoundary || (
                            candidateEnd < n && (
                                raw[candidateEnd].isWhitespace() ||
                                    raw[candidateEnd] in TRAILING_HANDLE_PUNCTUATION
                                )
                            )
                        val overlapsProtected = protectedRanges.any { range ->
                            i <= range.last && (candidateEnd - 1) >= range.first
                        }
                        val overlapsNip27 = existingNip27.any { existing ->
                            i < existing.endIndexExclusive && candidateEnd > existing.startIndex
                        }
                        if (boundaryOk && !overlapsProtected && !overlapsNip27) {
                            spans.add(
                                MentionSpan(
                                    startIndex = i,
                                    endIndexExclusive = candidateEnd,
                                    pubkeyHex = matchedPubkey,
                                )
                            )
                        }
                    }
                    i = runEnd
                    continue
                }
            }
            i++
        }
        return spans
    }

    /**
     * Returns the active `@query` immediately preceding [cursor] if `@` begins the
     * string or follows whitespace and no whitespace separates `@` from [cursor].
     * Mid-word `@` (such as email addresses) returns null.
     */
    fun activeMentionQuery(text: CharSequence, cursor: Int): MentionQuery? {
        if (cursor <= 0 || cursor > text.length) return null
        var index = cursor - 1
        while (index >= 0) {
            val ch = text[index]
            if (ch == '@') {
                val precededByBoundary = index == 0 || text[index - 1].isWhitespace()
                if (!precededByBoundary) return null
                val query = text.subSequence(index + 1, cursor).toString()
                return MentionQuery(
                    startIndex = index,
                    endIndexExclusive = cursor,
                    query = query,
                )
            }
            if (ch.isWhitespace()) return null
            index--
        }
        return null
    }

    /**
     * Filters active room members eligible for `@` mention autocomplete:
     * excludes self and soft-deleted rows, then matches [query] case-insensitively
     * against display name, username, NIP-05, human-readable fallback, or pubkey prefix.
     */
    fun filterCandidates(
        participants: List<LocalParticipant>,
        activeUserPublicKey: HexKey,
        query: String,
    ): List<LocalParticipant> {
        val needle = query.trim().lowercase()
        return participants
            .asSequence()
            .filter { it.participant.deletedAt == null }
            .filterNot { it.participant.participantPublicKey.equals(activeUserPublicKey, ignoreCase = true) }
            .distinctBy { it.participant.participantPublicKey.lowercase() }
            .filter { candidate ->
                if (needle.isEmpty()) return@filter true
                val profile = candidate.profile
                val pubkey = candidate.participant.participantPublicKey.lowercase()
                val fields = listOfNotNull(
                    profile?.displayName,
                    profile?.userName,
                    profile?.nip05,
                    profile?.humanReadableNameOrPubkey(),
                )
                fields.any { it.lowercase().contains(needle) } || pubkey.startsWith(needle)
            }
            .sortedBy { candidate ->
                val name = candidate.profile?.humanReadableNameOrPubkey()?.lowercase()
                    ?: candidate.participant.participantPublicKey.lowercase()
                // Exact prefix matches first, then alphabetical.
                val rank = if (needle.isNotEmpty() && name.startsWith(needle)) "0" else "1"
                "$rank$name"
            }
            .toList()
    }

    /** Canonical NIP-27 token inserted into the composer for [pubkeyHex]. */
    fun formatMentionToken(pubkeyHex: HexKey): String =
        "nostr:${pubkeyHex.hexToByteArray().toNpub()}"

    /** Finds all valid NIP-27 profile mentions in [text], ordered by [MentionSpan.startIndex]. */
    fun findMentionSpans(text: CharSequence): List<MentionSpan> {
        val spans = mutableListOf<MentionSpan>()
        for (match in nip27ProfileRegex.findAll(text)) {
            val entity = runCatching { Nip19Parser.parseAll(match.value).firstOrNull() }.getOrNull()
            val hex = when (entity) {
                is NPub -> entity.hex.lowercase()
                is NProfile -> entity.hex.lowercase()
                else -> null
            } ?: continue
            spans.add(
                MentionSpan(
                    startIndex = match.range.first,
                    endIndexExclusive = match.range.last + 1,
                    pubkeyHex = hex,
                )
            )
        }
        return spans
    }

    /** Deduplicated, in-order hex pubkeys mentioned via NIP-27 tokens in [text]. */
    fun extractMentionedPubKeys(text: CharSequence): List<HexKey> =
        findMentionSpans(text).map { it.pubkeyHex }.distinct()

    /**
     * Replaces NIP-27 profile tokens (`nostr:npub1…` / `nostr:nprofile1…`) with
     * plain-text `@name` strings for room list previews and notifications.
     */
    fun replaceMentionsPlainText(
        text: String,
        resolveName: (HexKey) -> String,
    ): String {
        val spans = findMentionSpans(text)
        if (spans.isEmpty()) return text
        return buildString(text.length) {
            var cursor = 0
            for (span in spans) {
                if (span.startIndex > cursor) {
                    append(text, cursor, span.startIndex)
                }
                append('@')
                append(resolveName(span.pubkeyHex))
                cursor = span.endIndexExclusive
            }
            if (cursor < text.length) {
                append(text, cursor, text.length)
            }
        }
    }

    /**
     * Builds `["p", <hex>, ...]` tags for all NIP-27 profile mentions in [text],
     * attaching a normalized relay hint when [relayHintFor] provides one.
     */
    fun assembleMentionTags(
        text: CharSequence,
        relayHintFor: (HexKey) -> String? = { null },
    ): Array<Array<String>> =
        extractMentionedPubKeys(text)
            .map { pubkey ->
                val relay = relayHintFor(pubkey)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { RelayUrlNormalizer.normalizeOrNull(it) }
                PTag.assemble(pubkey, relay)
            }
            .toTypedArray()
}
