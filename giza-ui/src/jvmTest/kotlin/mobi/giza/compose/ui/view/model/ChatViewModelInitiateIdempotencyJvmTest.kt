package mobi.giza.compose.ui.view.model

import androidx.compose.foundation.pager.PagerState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.dao.RoomUnread
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import mobi.giza.compose.ui.view.state.ChatRoomListUIState
import mobi.giza.compose.ui.view.state.HomeScreenUIState

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelInitiateIdempotencyJvmTest {

    private val userKey = "4ffb87a974bbb52fcac737b79c295c047d91aced8923b0b858df7cad2281157f"
    private val roomId = "b472ab372af63e74683f6f3d1ad7be2de0289b24fa4408063c66b218d5228cfd"

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `ChatMessageListViewModel initiate and observeChatRoomFeed subscribe only once across repeated calls`() = runBlocking {
        val messageFeedSubscriptions = AtomicInteger(0)
        val roomListSubscriptions = AtomicInteger(0)

        val countingChatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String): Flow<List<LocalChatMessage>> = flow {
                messageFeedSubscriptions.incrementAndGet()
                emit(emptyList())
                delay(60_000)
            }

            override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = flow {
                roomListSubscriptions.incrementAndGet()
                emit(emptyList())
                delay(60_000)
            }
        }

        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = roomId,
                userPublicKey = userKey,
                subject = "Test room",
                description = null,
                mlsGroupState = "state",
            ),
            localParticipants = emptyList(),
        )
        val vm = ChatMessageListViewModel(
            initialChatMessageListUIState = ChatMessageListUIState.Loading,
            localChatRoom = room,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            chatRepository = countingChatRepo,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
        )

        repeat(10) {
            vm.initiate()
            vm.observeChatRoomFeed()
        }

        withTimeout(5_000) {
            while (messageFeedSubscriptions.get() == 0 || roomListSubscriptions.get() == 0) {
                delay(10)
            }
        }
        delay(100)

        assertEquals(1, messageFeedSubscriptions.get())
        assertEquals(1, roomListSubscriptions.get())
    }

    @Test
    fun `ChatRoomListViewModel and HomeViewModel initiate subscribe only once across repeated calls`() = runBlocking {
        val roomListSubscriptions = AtomicInteger(0)
        val unreadSubscriptions = AtomicInteger(0)
        val profileSubscriptions = AtomicInteger(0)

        val countingChatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = flow {
                roomListSubscriptions.incrementAndGet()
                emit(emptyList())
                delay(60_000)
            }

            override fun observeUnreadCounts(publicKey: String): Flow<Map<String, RoomUnread>> = flow {
                unreadSubscriptions.incrementAndGet()
                emit(emptyMap())
                delay(60_000)
            }
        }

        val countingNostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun observeProfileWithFollowing(publicKey: String): Flow<LocalProfileWithFollowing?> = flow {
                profileSubscriptions.incrementAndGet()
                emit(null)
                delay(60_000)
            }
        }

        val roomListVm = ChatRoomListViewModel(
            initialChatRoomListUIState = ChatRoomListUIState.Loading,
            publicKey = userKey,
            nostrRepository = countingNostrRepo,
            chatRepository = countingChatRepo,
        )
        val homeVm = HomeViewModel(
            activeUserPublicKey = userKey,
            initialHomeScreenUIState = HomeScreenUIState.Loading,
            nostrRepository = countingNostrRepo,
            pagerState = PagerState { 1 },
        )

        repeat(10) {
            roomListVm.initiate()
            roomListVm.observeChatRoomFeed()
            homeVm.initiate()
            homeVm.observeActiveUserProfileWithFollowing()
        }

        withTimeout(5_000) {
            while (
                roomListSubscriptions.get() == 0 ||
                unreadSubscriptions.get() == 0 ||
                profileSubscriptions.get() == 0
            ) {
                delay(10)
            }
        }
        delay(100)

        assertEquals(1, roomListSubscriptions.get())
        assertEquals(1, unreadSubscriptions.get())
        assertEquals(1, profileSubscriptions.get())
    }
}
