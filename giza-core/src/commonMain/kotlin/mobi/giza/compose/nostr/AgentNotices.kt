package mobi.giza.compose.nostr

import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage

/**
 * Structured wire decoding, display normalization, and consecutive-run collapsing for
 * Hermes / agent system notices carried on standard `kind:9` (`ChatEvent.KIND`) rumors.
 *
 * Wire tag: `["giza-notice", "<category>"]` where `<category>` is one of:
 * - `"lifecycle"` — gateway online / shutting down notices
 * - `"progress"` — working heartbeats, provider retry/backoff ticks
 * - `"warning"` — inactivity notices, interrupted turns, non-fatal warnings
 *
 * Backward-compatible: clients unaware of `giza-notice` ignore the tag and render plain text.
 * Unknown or missing tag values fall back to ordinary `ChatMessage.TYPE_MESSAGE`.
 */
object AgentNotices {
    const val TAG_NAME = "giza-notice"
    const val KIND_LIFECYCLE = "lifecycle"
    const val KIND_PROGRESS = "progress"
    const val KIND_WARNING = "warning"

    private val LEADING_STATUS_PREFIXES = listOf(
        "♻️", "♻",
        "☤",
        "⚠️", "⚠",
        "⏳", "⌛",
        "🔄",
        "🛑",
    )

    /** Maps a rumor's `giza-notice` tag to its [ChatMessage] type constant, or null if untagged/unknown. */
    fun extractNoticeMessageType(tags: Array<Array<String>>): String? {
        for (tag in tags) {
            if (tag.size >= 2 && tag[0] == TAG_NAME) {
                return when (tag[1].trim().lowercase()) {
                    KIND_LIFECYCLE -> ChatMessage.TYPE_AGENT_LIFECYCLE
                    KIND_PROGRESS -> ChatMessage.TYPE_AGENT_PROGRESS
                    KIND_WARNING -> ChatMessage.TYPE_AGENT_WARNING
                    else -> null
                }
            }
        }
        return null
    }

    /**
     * Strips redundant leading status emojis (e.g. `♻️`, `⚠️`, `⏳`) at display time so compact
     * notice rows rendered with Material icons do not show double icons, while keeping persisted
     * `ChatMessage.content` untouched.
     */
    fun stripLeadingStatusEmoji(content: String): String {
        var trimmed = content.trimStart()
        var changed = true
        while (changed) {
            changed = false
            for (prefix in LEADING_STATUS_PREFIXES) {
                if (trimmed.startsWith(prefix)) {
                    trimmed = trimmed.removePrefix(prefix).trimStart()
                    changed = true
                    break
                }
            }
        }
        return trimmed.ifEmpty { content.trim() }
    }

    sealed interface TranscriptDisplayEntry {
        val stableKey: Long

        data class Single(val message: LocalChatMessage) : TranscriptDisplayEntry {
            override val stableKey: Long get() = message.chatMessage.id
        }

        /**
         * A consecutive run of >= 2 agent system notices from the same sender, collapsed to
         * [latest] with [earlier] expandable on demand.
         *
         * [earlier] keeps the caller's ordering: newest first when `newestFirst` is set, as both the
         * room's transcript and the thread are, being `reverseLayout = true` lists; oldest first
         * otherwise.
         */
        data class AgentNoticeRun(
            val latest: LocalChatMessage,
            val earlier: List<LocalChatMessage>,
        ) : TranscriptDisplayEntry {
            override val stableKey: Long get() = latest.chatMessage.id
        }
    }

    /**
     * Collapses consecutive [ChatMessage.AGENT_NOTICE_TYPES] rows authored by the same
     * `senderPublicKey` into a single [TranscriptDisplayEntry.AgentNoticeRun] showing the
     * newest notice with older consecutive notices expandable.
     *
     * Runs of size 1 remain [TranscriptDisplayEntry.Single] so no expand affordance is drawn.
     */
    fun collapseConsecutiveAgentNotices(
        messages: List<LocalChatMessage>,
        newestFirst: Boolean,
    ): List<TranscriptDisplayEntry> {
        if (messages.isEmpty()) return emptyList()
        val result = ArrayList<TranscriptDisplayEntry>(messages.size)
        var i = 0
        while (i < messages.size) {
            val first = messages[i]
            if (first.chatMessage.messageType !in ChatMessage.AGENT_NOTICE_TYPES) {
                result += TranscriptDisplayEntry.Single(first)
                i += 1
                continue
            }
            val sender = first.chatMessage.senderPublicKey
            var j = i + 1
            while (
                j < messages.size &&
                messages[j].chatMessage.messageType in ChatMessage.AGENT_NOTICE_TYPES &&
                messages[j].chatMessage.senderPublicKey == sender
            ) {
                j += 1
            }
            val runSize = j - i
            if (runSize == 1) {
                result += TranscriptDisplayEntry.Single(first)
            } else if (newestFirst) {
                // Index i is newest, i+1..j-1 are older (newest-first).
                result += TranscriptDisplayEntry.AgentNoticeRun(
                    latest = messages[i],
                    earlier = messages.subList(i + 1, j),
                )
            } else {
                // Index j-1 is newest, i..j-2 are older (chronological oldest-first).
                result += TranscriptDisplayEntry.AgentNoticeRun(
                    latest = messages[j - 1],
                    earlier = messages.subList(i, j - 1),
                )
            }
            i = j
        }
        return result
    }
}
