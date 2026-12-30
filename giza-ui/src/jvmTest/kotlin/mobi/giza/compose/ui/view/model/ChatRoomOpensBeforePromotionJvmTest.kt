package mobi.giza.compose.ui.view.model

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.PromotionManager
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatRoomMessagingUIState
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A room shows as soon as it is read, without waiting for its promotion offer to be worked out
 * (docs/android-performance.md, Phase 1.4). Working the offer out reaches the Marmot engine, whose
 * restore and writer lock a sync can hold for seconds; here it never finishes at all, and the
 * room must load regardless.
 */
class ChatRoomOpensBeforePromotionJvmTest {

    private val user = "a".repeat(64)
    private val roomId = "b".repeat(64)
    private val room = LocalChatRoom(
        chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = user,
            subject = "A group",
            description = null,
            initialGiftWrapPayloadId = null,
            mlsGroupState = null,
        ),
    )

    @Test
    fun `a room is loaded while its promotion offer is still being worked out`(): Unit = runBlocking {
        val watching = CompletableDeferred<Unit>()
        val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: String): LocalChatRoom? = room.takeIf { id == roomId }

            override suspend fun pendingPromotion(chatRoomId: String): PromotionManager.Offer? = awaitCancellation()

            override fun observePendingPromotion(chatRoomId: String): Flow<PromotionManager.Offer?> = flow {
                watching.complete(Unit)
                awaitCancellation()
            }
        }
        val viewModel = ChatRoomMessagingViewModel(
            chatRoomId = roomId,
            activeUserPublicKey = user,
            relayHint = null,
            initialChatRoomMessagingUIState = ChatRoomMessagingUIState.Loading,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            chatRepository = repository,
        )

        viewModel.initiateChatRoomDetail()
        // A bound on a broken build, not a wait: the flow is watched right after the room loads.
        withTimeout(10.seconds) { watching.await() }

        val state = assertIs<ChatRoomMessagingUIState.Loaded>(viewModel.chatRoomMessagingUIState)
        assertNull(state.promotionOffer, "the offer comes later, from the flow")
        viewModel.viewModelScope.cancel()
    }
}
