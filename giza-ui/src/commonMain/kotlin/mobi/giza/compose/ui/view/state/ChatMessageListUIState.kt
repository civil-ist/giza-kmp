package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.nostr.ChatThreads

sealed interface ChatMessageListUIState {
    /**
     * A room's messages, newest first, with what the transcript and its threads derive from them
     * worked out once, where the list is built -- off the main thread -- rather than in composition
     * on every recomposition that reads them (docs/android-performance.md, Phase 2.5). The derived
     * values default to being computed from [chatMessageList], so a state made anywhere is whole.
     */
    data class Loaded(
        val chatMessageList: List<LocalChatMessage>,
        /** The main channel and each thread's bucket. */
        val partitioned: ChatThreads.PartitionedTranscript = ChatThreads.partitionTranscript(chatMessageList),
        /** Every agent approval prompt that has been answered, by its key. */
        val approvalDecisions: Map<AgentApprovals.ApprovalKey, AgentApprovals.ApprovalResolution.Decided> =
            AgentApprovals.resolveDecisions(chatMessageList),
        /** Ceremony and signing requests a later line answered. */
        val answeredRequests: Set<Long> = ChatMessage.answeredRequests(chatMessageList.map { it.chatMessage }),
        /** Signing requests a later line settled. */
        val settledRequests: Set<Long> = ChatMessage.settledRequests(chatMessageList.map { it.chatMessage }),
        /**
         * Whether there are older lines than these: [chatMessageList] is a window of the newest
         * lines (docs/android-performance.md, Phase 2.1), and reading back past its end widens it.
         */
        val canLoadOlder: Boolean = false,
    ): ChatMessageListUIState

    data object Error: ChatMessageListUIState
    data object Loading: ChatMessageListUIState
}
