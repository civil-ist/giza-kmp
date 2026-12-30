package mobi.giza.compose.ui.view.model

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.intermdiate.LocalGroupKeyState
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState

/**
 * The room detail screen's view model, where the repository's refusals have to
 * become something the screen can say. See docs/member-admin-promotion.md.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRoomDetailViewModelJvmTest {

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val room = LocalChatRoom(
        chatRoom = ChatRoom(id = "room", userPublicKey = "me", subject = "A room", description = null, mlsGroupState = null),
        localParticipants = emptyList(),
    )

    private fun viewModel(chatRepository: ChatRepository) = ChatRoomDetailViewModel(
        chatRoomId = "room",
        activeUserPublicKey = "me",
        relayHint = null,
        initialChatRoomDetailUIState = ChatRoomDetailUIState.Loading,
        nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
        chatRepository = chatRepository,
    )

    /**
     * Phase 10's first step. The refusal used to be thrown inside the view model's
     * coroutine and caught by nothing: never shown, and on Android a crash.
     */
    @Test
    fun `an admin's refused leave reaches the screen in the refusal's own words`() = runBlocking {
        val refusal = "An admin cannot leave; hand over admin first"
        val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun leaveChatRoom(localChatRoom: LocalChatRoom, onCompletion: () -> Unit) {
                throw IllegalStateException(refusal)
            }
        }
        val reported = CompletableDeferred<String?>()
        var poppedBack = false

        viewModel(repository).leaveGroup(
            localChatRoom = room,
            onPopBackToRoute = { poppedBack = true },
            onFailed = { reported.complete(it) },
        )

        assertEquals(refusal, withTimeout(5_000) { reported.await() })
        assertEquals(false, poppedBack, "the screen was left although nothing left the group")
    }

    @Test
    fun `adopted groupKeyState without local signing share unblocks canInvite and marks read-only`() = runBlocking {
        val marmotRoom = LocalChatRoom(
            chatRoom = ChatRoom(id = "room", userPublicKey = "me", subject = "Governed", description = null, mlsGroupState = "00"),
            localParticipants = emptyList(),
        )
        val keyState = GroupKeyState(
            chatRoomId = "room",
            dkgSessionId = "d".repeat(64),
            thresholdPublicKey = "02" + "a".repeat(64),
            derivationPath = "m/9420/0/0",
            announcedBy = "room",
            announcedAt = Instant.fromEpochSeconds(1_700_000_000L),
        )

        suspend fun loadWith(canSignLocally: Boolean): ChatRoomDetailUIState.Loaded {
            val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
                override suspend fun getChatRoomByIdentifier(id: String): LocalChatRoom = marmotRoom
                override suspend fun groupKeyState(chatRoomId: String): LocalGroupKeyState = LocalGroupKeyState(keyState)
                override suspend fun canSign(chatRoomId: String): Boolean = canSignLocally
            }
            val vm = viewModel(repository)
            vm.initiateChatRoomDetail()
            return withTimeout(5_000) {
                while (vm.chatRoomDetailUIState !is ChatRoomDetailUIState.Loaded) delay(10)
                vm.chatRoomDetailUIState as ChatRoomDetailUIState.Loaded
            }
        }

        val readOnlyDevice = loadWith(canSignLocally = false)
        assertTrue(readOnlyDevice.canInvite)
        assertFalse(readOnlyDevice.canSign)
        assertTrue(readOnlyDevice.isReadOnlySigningDevice)
        assertFalse(readOnlyDevice.canProposeAsGroup)
        assertFalse(readOnlyDevice.canAddSubgroup)

        val signingDevice = loadWith(canSignLocally = true)
        assertTrue(signingDevice.canInvite)
        assertTrue(signingDevice.canSign)
        assertFalse(signingDevice.isReadOnlySigningDevice)
        assertTrue(signingDevice.canProposeAsGroup)
        assertTrue(signingDevice.canAddSubgroup)
    }
}
