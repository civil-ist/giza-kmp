package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage

/**
 * Pure domain helpers for inline quoted replies, Element-style consecutive message grouping,
 * quote preview formatting, and in-room message search across Marmot MLS and NIP-17 rooms.
 *
 * Inline quoted replies use NIP-10 `["e", <64-hex-event-id>, "", "reply"]` tags, kept strictly
 * orthogonal to Slack-style `"root"` thread markers so inline quotes never hijack thread views.
 */
object ChatReplies {
    const val GROUP_WINDOW_SECONDS = 300L
    const val DEFAULT_PREVIEW_MAX_CHARS = 140
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val WHITESPACE_RUN_REGEX = Regex("\\s+")

    /** Validates and normalizes a 64-character hex event ID, or returns null. */
    fun normalizeEventIdOrNull(eventId: HexKey?): HexKey? =
        eventId?.trim()?.takeIf { HEX_64_REGEX.matches(it) }?.lowercase()

    /** Builds NIP-10 `reply` tag array when replying inline, or empty otherwise. */
    fun assembleReplyTags(replyToEventId: HexKey?): Array<Array<String>> {
        val normalized = normalizeEventIdOrNull(replyToEventId) ?: return emptyArray()
        return arrayOf(arrayOf("e", normalized, "", "reply"))
    }

    /**
     * Extracts the inline quoted-reply target event ID from a chat rumor's tags:
     * 1. First explicit `["e", <64-hex>, ..., "reply"]`.
     * 2. Otherwise, when [allowUnmarked] is true and NO `e` tag carries a `"root"` marker,
     *    the first unmarked `["e", <64-hex>]` (used on NIP-17 DMs where unmarked `e` tags cite a replied message).
     */
    fun extractReplyTargetEventId(
        tags: Array<Array<String>>,
        allowUnmarked: Boolean = false,
    ): HexKey? {
        var hasRootMarker = false
        var firstUnmarked: HexKey? = null
        for (tag in tags) {
            if (tag.isEmpty() || tag[0] != "e" || tag.size < 2) continue
            val normalized = normalizeEventIdOrNull(tag[1]) ?: continue
            val marker = tag.getOrNull(3)?.trim()
            when {
                marker == "reply" -> return normalized
                marker == "root" -> hasRootMarker = true
                marker.isNullOrEmpty() && firstUnmarked == null -> firstUnmarked = normalized
            }
        }
        return if (allowUnmarked && !hasRootMarker) firstUnmarked else null
    }

    /** Whether [message] is a standard conversational message with a protocol ID eligible for inline quoting. */
    fun canReplyInline(message: ChatMessage): Boolean =
        message.messageType == ChatMessage.TYPE_MESSAGE &&
            ChatReactions.targetEventIdFor(message) != null

    /** Formats [content] for a single-line or compact quote banner / quote card, resolving NIP-27 mentions. */
    fun formatQuotePreview(
        content: String,
        resolveName: (HexKey) -> String,
        maxChars: Int = DEFAULT_PREVIEW_MAX_CHARS,
    ): String {
        val withMentions = resolveMentionsPlain(content, resolveName)
        val collapsed = WHITESPACE_RUN_REGEX.replace(withMentions.trim(), " ")
        if (collapsed.length <= maxChars || maxChars <= 1) return collapsed
        return collapsed.take(maxChars - 1).trimEnd() + "…"
    }

    /**
     * Returns `true` when [current] should visually coalesce with [previousOlder] (the chronologically
     * immediately preceding entry in the transcript): same author, same side, ordinary messages within
     * [GROUP_WINDOW_SECONDS], same thread scope, and neither carrying a reply quote block.
     */
    fun isGroupedContinuation(
        current: ChatMessage,
        previousOlder: ChatMessage?,
    ): Boolean {
        if (previousOlder == null) return false
        if (current.messageType != ChatMessage.TYPE_MESSAGE || previousOlder.messageType != ChatMessage.TYPE_MESSAGE) {
            return false
        }
        if (current.isUserMessage != previousOlder.isUserMessage) return false
        if (!current.senderPublicKey.equals(previousOlder.senderPublicKey, ignoreCase = true)) return false
        if (current.replyToEventId != null || current.replyToMessageId != null) return false
        if (previousOlder.replyToEventId != null || previousOlder.replyToMessageId != null) return false
        if (current.threadRootEventId?.lowercase() != previousOlder.threadRootEventId?.lowercase()) return false
        val deltaSeconds = (current.createdAt - previousOlder.createdAt).inWholeSeconds
        return deltaSeconds in 0..GROUP_WINDOW_SECONDS
    }

    /** A search match inside the room transcript, pointing to its collapsed list entry. */
    data class SearchMatch(
        val entryIndex: Int,
        val entryStableKey: Long,
        val messageId: Long,
        val insideEarlierNoticeRun: Boolean,
    )

