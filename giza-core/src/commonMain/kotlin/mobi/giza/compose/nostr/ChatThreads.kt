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

        /** What the channel's chip under the root says about this thread. */
        fun summary(): ThreadSummary = ThreadSummary(replyCount, noticeCount, lastReplyAt)
    }

    /**
     * What the channel shows of a thread under its root, without its replies: counted in SQL for a
     * room's threads (docs/android-performance.md, Phase 2.2), or read off a [ThreadData].
     */
    data class ThreadSummary(
        val replyCount: Int,
        val noticeCount: Int,
        val lastReplyAt: Instant,
    )

    /**
     * The kinds of line that attach to a thread as replies; any other line naming a root stays in
     * the channel. [partitionTranscript] and the transcript's SQL apply the same rule.
     */
    val ATTACHABLE_TYPES: Set<String> =
        setOf(ChatMessage.TYPE_MESSAGE) + ChatMessage.AGENT_NOTICE_TYPES + ChatMessage.AGENT_APPROVAL_TYPES

    /** The kinds of attached line that are not counted as conversational replies. */
    val NON_REPLY_TYPES: Set<String> = ChatMessage.AGENT_NOTICE_TYPES + ChatMessage.TYPE_AGENT_APPROVAL_REPLY

    /**
     * The thread under [rootId] from its own rows -- its root and its replies, as the thread query
     * reads them -- by the same rule [partitionTranscript] attaches replies with. Null when the root
     * is not among them.
     */
    fun threadFrom(rootId: HexKey, rows: List<LocalChatMessage>): ThreadData? {
        val normalizedRoot = normalizeEventIdOrNull(rootId) ?: return null
        val root = rows.firstOrNull { item ->
            item.chatMessage.threadRootEventId == null &&
                item.chatMessage.messageType == ChatMessage.TYPE_MESSAGE &&
                normalizeEventIdOrNull(item.chatMessage.marmotInnerEventId) == normalizedRoot
        } ?: return null
        val replies = rows
            .filter { item ->
                val msg = item.chatMessage
                normalizeEventIdOrNull(msg.threadRootEventId) == normalizedRoot &&
                    msg.messageType in ATTACHABLE_TYPES &&
                    normalizeEventIdOrNull(msg.marmotInnerEventId) != normalizedRoot
            }
            .sortedWith(compareBy<LocalChatMessage>({ it.chatMessage.createdAt }, { it.chatMessage.id }))
        return ThreadData(
            root = root,
            replies = replies,
            lastReplyAt = replies.lastOrNull()?.chatMessage?.createdAt ?: root.chatMessage.createdAt,
        )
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
                msg.messageType in ATTACHABLE_TYPES &&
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
