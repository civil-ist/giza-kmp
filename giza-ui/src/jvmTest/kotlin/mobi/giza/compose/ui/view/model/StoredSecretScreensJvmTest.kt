package mobi.giza.compose.ui.view.model

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.database.repository.DatabaseStoredSecretRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.StoredSecretManager
import mobi.giza.compose.managers.StoredSecretNetwork
import mobi.giza.compose.managers.StoredSecretRecoveryManager
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.ui.view.state.FrostSigningUIState
import mobi.giza.compose.ui.view.state.GroupSecretUIState
import mobi.giza.compose.ui.view.state.GroupSecretsUIState
import mobi.giza.compose.ui.view.state.ProposalListUIState
import okio.Path.Companion.toPath

/**
 * Phase 9 of docs/group-stored-secrets.md, on real devices' databases: a proposal made as a
 * stored nsec shows on that key's page and on the room's list, marked as the key's, and on no
 * other key's page.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoredSecretScreensJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        StoredSecretRecoveryManager.beforeRevealCommitForTest = null
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        StoredSecretRecoveryManager.beforeRevealCommitForTest = null
        network.close()
        prefsDirs.forEach { it.deleteRecursively() }
    }

    private val prefsDirs = mutableListOf<File>()

    /**
     * The device's own profile as the app would run it. A signing session is one row per
     * profile (docs/two-profiles-in-one-group.md, D3), and the repository reads as this one.
     */
    private fun activeIdentity(device: StoredSecretNetwork.Device): StateFlow<Identity?> {
        val dir = Files.createTempDirectory("stored-secret-screens-").toFile().also { prefsDirs += it }
        val privateKey = PrivateKey(ByteVector32(device.privateKey))
        return MutableStateFlow(
            Identity.signing(
                id = privateKey.publicKey().xOnly().toWalletId(),
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = privateKey,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("user.preferences_pb").absolutePath.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("internal.preferences_pb").absolutePath.toPath() }),
            )
        )
    }

    private fun chatRepository(room: LocalChatRoom) = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? = room.takeIf { id == room.chatRoom.id }
    }

    private fun nostrRepository() = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        override suspend fun getProfileWithPublicKey(publicKey: HexKey): mobi.giza.compose.database.model.Profile? = null
    }

    private fun recoveryRepository(
        device: StoredSecretNetwork.Device,
        reveal: suspend (String) -> String? = { requestId ->
            StoredSecretRecoveryManager.reveal(device.db, requestId, device.publicKey, device.privateKey)
        },
    ): StoredSecretRepository {
        val real = DatabaseStoredSecretRepository(device.db, MutableStateFlow(null))
        return object : StoredSecretRepository by real {
            override val activeUserPublicKey: HexKey = device.publicKey
            override suspend fun reveal(requestId: String): String? = reveal(requestId)
        }
    }

    private suspend fun openedRecovery(
        device: StoredSecretNetwork.Device,
        reveal: suspend (String) -> String? = { requestId ->
            StoredSecretRecoveryManager.reveal(device.db, requestId, device.publicKey, device.privateKey)
        },
    ): Pair<String, GroupSecretViewModel> {
        val secret = StoredSecretManager.deal(
            network.devices.first().db,
            network.devices.first().room,
            network.devices.first().publicKey,
            network.devices.first().privateKey,
            StoredSecretType.OPAQUE,
            "Lifecycle",
            "lifecycle plaintext",
        )
        network.pump()
        network.approveAllSigning()
        val request = StoredSecretRecoveryManager.request(
            device.db, device.room, device.publicKey, device.privateKey, secret.id, "",
        )
        network.pump()
        val approver = network.devices.first { it.index != device.index }
        StoredSecretRecoveryManager.approve(approver.db, approver.room, approver.publicKey, approver.privateKey, request.id)
        network.pump()
        val vm = GroupSecretViewModel(
            network.roomId,
            secret.id,
            GroupSecretUIState.Loading,
            chatRepository(device.room),
            nostrRepository(),
            DatabaseFrostSigningRepository(device.db, scope, activeIdentity(device)),
            recoveryRepository(device, reveal),
        ).also { it.initiate() }
        eventually({ vm.uiState as? GroupSecretUIState.Loaded }) { loaded ->
            loaded.recoveries.any { it.recovery.id == request.id && it.isMine && it.recovery.state == StoredSecretRecoveryState.OPENED }
        }
        return request.id to vm
    }

    private suspend fun awaitRecoveryState(device: StoredSecretNetwork.Device, requestId: String, state: StoredSecretRecoveryState) =
        withTimeout(5_000) {
            while (true) {
                val row = device.db.storedSecretDao().getRecovery(requestId)
                if (row?.state == state && !row.walScrubPending) return@withTimeout row
                delay(20)
            }
            error("unreachable")
        }

    private suspend fun assertNoPartials(device: StoredSecretNetwork.Device, requestId: String) {
        assertTrue(
            device.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.RECOVERY_PARTIAL))
                .none { mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.parseRequestId(it.tags) == requestId }
        )
        assertNull(StoredSecretRecoveryManager.open(device.db, requestId, device.publicKey, device.privateKey))
    }

    private suspend fun <T> eventually(read: () -> T?, done: (T) -> Boolean): T {
        repeat(500) {
            read()?.takeIf(done)?.let { return it }
            delay(20)
        }
        error("never settled; last seen: ${read()}")
    }

    @Test
    fun `a stored key's proposals are on its page and the room's, and on no other key's`() = runBlocking<Unit> {
        val all = network.all()
        val (alice, bob) = all
        val treasury = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Treasury", KeyPair().privKey!!.toHex())
        network.pump()
        network.approveAllSigning()
        val archive = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Archive", KeyPair().privKey!!.toHex())
        network.pump()
        network.approveAllSigning()

        val session = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "From the treasury",
            key = bob.db.dkgSessionDao().getSessionById(treasury.id, bob.publicKey)!!,
        )

        val frost = DatabaseFrostSigningRepository(bob.db, scope, activeIdentity(bob))
        val secrets = DatabaseStoredSecretRepository(bob.db, MutableStateFlow(null))
        val chat = chatRepository(bob.room)
        val nostr = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun getProfileWithPublicKey(publicKey: HexKey): mobi.giza.compose.database.model.Profile? = null
        }

        val page = { id: String ->
            GroupSecretViewModel(network.roomId, id, GroupSecretUIState.Loading, chat, nostr, frost, secrets).also { it.initiate() }
        }
        val treasuryPage = page(treasury.id)
        val archivePage = page(archive.id)
        val onTreasury = eventually({ treasuryPage.uiState as? GroupSecretUIState.Loaded }) { it.proposals.isNotEmpty() }
        assertEquals(listOf(session.id), onTreasury.proposals.map { it.sessionId })
        assertTrue(onTreasury.canPropose)
        val onArchive = eventually({ archivePage.uiState as? GroupSecretUIState.Loaded }) { true }
        assertTrue(onArchive.proposals.isEmpty(), "another key's page shows none of it")

        // The room's list has it, marked as the key's; the key's own list has only its own.
        val room = ProposalListViewModel(network.roomId, ProposalListUIState.Loading, chat, frost).also { it.initiate() }
        val roomList = eventually({ room.proposalListUIState as? ProposalListUIState.Loaded }) { loaded -> loaded.proposals.any { it.session.id == session.id } }
        assertEquals("Treasury", roomList.proposals.single { it.session.id == session.id }.signsAs)
        assertTrue(roomList.proposals.filter { it.session.id != session.id }.all { it.signsAs == null }, "the records the room's key signed are the room's")

        val scoped = ProposalListViewModel(network.roomId, ProposalListUIState.Loading, chat, frost, keyId = treasury.id).also { it.initiate() }
        val keyList = eventually({ scoped.proposalListUIState as? ProposalListUIState.Loaded }) { it.proposals.isNotEmpty() }
        assertEquals(listOf(session.id), keyList.proposals.map { it.session.id })

        // And the list of secrets counts its open proposal.
        val list = GroupSecretsViewModel(network.roomId, GroupSecretsUIState.Loading, chat, frost, secrets).also { it.initiate() }
        val rows = eventually({ list.uiState as? GroupSecretsUIState.Loaded }) { it.secrets.size == 2 }
        assertEquals(1, rows.secrets.single { it.secret.id == treasury.id }.openProposals)
        assertEquals(0, rows.secrets.single { it.secret.id == archive.id }.openProposals)

        // Direct detail screen discloses the stored key identity (`signsAs`), while a room-key session keeps it null.
        val storedSigning = FrostSigningViewModel(network.roomId, session.id, bob.publicKey, FrostSigningUIState.Loading, chat, frost).also { it.initiate() }
        val storedLoaded = eventually({ storedSigning.frostSigningUIState as? FrostSigningUIState.Loaded }) { it.session != null && it.items.isNotEmpty() }
        assertEquals("Treasury", storedLoaded.signsAs)

        val roomSession = FrostSigningManager.proposeSigning(bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Room post")
        val roomSigning = FrostSigningViewModel(network.roomId, roomSession.id, bob.publicKey, FrostSigningUIState.Loading, chat, frost).also { it.initiate() }
        val roomLoaded = eventually({ roomSigning.frostSigningUIState as? FrostSigningUIState.Loaded }) { it.session != null && it.items.isNotEmpty() }
        assertNull(roomLoaded.signsAs)
    }

    @Test
    fun `ON_STOP before Reveal forgets an own OPENED recovery`() = runBlocking<Unit> {
        val (_, bob) = network.all()
        val (requestId, vm) = openedRecovery(bob)

        vm.hide()

        awaitRecoveryState(bob, requestId, StoredSecretRecoveryState.CLOSED)
        assertNoPartials(bob, requestId)
        assertNull(vm.revealed)
    }

    @Test
    fun `dispose after Reveal leaves the request closed and no second opening behind`() = runBlocking<Unit> {
        val (_, bob) = network.all()
        val (requestId, vm) = openedRecovery(bob)
        vm.reveal(requestId)
        eventually({ vm.revealed }) { it.first == requestId }
        assertEquals(StoredSecretRecoveryState.CLOSED, bob.db.storedSecretDao().getRecovery(requestId)!!.state)

        val store = ViewModelStore()
        store.put("secret", vm)
        store.clear() // Real ViewModel clearing cancels viewModelScope and invokes onCleared.

        awaitRecoveryState(bob, requestId, StoredSecretRecoveryState.CLOSED)
        assertNoPartials(bob, requestId)
        assertNull(vm.revealed)
    }

    @Test
    fun `hide before the real reveal CAS wins and the late commit returns no plaintext`() = runBlocking<Unit> {
        val (_, bob) = network.all()
        val (requestId, vm) = openedRecovery(bob)
        val revealOpened = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        StoredSecretRecoveryManager.beforeRevealCommitForTest = {
            revealOpened.complete(Unit)
            releaseCommit.await()
        }
        val reveal = scope.async {
            StoredSecretRecoveryManager.reveal(bob.db, requestId, bob.publicKey, bob.privateKey)
        }
        withTimeout(2_000) { revealOpened.await() }

        vm.hide()
        awaitRecoveryState(bob, requestId, StoredSecretRecoveryState.CLOSED)
        releaseCommit.complete(Unit)

        assertNull(withTimeout(2_000) { reveal.await() })
        assertNoPartials(bob, requestId)
        assertNull(vm.revealed)
    }

    @Test
    fun `real reveal CAS before hide commits once and production forget remains idempotent`() = runBlocking<Unit> {
        val (_, bob) = network.all()
        val (requestId, vm) = openedRecovery(bob)
        val revealOpened = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        StoredSecretRecoveryManager.beforeRevealCommitForTest = {
            revealOpened.complete(Unit)
            releaseCommit.await()
        }
        val reveal = scope.async {
            StoredSecretRecoveryManager.reveal(bob.db, requestId, bob.publicKey, bob.privateKey)
        }
        withTimeout(2_000) { revealOpened.await() }
        releaseCommit.complete(Unit)

        assertEquals("lifecycle plaintext", withTimeout(2_000) { reveal.await() })
        awaitRecoveryState(bob, requestId, StoredSecretRecoveryState.CLOSED)
        vm.hide()

        awaitRecoveryState(bob, requestId, StoredSecretRecoveryState.CLOSED)
        assertNoPartials(bob, requestId)
        assertNull(vm.revealed)
    }

    @Test
    fun `hiding clears revealed state and invalidates an in-flight reveal`() = runBlocking<Unit> {
        val all = network.all()
        val bob = all[1]
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<String?>()
        val repo = object : StoredSecretRepository by DatabaseStoredSecretRepository(bob.db, MutableStateFlow(null)) {
            override suspend fun reveal(requestId: HexKey): String? {
                started.complete(Unit)
                return gate.await()
            }
        }
        val chat = chatRepository(bob.room)
        val nostr = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun getProfileWithPublicKey(publicKey: HexKey): mobi.giza.compose.database.model.Profile? = null
        }
        val frost = DatabaseFrostSigningRepository(bob.db, scope, activeIdentity(bob))
        val vm = GroupSecretViewModel(network.roomId, "secret-1", GroupSecretUIState.Loading, chat, nostr, frost, repo)

        vm.reveal("req-1")
        withTimeout(2_000) { started.await() }
        vm.hide()
        gate.complete("late-secret-plaintext")
        delay(100)
        assertNull(vm.revealed)
    }

    @Test
    fun `two stored nsecs with the same label are distinguished by pubkey on direct signing and list routes`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val treasury1 = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Treasury", KeyPair().privKey!!.toHex())
        network.pump()
        network.approveAllSigning()
        val treasury2 = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Treasury", KeyPair().privKey!!.toHex())
        network.pump()
        network.approveAllSigning()
        assertNotEquals(treasury1.npub, treasury2.npub)

        val session1 = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Post from treasury 1",
            key = bob.db.dkgSessionDao().getSessionById(treasury1.id, bob.publicKey)!!,
        )
        val session2 = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Post from treasury 2",
            key = bob.db.dkgSessionDao().getSessionById(treasury2.id, bob.publicKey)!!,
        )

        val frost = DatabaseFrostSigningRepository(bob.db, scope, activeIdentity(bob))
        val chat = chatRepository(bob.room)

        val vm1 = FrostSigningViewModel(network.roomId, session1.id, bob.publicKey, FrostSigningUIState.Loading, chat, frost).also { it.initiate() }
        val loaded1 = eventually({ vm1.frostSigningUIState as? FrostSigningUIState.Loaded }) { it.session != null && it.items.isNotEmpty() }
        val vm2 = FrostSigningViewModel(network.roomId, session2.id, bob.publicKey, FrostSigningUIState.Loading, chat, frost).also { it.initiate() }
        val loaded2 = eventually({ vm2.frostSigningUIState as? FrostSigningUIState.Loaded }) { it.session != null && it.items.isNotEmpty() }

        assertEquals("Treasury", loaded1.signsAs)
        assertEquals("Treasury", loaded2.signsAs)
        assertEquals(treasury1.npub, loaded1.signsAsPubKey)
        assertEquals(treasury2.npub, loaded2.signsAsPubKey)
        assertNotEquals(loaded1.signsAsPubKey, loaded2.signsAsPubKey)

        assertEquals(treasury1.npub, ProposedEvent.inspect(vm1.proposedEvents(loaded1.items).single()).pubKey)
        assertEquals(treasury2.npub, ProposedEvent.inspect(vm2.proposedEvents(loaded2.items).single()).pubKey)

        val listVm = ProposalListViewModel(network.roomId, ProposalListUIState.Loading, chat, frost).also { it.initiate() }
        val listLoaded = eventually({ listVm.proposalListUIState as? ProposalListUIState.Loaded }) { loaded ->
            loaded.proposals.any { it.session.id == session1.id } && loaded.proposals.any { it.session.id == session2.id }
        }
        assertEquals(treasury1.npub, listLoaded.proposals.single { it.session.id == session1.id }.signsAsPubKey)
        assertEquals(treasury2.npub, listLoaded.proposals.single { it.session.id == session2.id }.signsAsPubKey)
    }

    @Test
    fun `ON_STOP while still Loading forgets an existing own OPENED recovery`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val secret = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.OPAQUE, "Loading hide", "loading plaintext",
        )
        network.pump()
        network.approveAllSigning()
        val request = StoredSecretRecoveryManager.request(
            bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "",
        )
        network.pump()
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, request.id)
        network.pump()
        assertEquals(StoredSecretRecoveryState.OPENED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)

        // Never call initiate(): uiState remains GroupSecretUIState.Loading when ON_STOP invokes hide().
        val vm = GroupSecretViewModel(
            network.roomId,
            secret.id,
            GroupSecretUIState.Loading,
            chatRepository(bob.room),
            nostrRepository(),
            DatabaseFrostSigningRepository(bob.db, scope, activeIdentity(bob)),
            recoveryRepository(bob),
        )
        assertTrue(vm.uiState is GroupSecretUIState.Loading)

        vm.hide()

        awaitRecoveryState(bob, request.id, StoredSecretRecoveryState.CLOSED)
        assertNoPartials(bob, request.id)
        assertNull(vm.revealed)
    }

    @Test
    fun `requestRecovery racing ON_STOP is fenced and forgotten after it commits`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val secret = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.OPAQUE, "Ask race", "race plaintext",
        )
        network.pump()
        network.approveAllSigning()

        val requestEntered = CompletableDeferred<Unit>()
        val releaseRequest = CompletableDeferred<Unit>()
        val real = DatabaseStoredSecretRepository(bob.db, MutableStateFlow(null))
        val repo = object : StoredSecretRepository by real {
            override val activeUserPublicKey: HexKey = bob.publicKey
            override suspend fun requestRecovery(
                localChatRoom: LocalChatRoom,
                secretId: String,
                reason: String,
            ) = runCatching {
                requestEntered.complete(Unit)
                releaseRequest.await()
                StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secretId, reason)
            }
        }
        val vm = GroupSecretViewModel(
            network.roomId,
            secret.id,
            GroupSecretUIState.Loading,
            chatRepository(bob.room),
            nostrRepository(),
            DatabaseFrostSigningRepository(bob.db, scope, activeIdentity(bob)),
            repo,
        ).also { it.initiate() }
        eventually({ vm.uiState as? GroupSecretUIState.Loaded }) { it.secret.id == secret.id }

        val done = CompletableDeferred<Boolean>()
        vm.requestRecovery("needed") { ok -> done.complete(ok) }
        withTimeout(2_000) { requestEntered.await() }

        vm.hide()
        releaseRequest.complete(Unit)
        assertTrue(withTimeout(2_000) { done.await() })

        val req = withTimeout(5_000) {
            while (true) {
                val found = bob.db.storedSecretDao().getRecoveries(secret.id).singleOrNull()
                if (found != null && found.state == StoredSecretRecoveryState.CLOSED && !found.walScrubPending) {
                    return@withTimeout found
                }
                delay(20)
            }
            error("unreachable")
        }
        assertNoPartials(bob, req.id)
    }
}
