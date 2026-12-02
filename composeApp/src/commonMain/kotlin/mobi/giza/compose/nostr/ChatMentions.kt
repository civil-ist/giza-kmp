package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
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
