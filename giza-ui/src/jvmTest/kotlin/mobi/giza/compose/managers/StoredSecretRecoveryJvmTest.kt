package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.database.repository.DatabaseStoredSecretRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.ui.view.model.GroupSecretViewModel
import mobi.giza.compose.ui.view.state.GroupSecretUIState
import okio.Path.Companion.toPath

/**
 * Phase 10 of docs/group-stored-secrets.md: opening a stored secret for one holder once `t`
 * holders agree, with no share leaving any device (D9, D11).
 */
class StoredSecretRecoveryJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2, extraMembers = 1)
    private val plaintext = "correct horse battery staple"

    @AfterTest
    fun close() {
        network.close()
        StoredSecretRecoveryManager.beforeRevealCommitForTest = null
    }

    private val holders get() = network.devices.take(3)

    private suspend fun held(type: StoredSecretType = StoredSecretType.OPAQUE): StoredSecret {
        val alice = network.all().first()
        val secret = if (type == StoredSecretType.OPAQUE) plaintext else KeyPair().privKey!!.toHex()
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, "Office wifi", secret)
        network.pump(between = holders)
        network.approveAllSigning(holders)
        assertEquals(StoredSecretState.HELD, alice.secret(dealt.id)!!.state)
        return dealt
    }

    @Test
    fun `a holder asks, another approves, and the requester alone opens it`() = runBlocking<Unit> {
        val secret = held()
        val (alice, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "New router")
        network.pump(between = holders)

        // Everybody else is asked, and nobody has opened anything yet.
        assertTrue(StoredSecretRecoveryManager.isAwaitingAnswer(carol.db, carol.db.storedSecretDao().getRecovery(request.id)!!, carol.publicKey))
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey), "one share of two is not enough")

        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        network.pump(between = holders)

        assertEquals(plaintext, StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey))
        assertEquals(StoredSecretRecoveryState.OPENED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
        // Nobody else can: the partials are sealed to Bob.
        assertNull(StoredSecretRecoveryManager.open(carol.db, request.id, carol.publicKey, carol.privateKey))
        assertNull(StoredSecretRecoveryManager.open(alice.db, request.id, alice.publicKey, alice.privateKey))
        // Every holder's history says who answered.
        holders.forEach { device ->
            val answers = device.db.storedSecretDao().getAnswers(request.id)
            assertEquals(setOf(bob.publicKey, carol.publicKey), answers.filter { it.approved }.map { it.holderPublicKey }.toSet(), "device ${device.index}")
        }
        // And no share moved: Carol's is still hers alone and unchanged.
        assertTrue(carol.db.dkgSessionDao().getSessionById(secret.id, carol.publicKey)!!.secretShare != null)

        StoredSecretRecoveryManager.forget(bob.db, request.id, bob.publicKey)
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey), "forgotten means gone")
    }

    /** What the requester's device still has sealed to it for [requestId]. */
    private suspend fun partialsAt(device: StoredSecretNetwork.Device, requestId: String) =
        device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
            .filter { StoredSecretEvents.parseRequestId(it.tags) == requestId && StoredSecretEvents.value(it.tags, StoredSecretEvents.TO_TAG) == device.publicKey }

    @Test
    fun `a request is shown once, and nothing left behind opens it again`() = runBlocking<Unit> {
        val secret = held()
        val (alice, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        network.pump(between = holders)

        // Approved and not yet looked at: leaving the screen before then costs nothing.
        assertEquals(StoredSecretRecoveryState.OPENED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
        assertEquals(1, partialsAt(bob, request.id).size)

        // Shown: the partials go as it is read, whatever the screen does next -- hide, back, or killed.
        assertEquals(plaintext, StoredSecretRecoveryManager.reveal(bob.db, request.id, bob.publicKey, bob.privateKey))
        assertEquals(StoredSecretRecoveryState.CLOSED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
        assertTrue(partialsAt(bob, request.id).isEmpty())
        assertNull(StoredSecretRecoveryManager.reveal(bob.db, request.id, bob.publicKey, bob.privateKey), "a second look takes a new request")

        // A holder who approves late adds one more partial; it is deleted on arrival, not kept toward a second opening.
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, request.id)
        network.pump(between = holders)
        assertTrue(partialsAt(bob, request.id).isEmpty())
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey))

        // A new request, answered again, opens it again.
        val again = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, again.id)
        network.pump(between = holders)
        assertEquals(plaintext, StoredSecretRecoveryManager.reveal(bob.db, again.id, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `a partial that fails its proof opens nothing`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        // Carol's partial is replaced, under her own seal, by one made with another scalar.
        network.pump(between = holders, tamper = { event, _ ->
            if (event.kind != StoredSecretEvents.RECOVERY_PARTIAL) event
            else {
                val carolHost = ChillDkgRitualManager.deriveHostSecretKey(carol.privateKey)
                val bobHost = network.hostKeys[bob.index].chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyOfRange(1, 33)
                val plain = Nip44.decrypt(event.content, carolHost.value.toByteArray(), bobHost)
                val parts = plain.split(":")
                val forged = PrivateKey(ByteVector32("7".repeat(64))).publicKey().value.toHex()
                val resealed = Nip44.encrypt(listOf(forged, parts[1], parts[2], parts[3]).joinToString(":"), carolHost.value.toByteArray(), bobHost).encodePayload()
                event.copy(content = resealed)
            }
        })
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey))
        assertEquals(StoredSecretRecoveryState.REQUESTED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
    }

    @Test
    fun `enough declines and the request can never open`() = runBlocking<Unit> {
        val secret = held()
        val (alice, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "Please")
        network.pump(between = holders)
        StoredSecretRecoveryManager.decline(alice.db, alice.room, alice.publicKey, request.id, "Not now")
        StoredSecretRecoveryManager.decline(carol.db, carol.room, carol.publicKey, request.id)
        network.pump(between = holders)
        holders.forEach { device ->
            assertEquals(StoredSecretRecoveryState.DECLINED, device.db.storedSecretDao().getRecovery(request.id)!!.state, "device ${device.index}")
        }
        assertFalse(StoredSecretRecoveryManager.isAwaitingAnswer(alice.db, alice.db.storedSecretDao().getRecovery(request.id)!!, alice.publicKey))
    }

    @Test
    fun `leaving before reveal closes an OPENED recovery and deletes what could open it`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        network.pump(between = holders)
        assertEquals(StoredSecretRecoveryState.OPENED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)

        // This is the repository operation invoked by ON_STOP/disposal before Reveal.
        StoredSecretRecoveryManager.forget(bob.db, request.id, bob.publicKey)
        StoredSecretRecoveryManager.forget(bob.db, request.id, bob.publicKey)

        assertEquals(StoredSecretRecoveryState.CLOSED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
        assertTrue(partialsAt(bob, request.id).isEmpty())
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey))
        assertNull(StoredSecretRecoveryManager.reveal(bob.db, request.id, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `hide while REQUESTED closes it before quorum partials arrive`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        val requested = bob.db.storedSecretDao().getRecovery(request.id)!!
        val viewModel = GroupSecretViewModel(
            chatRoomId = network.roomId,
            secretId = secret.id,
            initialUIState = GroupSecretUIState.Loaded(
                localChatRoom = bob.room,
                secret = bob.secret(secret.id)!!,
                dealerName = "",
                holders = emptyList(),
                recoveries = listOf(
                    GroupSecretUIState.Recovery(requested, "", emptyList(), awaitsMe = false, isMine = true)
                ),
            ),
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            storedSecretRepository = DatabaseStoredSecretRepository(bob.db, MutableStateFlow(null)),
        )

        viewModel.hide()
        withTimeout(5_000) {
            while (bob.db.storedSecretDao().getRecovery(request.id)?.state != StoredSecretRecoveryState.CLOSED) delay(20)
        }
        network.pump(between = holders)

        assertEquals(StoredSecretRecoveryState.CLOSED, bob.db.storedSecretDao().getRecovery(request.id)!!.state)
        assertTrue(partialsAt(bob, request.id).isEmpty())
        assertNull(StoredSecretRecoveryManager.open(bob.db, request.id, bob.publicKey, bob.privateKey))
        assertNull(StoredSecretRecoveryManager.reveal(bob.db, request.id, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `real repository forget works after identity clearing and persistent database cold reopen`() = runBlocking<Unit> {
        val appDir = Files.createTempDirectory("stored-secret-recovery-reopen-").toFile()
        val passphrase = "stored-secret-recovery-reopen-passphrase"
        var persistentDb: GizaDatabase? = null
        var reopenedDb: GizaDatabase? = null
        var persistentBob: StoredSecretNetwork.Device? = null
        JvmKeyStore.lock()
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        fun openDatabase() = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            val db = openDatabase()
            persistentDb = db
            val alice = network.device(0)
            val bob = network.device(1, db)
            persistentBob = bob
            val carol = network.device(2)
            val secret = StoredSecretManager.deal(
                alice.db, alice.room, alice.publicKey, alice.privateKey,
                StoredSecretType.OPAQUE, "Office wifi", plaintext,
            )
            network.pump(between = holders)
            network.approveAllSigning(holders)
            val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
            network.pump(between = holders)
            StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
            network.pump(between = holders)
            assertEquals(StoredSecretRecoveryState.OPENED, db.storedSecretDao().getRecovery(request.id)!!.state)
            assertEquals(1, partialsAt(bob, request.id).size)
            assertEquals(plaintext, StoredSecretRecoveryManager.open(db, request.id, bob.publicKey, bob.privateKey))

            val privateKey = PrivateKey(ByteVector32(bob.privateKey))
            val activeIdentity = MutableStateFlow<Identity?>(
                Identity.signing(
                    id = privateKey.publicKey().xOnly().toWalletId(),
                    kind = IdentityKind.NostrSecret,
                    nostrPrivateKey = privateKey,
                    userPrefs = UserPrefs(
                        PreferenceDataStoreFactory.createWithPath { appDir.resolve("user.preferences_pb").absolutePath.toPath() }
                    ),
                    internalPrefs = InternalPrefs(
                        PreferenceDataStoreFactory.createWithPath { appDir.resolve("internal.preferences_pb").absolutePath.toPath() }
                    ),
                )
            )
            val liveRepository = DatabaseStoredSecretRepository(db, activeIdentity)
            assertEquals(bob.publicKey, liveRepository.activeUserPublicKey)
            activeIdentity.value = null
            assertNull(liveRepository.activeUserPublicKey)

            db.close()
            persistentDb = null
            network.devices.remove(bob)
            persistentBob = null
            JvmKeyStore.lock()
            JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
            val reopened = openDatabase()
            reopenedDb = reopened
            assertEquals(StoredSecretRecoveryState.OPENED, reopened.storedSecretDao().getRecovery(request.id)!!.state)
            assertEquals(plaintext, StoredSecretRecoveryManager.open(reopened, request.id, bob.publicKey, bob.privateKey))

            DatabaseStoredSecretRepository(reopened, activeIdentity).forget(request.id)

            assertEquals(StoredSecretRecoveryState.CLOSED, reopened.storedSecretDao().getRecovery(request.id)!!.state)
            assertTrue(
                reopened.marmotInnerEventDao()
                    .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                    .none {
                        StoredSecretEvents.parseRequestId(it.tags) == request.id &&
                            StoredSecretEvents.value(it.tags, StoredSecretEvents.TO_TAG) == bob.publicKey
                    }
            )
            assertNull(StoredSecretRecoveryManager.open(reopened, request.id, bob.publicKey, bob.privateKey))
            assertNull(StoredSecretRecoveryManager.reveal(reopened, request.id, bob.publicKey, bob.privateKey))
        } finally {
            persistentBob?.let(network.devices::remove)
            persistentDb?.close()
            reopenedDb?.close()
            JvmKeyStore.lock()
            appDir.deleteRecursively()
        }
    }

    @Test
    fun `reveal cannot overwrite a DECLINED recovery that wins before its commit`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, carol) = holders
        val request = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump(between = holders)
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, request.id)
        network.pump(between = holders)

        // Exercise reveal directly from REQUESTED, as an arrival/completion race can.
        bob.db.storedSecretDao().upsert(
            bob.db.storedSecretDao().getRecovery(request.id)!!.copy(state = StoredSecretRecoveryState.REQUESTED)
        )
        val before = bob.db.storedSecretDao().getRecovery(request.id)!!
        StoredSecretRecoveryManager.beforeRevealCommitForTest = {
            bob.db.storedSecretDao().markRecoveryDeclinedIfRequested(request.id, kotlin.time.Clock.System.now())
        }

        assertNull(StoredSecretRecoveryManager.reveal(bob.db, request.id, bob.publicKey, bob.privateKey))

        val after = bob.db.storedSecretDao().getRecovery(request.id)!!
        assertEquals(StoredSecretRecoveryState.DECLINED, after.state)
        assertEquals(before.walScrubPending, after.walScrubPending)
        assertEquals(before.walScrubGeneration, after.walScrubGeneration)
        assertEquals(1, partialsAt(bob, request.id).size)
    }

    @Test
    fun `a stored nsec is never opened`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.NSEC)
        val (_, bob) = holders
        assertFailsWith<IllegalStateException> {
            StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        }
    }

    @Test
    fun `a member who holds nothing cannot ask`() = runBlocking<Unit> {
        val secret = held()
        val dave = network.devices.last()
        assertFailsWith<IllegalStateException> {
            StoredSecretRecoveryManager.request(dave.db, dave.room, dave.publicKey, dave.privateKey, secret.id, "")
        }
    }
}
