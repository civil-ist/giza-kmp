package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.nostr.ChatThreads

sealed interface ChatMessageListUIState {
    /**
     * A room's channel, newest first, with what the transcript derives from it worked out once,
     * where the list is built -- off the main thread -- rather than in composition on every
     * recomposition that reads it (docs/android-performance.md, Phase 2.5). The derived values
     * default to being computed from what they derive from, so a state made anywhere is whole.
     *
     * The channel holds no reply attached to a thread (Phase 2.2): [threadSummaries] counts them for
     * the chips, the open thread is read on its own, and [approvalLines] carries every approval line
     * of the room, so a prompt in a thread or older than the window still counts.
     */
    data class Loaded(
        val chatMessageList: List<LocalChatMessage>,
        /** The main channel, and the threads of any list that does hold their replies. */
        val partitioned: ChatThreads.PartitionedTranscript = ChatThreads.partitionTranscript(chatMessageList),
        /** What each thread's chip says, by lowercase root id. */
        val threadSummaries: Map<HexKey, ChatThreads.ThreadSummary> =
            partitioned.threadsByRootId.mapValues { (_, thread) -> thread.summary() },
        /** Every agent approval prompt and answer of the room, in its channel or its threads. */
        val approvalLines: List<LocalChatMessage> = emptyList(),
        /** Every agent approval prompt that has been answered, in the channel or a thread, by its key. */
        val approvalDecisions: Map<AgentApprovals.ApprovalKey, AgentApprovals.ApprovalResolution.Decided> =
            AgentApprovals.resolveDecisions(roomApprovalLinesOf(chatMessageList, approvalLines)),
        /** Ceremony and signing requests a later line answered. */
        val answeredRequests: Set<Long> = ChatMessage.answeredRequests(chatMessageList.map { it.chatMessage }),
        /** Signing requests a later line settled. */
        val settledRequests: Set<Long> = ChatMessage.settledRequests(chatMessageList.map { it.chatMessage }),
        /**
         * Whether there are older lines than these: [chatMessageList] is a window of the newest
         * lines (docs/android-performance.md, Phase 2.1), and reading back past its end widens it.
         */
        val canLoadOlder: Boolean = false,
    ): ChatMessageListUIState {
        /** The room's approval lines: the window's, and every other the room holds, once each. */
        val roomApprovalLines: List<LocalChatMessage>
            get() = roomApprovalLinesOf(chatMessageList, approvalLines)
    }

    data object Error: ChatMessageListUIState
    data object Loading: ChatMessageListUIState
}

/** The approval lines in [window] and [approvalLines] together, each row once. */
private fun roomApprovalLinesOf(window: List<LocalChatMessage>, approvalLines: List<LocalChatMessage>): List<LocalChatMessage> {
    val fromWindow = window.filter { it.chatMessage.messageType in ChatMessage.AGENT_APPROVAL_TYPES }
    if (approvalLines.isEmpty()) return fromWindow
    val seen = fromWindow.mapTo(HashSet()) { it.chatMessage.id }
    return fromWindow + approvalLines.filter { it.chatMessage.id !in seen }
}
