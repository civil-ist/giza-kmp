package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.intermdiate.LocalGroupKeyState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.AddMemberToChatRoomConfirmationUIState
import mobi.giza.compose.ui.view.state.SearchMemberToAddToChatRoomUIState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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

    private class Device(
        private val room: LocalChatRoom,
        private val keyed: Boolean,
        private val keyPackageFlow: Flow<MarmotKeyPackage?> = MutableStateFlow(null),
    ) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        val invited = mutableListOf<HexKey>()

        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? = room.takeIf { id == room.chatRoom.id }

        override suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> = getChatRoomListByPublicKey(publicKey)

        override suspend fun getChatRoomListByPublicKey(publicKey: HexKey): List<LocalChatRoom> = listOf(room)

        override suspend fun groupKeyState(chatRoomId: String): LocalGroupKeyState? =
            if (keyed && chatRoomId == room.chatRoom.id) {
                LocalGroupKeyState(GroupKeyState(
                    chatRoomId = chatRoomId,
                    dkgSessionId = "ceremony",
                    thresholdPublicKey = "02" + "11".repeat(32),
                    derivationPath = "m",
                    announcedBy = chatRoomId,
                    announcedAt = Instant.fromEpochSeconds(1_700_000_000),
                ))
            } else {
                null
            }

        override suspend fun observeMarmotKeyPackageForPublicKey(
            publicKey: HexKey,
            roomProfile: MarmotProfile,
        ): Flow<MarmotKeyPackage?> = keyPackageFlow

        // The screen asks for the room's suite; this fake holds one package and no suites.
        override suspend fun observeMarmotKeyPackageForPublicKey(
            publicKey: HexKey,
            roomProfile: MarmotProfile,
            ciphersuite: Int,
        ): Flow<MarmotKeyPackage?> = keyPackageFlow

        override suspend fun inviteMember(localChatRoom: LocalChatRoom, peerPublicKey: HexKey, peerKeyPackage: MarmotKeyPackage) {
            invited += peerPublicKey
        }
    }

    private class UnknownPeerNostrRepo : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        val profileFlow = MutableStateFlow<Profile?>(null)
        val syncedKinds = mutableListOf<Set<Int>>()

        override suspend fun searchableProfiles(excludingPublicKeys: Array<HexKey>): List<Profile> = emptyList()

        override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? = profileFlow.value

        override suspend fun observeProfileWithPublicKey(publicKey: HexKey): Flow<Profile?> = profileFlow

        override suspend fun queueNegentropySynchronizeRequest(
            negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
        ) {
            negentropySynchronizeRequests.firstOrNull()?.synchronizationFilter?.kinds?.let { kinds ->
                syncedKinds += kinds.toSet()
            }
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

    @Test
    fun `unknown pasted npub proceeds through confirmation with placeholder and upgrades when metadata arrives`(): Unit = runBlocking {
        val keyPackages = MutableStateFlow<MarmotKeyPackage?>(null)
        val device = Device(room, keyed = true, keyPackageFlow = keyPackages)
        val nostrRepo = UnknownPeerNostrRepo()

        val searchVm = SearchMemberToAddToChatRoomViewModel(
            chatRoomId = roomId,
            activeUserPublicKey = ada,
            relayHint = null,
            initialSearchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loading,
            nostrRepository = nostrRepo,
            chatRepository = device,
        )
        searchVm.initiate()
        withTimeout(5_000) {
            while (searchVm.searchMemberToAddToChatRoomUIState !is SearchMemberToAddToChatRoomUIState.Loaded) delay(10)
        }

        searchVm.updateSearchQuery(cleo.hexToByteArray().toNpub())
        withTimeout(5_000) { while (searchVm.searchResults.isEmpty()) delay(10) }
        val selected = searchVm.searchResults.single()
        assertEquals(cleo, selected.publicKey)

        nostrRepo.syncedKinds.clear()
        val confirmVm = AddMemberToChatRoomConfirmationViewModel(
            chatRoomId = roomId,
            activeUserPublicKey = ada,
            profilePublicKey = selected.publicKey,
            relayHint = null,
            initialAddMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Loading,
            nostrRepository = nostrRepo,
            chatRepository = device,
        )
        confirmVm.initiate()
        withTimeout(5_000) { while (nostrRepo.syncedKinds.isEmpty()) delay(10) }
        assertTrue(
            nostrRepo.syncedKinds.any { KeyPackageEvent.KIND in it && MetadataEvent.KIND in it },
            "Expected confirmation to request both KeyPackage and Metadata for unknown pubkey, got ${nostrRepo.syncedKinds}",
        )

        // KeyPackage arrives before kind:0 metadata: confirmation must load with placeholder rather than failing.
        keyPackages.value = cleoPackage
        val loadedWithPlaceholder = withTimeout(5_000) {
            while (confirmVm.addMemberToChatRoomConfirmationUIState !is AddMemberToChatRoomConfirmationUIState.Loaded) delay(10)
            confirmVm.addMemberToChatRoomConfirmationUIState as AddMemberToChatRoomConfirmationUIState.Loaded
        }
        assertEquals(cleo, loadedWithPlaceholder.profile.publicKey)
        assertEquals("", loadedWithPlaceholder.profile.nostrEventId)

        // Relay metadata subsequently lands and updates the confirmation profile live.
        val resolvedCleo = Profile(
            publicKey = cleo,
            displayName = "Cleo",
            nostrEventId = "ev-cleo",
        )
        nostrRepo.profileFlow.value = resolvedCleo
        val loadedWithMetadata = withTimeout(5_000) {
            while (
                (confirmVm.addMemberToChatRoomConfirmationUIState as? AddMemberToChatRoomConfirmationUIState.Loaded)
                    ?.profile?.displayName != "Cleo"
            ) {
                delay(10)
            }
            confirmVm.addMemberToChatRoomConfirmationUIState as AddMemberToChatRoomConfirmationUIState.Loaded
        }
        assertEquals("Cleo", loadedWithMetadata.profile.displayName)

        var sent = false
        confirmVm.inviteToChatRoom(
            localChatRoom = loadedWithMetadata.localChatRoom,
            peerPublicKey = loadedWithMetadata.profile.publicKey,
            peerKeyPackage = loadedWithMetadata.marmotKeyPackage,
            onInviteSent = { sent = true },
        )
        withTimeout(5_000) { while (!sent) delay(10) }
        assertEquals(listOf(cleo), device.invited)
    }
}
