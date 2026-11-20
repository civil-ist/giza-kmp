package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.AddMemberToChatRoomConfirmationUIState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * Only a room with a threshold key behind it takes a member after its founding.
 *
 * A one-to-one chat, or a group its creator runs alone, grown by one more person
 * is a group run by one person -- the kind Giza no longer makes.
 * docs/remove-convenient-groups.md, D7.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddMemberToChatRoomConfirmationViewModelJvmTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val ada = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val cleo = "c".repeat(64)
    private val roomId = "70".repeat(32)

    private val room = LocalChatRoom(
        chatRoom = ChatRoom(id = roomId, userPublicKey = ada, subject = null, description = null, mlsGroupState = "state"),
        localParticipants = emptyList(),
    )

    private val cleoPackage = MarmotKeyPackage(id = "cc".repeat(32), publicKey = cleo, tlsEncodedMarmotKeyPackage = ByteArray(0))

    private class Device(private val room: LocalChatRoom, private val keyed: Boolean) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        val invited = mutableListOf<HexKey>()

        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? = room.takeIf { id == room.chatRoom.id }

        override suspend fun groupKeyState(chatRoomId: String): GroupKeyState? =
            if (keyed && chatRoomId == room.chatRoom.id) {
                GroupKeyState(
                    chatRoomId = chatRoomId,
                    dkgSessionId = "ceremony",
                    thresholdPublicKey = "02" + "11".repeat(32),
                    derivationPath = "m",
                    announcedBy = chatRoomId,
                    announcedAt = Instant.fromEpochSeconds(1_700_000_000),
                )
            } else {
                null
            }

        override suspend fun inviteMember(localChatRoom: LocalChatRoom, peerPublicKey: HexKey, peerKeyPackage: MarmotKeyPackage) {
            invited += peerPublicKey
        }
    }

    private fun viewModel(device: Device) = AddMemberToChatRoomConfirmationViewModel(
        chatRoomId = roomId,
        activeUserPublicKey = ada,
        profilePublicKey = cleo,
        relayHint = null,
        initialAddMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Loading,
        nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
        chatRepository = device,
    )

    private suspend fun AddMemberToChatRoomConfirmationViewModel.awaitError() = withTimeout(5_000) {
        while (addMemberToChatRoomConfirmationUIState !is AddMemberToChatRoomConfirmationUIState.Error) delay(10)
        addMemberToChatRoomConfirmationUIState as AddMemberToChatRoomConfirmationUIState.Error
    }

    @Test
    fun `a room with no key behind it says so before looking anybody up`(): Unit = runBlocking {
        val viewModel = viewModel(Device(room, keyed = false))
        viewModel.initiate()

        assertEquals(AddMemberToChatRoomConfirmationViewModel.KEYLESS_ROOM, viewModel.awaitError().message)
    }

    @Test
    fun `a room with no key behind it is not invited into`(): Unit = runBlocking {
        val device = Device(room, keyed = false)
        val viewModel = viewModel(device)

        viewModel.inviteToChatRoom(room, cleo, cleoPackage, onInviteSent = {})

        assertEquals(AddMemberToChatRoomConfirmationViewModel.KEYLESS_ROOM, viewModel.awaitError().message)
        assertEquals(emptyList(), device.invited)
    }

    @Test
    fun `a group with a key takes a new member`(): Unit = runBlocking {
        val device = Device(room, keyed = true)
        val viewModel = viewModel(device)
        var sent = false

        viewModel.inviteToChatRoom(room, cleo, cleoPackage, onInviteSent = { sent = true })
        withTimeout(5_000) { while (!sent) delay(10) }

        assertEquals(listOf(cleo), device.invited)
    }
}
