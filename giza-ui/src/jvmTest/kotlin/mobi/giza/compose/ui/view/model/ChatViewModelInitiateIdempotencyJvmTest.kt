package mobi.giza.compose.ui.view.model

import androidx.compose.foundation.pager.PagerState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.dao.RoomUnread
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.ChatRoomLastMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.nostr.MemberProfileSync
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
            override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>> = flow {
                messageFeedSubscriptions.incrementAndGet()
                emit(emptyList())
                delay(60_000)
            }

            override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = observeChatRoomListByPublicKey(publicKey)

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
            override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = observeChatRoomListByPublicKey(publicKey)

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

    @Test
    fun `ChatRoomListViewModel survives mention profile flow failure and retries failed mention enqueue`() = runBlocking {
        val mentionedKey = "9".repeat(64)
        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = roomId,
                userPublicKey = userKey,
                subject = "Mention room",
                description = null,
                mlsGroupState = "state",
            ),
            localParticipants = emptyList(),
            lastChatMessage = ChatRoomLastMessage(
                senderPublicKey = userKey,
                isUserMessage = true,
                content = "hi ${ChatMentions.formatMentionToken(mentionedKey)}",
                messageType = "message",
                directMessageRecipientPublicKey = null,
                createdAt = Instant.fromEpochSeconds(1_700_000_000),
            ),
        )
        val roomsFlow = MutableStateFlow(listOf(room))
        val unreadFlow = MutableStateFlow<Map<String, RoomUnread>>(emptyMap())
        val observeCalls = AtomicInteger(0)
        val queueNegAttempts = AtomicInteger(0)
        val queuedReqCount = AtomicInteger(0)
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = observeChatRoomListByPublicKey(publicKey)

            override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = roomsFlow
            override fun observeUnreadCounts(publicKey: String): Flow<Map<String, RoomUnread>> = unreadFlow
        }
        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override fun observeProfilesByPublicKeys(publicKeys: List<String>): Flow<List<Profile>> = flow {
                if (observeCalls.incrementAndGet() == 1) {
                    throw IllegalStateException("simulated SQLite bind limit error")
                }
                emit(emptyList())
                delay(60_000)
            }

            override suspend fun queueNegentropySynchronizeRequest(
                negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
            ) {
                if (negentropySynchronizeRequests.any { it.purpose == MemberProfileSync.PURPOSE }) {
                    if (queueNegAttempts.incrementAndGet() == 1) {
                        throw IllegalStateException("simulated transient queue failure")
                    }
                }
            }

            override suspend fun queueSynchronizeNostrEvent(
                synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>,
            ) {
                if (synchronizeNostrEventRequests.any { it.purpose == MemberProfileSync.PURPOSE }) {
                    queuedReqCount.incrementAndGet()
                }
            }
        }

        val vm = ChatRoomListViewModel(
            initialChatRoomListUIState = ChatRoomListUIState.Loading,
            publicKey = userKey,
            nostrRepository = nostrRepo,
            chatRepository = chatRepo,
        )
        vm.observeChatRoomFeed()

        withTimeout(5_000) {
            while (vm.chatRoomListUIState !is ChatRoomListUIState.Loaded || queueNegAttempts.get() < 1) {
                delay(10)
            }
        }
        assertEquals(listOf(room), (vm.chatRoomListUIState as ChatRoomListUIState.Loaded).chatRoomList)

        // Next room emission re-runs flatMapLatest and retries the failed mention profile sync.
        unreadFlow.value = mapOf(roomId to RoomUnread(chatRoomId = roomId, unread = 1, notifications = "all"))
        withTimeout(5_000) {
            while (queuedReqCount.get() < 1) {
                delay(10)
            }
        }
        assertTrue(queueNegAttempts.get() >= 2, "failed mention sync must not permanently poison requestedMentionProfileKeys")
    }

    @Test
    fun `ChatRoomListUIState Loaded preserves legacy constructors copy and includes mentionedProfiles in equality`() {
        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = roomId,
                userPublicKey = userKey,
                subject = "Compat",
                description = null,
                mlsGroupState = "state",
            ),
            localParticipants = emptyList(),
        )
        val unread = mapOf(roomId to RoomUnread(chatRoomId = roomId, unread = 2, notifications = "all"))
        val profile = Profile(
            publicKey = "9".repeat(64),
            displayName = "Mammut",
            nostrEventId = "ev-1",
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )

        val oneArg = ChatRoomListUIState.Loaded(listOf(room))
        val twoArg = ChatRoomListUIState.Loaded(listOf(room), unread)
        val copied = oneArg.copy(unread = unread)
        val threeArg = ChatRoomListUIState.Loaded(listOf(room), unread, mapOf(profile.publicKey to profile))
        val threeArgSame = ChatRoomListUIState.Loaded(listOf(room), unread, mapOf(profile.publicKey to profile))

        assertEquals(emptyMap(), oneArg.unread)
        assertEquals(emptyMap(), oneArg.mentionedProfiles)
        assertEquals(twoArg, copied)
        assertEquals(threeArg, threeArgSame)
        assertEquals(threeArg.hashCode(), threeArgSame.hashCode())
        assertNotEquals(twoArg, threeArg)
        assertEquals(mapOf(profile.publicKey to profile), threeArg.mentionedProfiles)
    }
}