    /** Case-insensitive in-room search match over resolved content, a link preview's title, or the sender's name. */
    fun matchesSearchQuery(
        message: LocalChatMessage,
        query: String,
        resolveName: (HexKey) -> String,
    ): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return false
        val resolvedText = resolveMentionsPlain(message.chatMessage.content, resolveName)
        if (resolvedText.contains(needle, ignoreCase = true)) return true
        // What the card under the message says is part of what a reader saw there.
        // docs/link-previews.md, Phase 6.
        if (message.linkPreview?.title?.contains(needle, ignoreCase = true) == true) return true
        val senderName = message.profile?.humanReadableNameOrPubkey()
            ?: resolveName(message.chatMessage.senderPublicKey)
        return senderName.contains(needle, ignoreCase = true)
    }

    /**
     * Collects matches across newest-first [entries] (both standalone messages and collapsed
     * [AgentNotices.TranscriptDisplayEntry.AgentNoticeRun] entries), returning them in chronological
     * oldest-first order (`1 of N` = oldest, `N of N` = newest).
     */
    fun findSearchMatches(
        entries: List<AgentNotices.TranscriptDisplayEntry>,
        query: String,
        resolveName: (HexKey) -> String,
    ): List<SearchMatch> {
        if (query.trim().isEmpty() || entries.isEmpty()) return emptyList()
        val matches = ArrayList<SearchMatch>()
        for (entryIndex in entries.indices.reversed()) {
            when (val entry = entries[entryIndex]) {
                is AgentNotices.TranscriptDisplayEntry.Single -> {
                    if (matchesSearchQuery(entry.message, query, resolveName)) {
                        matches += SearchMatch(
                            entryIndex = entryIndex,
                            entryStableKey = entry.stableKey,
                            messageId = entry.message.chatMessage.id,
                            insideEarlierNoticeRun = false,
                        )
                    }
                }
                is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun -> {
                    for (earlierMsg in entry.earlier.asReversed()) {
                        if (matchesSearchQuery(earlierMsg, query, resolveName)) {
                            matches += SearchMatch(
                                entryIndex = entryIndex,
                                entryStableKey = entry.stableKey,
                                messageId = earlierMsg.chatMessage.id,
                                insideEarlierNoticeRun = true,
                            )
                        }
                    }
                    if (matchesSearchQuery(entry.latest, query, resolveName)) {
                        matches += SearchMatch(
                            entryIndex = entryIndex,
                            entryStableKey = entry.stableKey,
                            messageId = entry.latest.chatMessage.id,
                            insideEarlierNoticeRun = false,
                        )
                    }
                }
            }
        }
        return matches
    }

    /** Keeps the reader anchored on [anchoredMessageId] when [matches] changes, defaulting to newest match. */
    fun resolveSearchMatchIndex(
        matches: List<SearchMatch>,
        anchoredMessageId: Long?,
    ): Int {
        if (matches.isEmpty()) return 0
        if (anchoredMessageId != null) {
            val anchoredIdx = matches.indexOfFirst { it.messageId == anchoredMessageId }
            if (anchoredIdx >= 0) return anchoredIdx
        }
        return matches.lastIndex
    }

    /** Steps within [matches] wrapping at both ends (`delta = -1` for older, `+1` for newer). */
    fun stepSearchMatch(
        matches: List<SearchMatch>,
        currentIndex: Int,
        delta: Int,
    ): Int {
        if (matches.isEmpty()) return 0
        val safeCurrent = currentIndex.coerceIn(matches.indices)
        return ((safeCurrent + delta) % matches.size + matches.size) % matches.size
    }

    /**
     * Counts newly arrived visible messages since the reader left bottom, using both seen IDs and
     * an arrival floor so collapsed runs, deletions, and older history paging in never drift the badge.
     *
     * The floor is a row id, which follows arrival, not a time: a line is dated when it was sent
     * (docs/message-timestamps.md), so one that arrives late lands above the reader with an older
     * time and is still new to them -- the read marks count it the same way.
     */
    fun countUnreadSinceBaseline(
        visibleMessages: List<LocalChatMessage>,
        baselineMessageIds: Set<Long>,
        baselineNewestId: Long?,
    ): Int {
        if (visibleMessages.isEmpty()) return 0
        return visibleMessages.count { item ->
            val msg = item.chatMessage
            msg.id !in baselineMessageIds &&
                (baselineNewestId == null || msg.id > baselineNewestId)
        }
    }

    private fun resolveMentionsPlain(
        content: String,
        resolveName: (HexKey) -> String,
    ): String {
        if (ChatMentions.isStandaloneJsonObject(content)) return content
        val spans = ChatMentions.findMentionSpans(content)
        if (spans.isEmpty()) return content
        val protectedRanges = ChatMentions.protectedCodeRanges(content)
        val replaceableSpans = if (protectedRanges.isEmpty()) {
            spans
        } else {
            spans.filter { span ->
                protectedRanges.none { range ->
                    span.startIndex <= range.last && (span.endIndexExclusive - 1) >= range.first
                }
            }
        }
        if (replaceableSpans.isEmpty()) return content
        return buildString(content.length) {
            var cursor = 0
            for (span in replaceableSpans) {
                if (span.startIndex > cursor) {
                    append(content, cursor, span.startIndex)
                }
                append('@')
                append(resolveName(span.pubkeyHex))
                cursor = span.endIndexExclusive
            }
            if (cursor < content.length) {
                append(content, cursor, content.length)
            }
        }
    }
}
