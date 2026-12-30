package mobi.giza.compose.nostr

import mobi.giza.compose.diagnostics.traceSection
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage

/**
 * Slack-style thread tag encoding, decoding, and transcript partitioning for
 * Marmot MLS `kind:9` (`ChatEvent.KIND`) group chat messages.
 *
 * Wire format uses standard NIP-10 root event markers:
 * `["e", <64-hex-root-event-id>, "", "root"]`
 *
 * Backward-compatibility: clients that do not understand thread tags ignore the
 * `e` tag and render replies linearly in the main room stream. Late joiners who
 * do not hold the pre-join root message still see replies in the main stream
 * rather than having orphan replies silently hidden.
 */
object ChatThreads {
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    /** Validates and normalizes a 64-character hex event ID, or returns null. */
    fun normalizeEventIdOrNull(eventId: HexKey?): HexKey? =
        eventId?.trim()?.takeIf { HEX_64_REGEX.matches(it) }?.lowercase()

    /** Builds the NIP-10 `root` tag array for a thread reply, or empty if not threaded. */
    fun assembleThreadTags(threadRootEventId: HexKey?): Array<Array<String>> {
        val normalized = normalizeEventIdOrNull(threadRootEventId) ?: return emptyArray()
        return arrayOf(arrayOf("e", normalized, "", "root"))
    }

    /**
     * Extracts the NIP-10 `root` event ID from a `kind:9` rumor's tags.
     * Only accepts an explicit `"root"` marker with a valid 64-hex event ID.
     */
    fun extractThreadRootEventId(tags: Array<Array<String>>): HexKey? {
        for (tag in tags) {
            if (tag.size >= 4 && tag[0] == "e" && tag[3] == "root") {
                val normalized = normalizeEventIdOrNull(tag[1])
                if (normalized != null) return normalized
            }
        }
        return null
    }

    data class ThreadData(
        val root: LocalChatMessage,
        /** Chronological (oldest-first) replies for natural top-to-bottom thread reading. */
        val replies: List<LocalChatMessage>,
        val lastReplyAt: Instant,
    ) {
        /** Count of ordinary conversational replies (excluding compact agent status notices and approval receipts). */
        val replyCount: Int
            get() = replies.count {
                it.chatMessage.messageType !in ChatMessage.AGENT_NOTICE_TYPES &&
                    it.chatMessage.messageType != ChatMessage.TYPE_AGENT_APPROVAL_REPLY
            }

        /** Count of compact agent system notices attached to this thread. */
        val noticeCount: Int
            get() = replies.size - replyCount
    }

    data class PartitionedTranscript(
        /**
         * Top-level channel items (preserving the input's newest-first order for
         * `reverseLayout = true` main transcript rendering). Orphan replies whose
         * root is absent locally remain visible here so late joiners never lose messages.
         */
        val mainMessages: List<LocalChatMessage>,
        /** Keyed by lowercase root `marmotInnerEventId`. */
        val threadsByRootId: Map<HexKey, ThreadData>,
    )

    /**
     * Partitions a room's full message list (newest-first) into main-channel messages
     * and thread buckets keyed by root `marmotInnerEventId`.
     */
    fun partitionTranscript(messages: List<LocalChatMessage>): PartitionedTranscript = traceSection("partitionTranscript") {
        val rootsById = linkedMapOf<HexKey, LocalChatMessage>()
        for (item in messages) {
            val msg = item.chatMessage
            if (msg.threadRootEventId == null && msg.messageType == "message") {
                val innerId = normalizeEventIdOrNull(msg.marmotInnerEventId)
                if (innerId != null && innerId !in rootsById) {
                    rootsById[innerId] = item
                }
            }
        }

        val repliesByRoot = linkedMapOf<HexKey, MutableList<LocalChatMessage>>()
        val mainMessages = ArrayList<LocalChatMessage>(messages.size)

        for (item in messages) {
            val msg = item.chatMessage
            val rootId = normalizeEventIdOrNull(msg.threadRootEventId)
            val ownId = normalizeEventIdOrNull(msg.marmotInnerEventId)
            val isAttachedReply = rootId != null &&
                (
                    msg.messageType == ChatMessage.TYPE_MESSAGE ||
                        msg.messageType in ChatMessage.AGENT_NOTICE_TYPES ||
                        msg.messageType in ChatMessage.AGENT_APPROVAL_TYPES
                    ) &&
                rootId != ownId &&
                rootId in rootsById

            if (isAttachedReply) {
                repliesByRoot.getOrPut(rootId) { mutableListOf() }.add(item)
            } else {
                mainMessages.add(item)
            }
        }

        val threadsByRootId = linkedMapOf<HexKey, ThreadData>()
        for ((rootId, newestFirstReplies) in repliesByRoot) {
            val root = rootsById[rootId] ?: continue
            val chronological = newestFirstReplies.sortedWith(
                compareBy<LocalChatMessage>(
                    { it.chatMessage.createdAt },
                    { it.chatMessage.id },
                )
            )
            val lastReplyAt = chronological.last().chatMessage.createdAt
            threadsByRootId[rootId] = ThreadData(
                root = root,
                replies = chronological,
                lastReplyAt = lastReplyAt,
            )
        }

        return PartitionedTranscript(
            mainMessages = mainMessages,
            threadsByRootId = threadsByRootId,
        )
    }

    /** Whether a message can have a thread started on it in this room. */
    fun canStartThread(
        isMlsGroup: Boolean,
        message: ChatMessage,
    ): Boolean = isMlsGroup &&
        message.messageType == "message" &&
        message.threadRootEventId == null &&
        normalizeEventIdOrNull(message.marmotInnerEventId) != null
}
