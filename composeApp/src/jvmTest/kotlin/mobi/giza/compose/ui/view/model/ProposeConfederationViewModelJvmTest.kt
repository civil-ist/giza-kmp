package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.managers.ConfederationManager
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.Lookup

/**
 * The form for proposing a confederation (docs/confederation.md, Phase 6): every group, this one
 * included, is looked up on the relays and only one with a public profile can be proposed with;
 * the button waits on an admin, a share, a name and every group found.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProposeConfederationViewModelJvmTest {
    private fun npub(n: Int): HexKey = PrivateKey(ByteArray(32).also { it[0] = 0x31; it[31] = n.toByte() }).publicKey().xOnly().value.toHex()

    private val me = npub(9)
    private val room = npub(1)
    private val polis = npub(2)
    private val ekklesia = npub(3)
    private val nowhere = npub(4)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Profiles the relays "return", by key. A key absent here is never found. */
    private val relays = mutableMapOf(
        room to profile(room, "Agora"),
        polis to profile(polis, "Polis"),
        ekklesia to profile(ekklesia, "Ekklesia"),
    )

    private fun profile(key: HexKey, name: String) = Profile(publicKey = key, nostrEventId = "e".repeat(64), displayName = name, createdAt = Instant.fromEpochSeconds(1_790_000_000))

    private val asked = mutableListOf<HexKey>()

    private val nostr = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        override suspend fun queueSynchronizeNostrEvent(synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>) {
            synchronizeNostrEventRequests.firstOrNull()?.synchronizationFilters?.firstOrNull()?.authors?.firstOrNull()?.let { asked += it }
        }

        override suspend fun observeProfileWithPublicKey(publicKey: HexKey): Flow<Profile?> = MutableStateFlow(relays[publicKey])
    }

    private val chat = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom =
            LocalChatRoom(ChatRoom(id = id, userPublicKey = me, subject = "#Agora", description = null, mlsGroupState = "state"))

        override suspend fun canSign(chatRoomId: String): Boolean = true
    }

    private var proposed: List<ConfederationProposalEvent.Invitee>? = null
    private var proposedThreshold: Int? = null
    private var admins = setOf(me, npub(10), npub(11))

    private val confederation = object : ConfederationRepository by ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY {
        override suspend fun isAdmin(chatRoomId: String, userPublicKey: HexKey) = userPublicKey in admins
        override suspend fun disclosure(chatRoomId: String) = ConfederationManager.Disclosure(chatRoomId, admins, 2)
        override suspend fun nameOf(groupPublicKey: HexKey, inRoom: String?) = groupPublicKey.take(8)
        override suspend fun proposeConfederation(
            localChatRoom: LocalChatRoom, userPublicKey: HexKey, invitees: List<ConfederationProposalEvent.Invitee>,
            threshold: Int, name: String, expiresAt: Long,
        ): FrostSigningSession {
            proposed = invitees
            proposedThreshold = threshold
            return FrostSigningSession(
                id = "s".repeat(64), chatRoomId = localChatRoom.chatRoom.id, coordinatorPublicKey = userPublicKey,
                userPublicKey = userPublicKey, dkgSessionId = "k".repeat(64), threshold = 2, participantCount = 3,
                signerId = 0, derivationPath = null, subject = FrostSigningSubject.EVENTS,
            )
        }
    }

    private fun viewModel() = ProposeConfederationViewModel(
        activeUserPublicKey = me,
        chatRoomId = room,
        initialProposeConfederationUIState = ProposeConfederationUIState.Loading,
        chatRepository = chat,
        nostrRepository = nostr,
        confederationRepository = confederation,
        lookupTimeout = 300.milliseconds,
    ).also { it.initiate() }

    private fun ProposeConfederationViewModel.loaded() = proposeConfederationUIState as ProposeConfederationUIState.Loaded

    private fun eventually(check: () -> Boolean) = runBlocking {
        withTimeout(5.seconds) { while (!check()) delay(10) }
    }

    @Test
    fun `this group is looked up on the relays like any other`() {
        val vm = viewModel()
        eventually { (vm.proposeConfederationUIState as? ProposeConfederationUIState.Loaded)?.ownGroup?.lookup is Lookup.Found }
        assertTrue(room in asked)
        assertEquals(3, vm.loaded().adminCount)
    }

    @Test
    fun `a group added by npub is looked up, and found`() {
        val vm = viewModel()
        eventually { vm.proposeConfederationUIState is ProposeConfederationUIState.Loaded }
        val npub = polis.hexToByteArray().toNpub()
        assertEquals(ProposeConfederationViewModel.AddResult.ADDED, vm.addGroup(npub))
        eventually { vm.loaded().invitees.single().lookup is Lookup.Found }
        assertEquals("Polis", (vm.loaded().invitees.single().lookup as Lookup.Found).name)
    }

    @Test
    fun `a group whose profile the relays never return is not found`() {
        val vm = viewModel()
        eventually { vm.proposeConfederationUIState is ProposeConfederationUIState.Loaded }
        vm.addGroup(nowhere)
        eventually { vm.loaded().invitees.single().lookup == Lookup.NotFound }
    }

    @Test
    fun `what is not an npub, this group and a group twice are refused`() {
        val vm = viewModel()
        eventually { vm.proposeConfederationUIState is ProposeConfederationUIState.Loaded }
        assertEquals(ProposeConfederationViewModel.AddResult.NOT_AN_NPUB, vm.addGroup("not a key"))
        assertEquals(ProposeConfederationViewModel.AddResult.ALREADY_ON_IT, vm.addGroup(room))
        vm.addGroup(polis)
        assertEquals(ProposeConfederationViewModel.AddResult.ALREADY_ON_IT, vm.addGroup(polis))
    }

    @Test
    fun `the button waits on a name, every group found, and an admin`() {
        val vm = viewModel()
        eventually { (vm.proposeConfederationUIState as? ProposeConfederationUIState.Loaded)?.ownGroup?.lookup is Lookup.Found }
        assertFalse(vm.loaded().canPropose("Atlas"), "nobody invited yet")

        vm.addGroup(polis)
        assertFalse(vm.loaded().canPropose("Atlas"), "still looking")
        eventually { vm.loaded().everyGroupFound }
        assertFalse(vm.loaded().canPropose(" "), "no name")
        assertTrue(vm.loaded().canPropose("Atlas"))

        vm.addGroup(nowhere)
        eventually { vm.loaded().invitees.last().lookup == Lookup.NotFound }
        assertFalse(vm.loaded().canPropose("Atlas"), "a group without a public profile cannot take part")
    }

    @Test
    fun `a member who is not an admin cannot propose`() {
        admins = setOf(npub(10), npub(11), npub(12))
        val vm = viewModel()
        eventually { (vm.proposeConfederationUIState as? ProposeConfederationUIState.Loaded)?.ownGroup?.lookup is Lookup.Found }
        vm.addGroup(polis)
        eventually { vm.loaded().everyGroupFound }
        assertFalse(vm.loaded().isAdmin)
        assertFalse(vm.loaded().canPropose("Atlas"))
    }

    @Test
    fun `the threshold starts at a majority and stays between two and the groups there are`() {
        val vm = viewModel()
        eventually { vm.proposeConfederationUIState is ProposeConfederationUIState.Loaded }
        vm.addGroup(polis)
        assertEquals(2, vm.loaded().threshold)
        vm.addGroup(ekklesia)
        assertEquals(2, vm.loaded().threshold, "a majority of three")
        vm.setThreshold(5)
        assertEquals(3, vm.loaded().threshold)
        vm.removeGroup(ekklesia)
        assertEquals(2, vm.loaded().threshold)
        vm.setThreshold(1)
        assertEquals(2, vm.loaded().threshold)
    }

    @Test
    fun `proposing hands the groups and the threshold to the group's session`() {
        val vm = viewModel()
        eventually { (vm.proposeConfederationUIState as? ProposeConfederationUIState.Loaded)?.ownGroup?.lookup is Lookup.Found }
        vm.addGroup(polis)
        vm.addGroup(ekklesia)
        eventually { vm.loaded().everyGroupFound }
        vm.setThreshold(3)

        var session: String? = null
        vm.propose("Atlas", onSuccess = { session = it }, onFailure = {})
        eventually { session != null }

        assertEquals(listOf(polis, ekklesia), proposed?.map { it.groupPublicKey })
        assertEquals(3, proposedThreshold)
    }
}
