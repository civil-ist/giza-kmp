package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.cryptography.storedsecret.SecretDealer
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.groupdm.AdminSeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretDeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretStatement
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.security.DatabaseSecretKeySource

/**
 * What a dealt key must never be mistaken for, and what a restart must finish: a deal that
 * names a key this device already holds, a ritual message that names a dealt key, and the
 * steps a crash can cut short between a deal and the group holding it.
 */
class StoredSecretResumeJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2)

    @AfterTest
    fun close() {
        StoredSecretManager.beforeDeclineBroadcastForTest = null
        StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
        network.close()
    }

    private suspend fun held(type: StoredSecretType = StoredSecretType.NSEC): mobi.giza.compose.database.model.StoredSecret {
        val alice = network.all().first()
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, "Treasury", KeyPair().privKey!!.toHex())
        network.pump()
        network.approveAllSigning()
        network.devices.forEach { assertEquals(StoredSecretState.HELD, it.secret(dealt.id)!!.state) }
        return dealt
    }

    private suspend fun assertDealSanitized(device: StoredSecretNetwork.Device, secret: StoredSecret) {
        val row = device.db.marmotInnerEventDao().getById(secret.dealEventId)
        if (row != null) {
            assertEquals("", row.content)
            assertTrue(StoredSecretEvents.parseShares(row.tags).isEmpty())
        }
    }

    @Test
    fun `a deal that names the room's own key is ignored, and the room's share is untouched`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val roomKey = bob.db.dkgSessionDao().getSessionById(network.ceremonyId, bob.publicKey)!!

        // A well-formed deal in every other respect, whose secret id is the room key's id.
        val secretId = network.ceremonyId
        val holders = StoredSecretManager.holdersOf(alice.db, alice.db.dkgSessionDao().getSessionById(network.ceremonyId, alice.publicKey)!!)
        val material = SecretDealer.deal(PrivateKey(ByteVector32("4".repeat(64))), holders.size, network.t, ByteArray(32) { 9 })
        val host = ChillDkgRitualManager.deriveHostSecretKey(alice.privateKey)
        val body = StoredSecretDeal(
            secret = secretId, type = StoredSecretType.NSEC.wire, label = "Hijack",
            thresholdPublicKey = material.thresholdPublicKey.value.toHex(),
            publicShares = material.publicShares.map { it.value.toHex() },
            threshold = network.t, holders = holders, dealerHostKey = host.publicKey().value.toHex(),
        ).encode()
        val sealed = AdminSeal.seal(body, host, holders.map { it.host })
        val shares = holders.mapIndexed { id, holder ->
            holder.host to Nip44.encrypt("${material.secretShares[id].value.toHex()}:$secretId", host.value.toByteArray(), holder.host.hexToByteArray().copyOfRange(1, 33)).encodePayload()
        }.toMap()
        val tags = arrayOf(
            arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
            arrayOf(StoredSecretEvents.HOST_KEY_TAG, host.publicKey().value.toHex()),
        ) + AdminSeal.slotTags(sealed.slots) + StoredSecretEvents.shareTags(shares)
        val deal = Event("d".repeat(64), alice.publicKey, 1_700_000_000, StoredSecretEvents.DEAL, tags, sealed.content, "")

        StoredSecretManager.process(bob.db, bob.room, deal, bob.publicKey, bob.privateKey)

        val after = bob.db.dkgSessionDao().getSessionById(network.ceremonyId, bob.publicKey)!!
        assertEquals(roomKey.secretShare, after.secretShare, "the room's share is the room's")
        assertEquals(KeyOrigin.CEREMONY, after.origin)
        assertNull(bob.secret(secretId))
    }

    @Test
    fun `a ritual FAILURE that names a dealt key fails nothing`() = runBlocking<Unit> {
        val secret = held()
        val (alice, bob) = network.devices
        val failure = Event(
            "f".repeat(64), alice.publicKey, 1_700_000_000, DkgRitualEvents.FAILURE,
            arrayOf(arrayOf("dkg_session", secret.id)), "walking away", "",
        )
        ChillDkgRitualManager.processRitualPayload(bob.db, bob.room, failure, bob.publicKey, bob.privateKey)
        val key = bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!
        assertEquals(DkgRitualStage.COMPLETE, key.stage)
        assertNotNull(key.secretShare)
        assertEquals(StoredSecretState.HELD, bob.secret(secret.id)!!.state)
    }

    @Test
    fun `a record signed before a crash takes effect on restart`() = runBlocking<Unit> {
        val (alice, bob, carol) = network.all()
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.OPAQUE, "Wifi", "hunter2")
        network.pump()
        network.approveAllSigning()
        // Carol's device died between COMPLETE and the record's effect: put it back as it was.
        val session = carol.db.frostSigningSessionDao().getSessionsForChatRoom(network.roomId, carol.publicKey).single()
        assertEquals(FrostSigningStage.COMPLETE, session.stage)
        carol.db.storedSecretDao().upsert(carol.secret(dealt.id)!!.copy(state = StoredSecretState.AWAITING_RECORD))

        assertTrue(StoredSecretManager.resume(carol.db, carol.publicKey, carol.privateKey) >= 1)
        assertEquals(StoredSecretState.HELD, carol.secret(dealt.id)!!.state)
        // And a second sweep finds nothing to do.
        assertEquals(0, StoredSecretManager.resume(carol.db, carol.publicKey, carol.privateKey))
        listOf(alice, bob).forEach { assertEquals(StoredSecretState.HELD, it.secret(dealt.id)!!.state) }
    }

    @Test
    fun `a holder that died before acking acks on restart, and the dealer proposes the record it missed`() = runBlocking<Unit> {
        val (alice, bob, carol) = network.all()
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Treasury", KeyPair().privKey!!.toHex())
        // Carol keeps the deal and dies before her ACK leaves: nothing of hers is carried.
        network.pump(hold = { event, _ -> event.publicKey == carol.publicKey })
        val mine = carol.db.marmotInnerEventDao().getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.ACK))
            .filter { it.publicKey == carol.publicKey }
        mine.forEach { carol.db.marmotInnerEventDao().deleteById(it.id) }
        val row = carol.db.storedSecretDao().getHolders(dealt.id).single { it.memberPublicKey == carol.publicKey }
        carol.db.storedSecretDao().upsertHolders(listOf(row.copy(ackedAt = null)))
        carol.db.storedSecretDao().upsert(carol.secret(dealt.id)!!.copy(state = StoredSecretState.DEALING))
        assertEquals(StoredSecretState.DEALING, alice.secret(dealt.id)!!.state)

        StoredSecretManager.resume(carol.db, carol.publicKey, carol.privateKey)
        assertEquals(1, network.outbox(carol).count { it.kind == StoredSecretEvents.ACK }, "Carol's ACK, sent once")
        StoredSecretManager.resume(carol.db, carol.publicKey, carol.privateKey)
        assertEquals(1, network.outbox(carol).count { it.kind == StoredSecretEvents.ACK }, "and not again")
        network.pump()
        assertNotNull(alice.secret(dealt.id)!!.recordSessionId, "every holder acked, so the dealer proposed the record")

        // Had the dealer died between the last ACK and proposing it, its restart proposes it.
        alice.db.storedSecretDao().upsert(alice.secret(dealt.id)!!.copy(recordSessionId = null))
        StoredSecretManager.resume(alice.db, alice.publicKey, alice.privateKey)
        assertNotNull(alice.secret(dealt.id)!!.recordSessionId)
    }

    @Test
    fun `a secret left RETIRED with an unwiped share before a crash is wiped on restart`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob) = network.devices
        assertNotNull(bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!.secretShare)

        // Simulate a crash after marking the row RETIRED but before wiping the share.
        bob.db.storedSecretDao().upsert(bob.secret(secret.id)!!.copy(state = StoredSecretState.RETIRED))

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        val wiped = bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!
        assertNull(wiped.secretShare)
        assertEquals("", wiped.round1Random)
        assertEquals("", wiped.round2AuxRandom)
        assertTrue(
            bob.db.keyShareDao().getGenerations(secret.id, bob.publicKey)
                .all { it.secretShare == null && it.state == ShareGenerationState.WIPED }
        )
        assertDealSanitized(bob, secret)
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `a secret left FAILED with an unwiped share before a crash is wiped on restart`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val dealt = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.NSEC, "Failing", KeyPair().privKey!!.toHex(),
        )
        network.pump()
        assertNotNull(bob.db.dkgSessionDao().getSessionById(dealt.id, bob.publicKey)!!.secretShare)

        // Simulate a crash after marking the row FAILED but before wiping the share.
        bob.db.storedSecretDao().upsert(
            bob.secret(dealt.id)!!.copy(state = StoredSecretState.FAILED, failureReason = "declined")
        )

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        val wiped = bob.db.dkgSessionDao().getSessionById(dealt.id, bob.publicKey)!!
        assertNull(wiped.secretShare)
        assertEquals("", wiped.round1Random)
        assertEquals("", wiped.round2AuxRandom)
        assertTrue(
            bob.db.keyShareDao().getGenerations(dealt.id, bob.publicKey)
                .all { it.secretShare == null && it.state == ShareGenerationState.WIPED }
        )
        assertDealSanitized(bob, dealt)
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `terminal crash cleanup detects a surviving DEAL even when every primary share is already clear`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (_, bob) = network.devices
        val key = bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!
        bob.db.dkgSessionDao().upsert(key.copy(secretShare = null, round1Random = "", round2AuxRandom = ""))
        bob.db.keyShareDao().getGenerations(secret.id, bob.publicKey).forEach { row ->
            bob.db.keyShareDao().upsert(row.copy(secretShare = null, state = ShareGenerationState.WIPED))
        }
        bob.db.storedSecretDao().upsert(
            bob.secret(secret.id)!!.copy(
                state = StoredSecretState.RETIRED,
                walScrubPending = false,
                walScrubGeneration = 0L,
            )
        )
        assertNotNull(bob.db.marmotInnerEventDao().getById(secret.dealEventId))

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertDealSanitized(bob, secret)
        assertFalse(bob.secret(secret.id)!!.walScrubPending)
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `a retired secret with cleared share rows and pending WAL scrub finishes scrubbing on restart`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob) = network.devices

        // Simulate crash after commit (rows cleared and RETIRED) but before WAL truncation verified.
        val key = bob.db.dkgSessionDao().getSessionById(secret.id, bob.publicKey)!!
        bob.db.dkgSessionDao().upsert(key.copy(secretShare = null, round1Random = "", round2AuxRandom = ""))
        bob.db.keyShareDao().getGenerations(secret.id, bob.publicKey).forEach { row ->
            bob.db.keyShareDao().upsert(row.copy(secretShare = null, state = ShareGenerationState.WIPED))
        }
        bob.db.storedSecretDao().upsert(bob.secret(secret.id)!!.copy(state = StoredSecretState.RETIRED, walScrubPending = true))

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertEquals(false, bob.secret(secret.id)!!.walScrubPending)
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `a closed recovery left with partials and pending WAL scrub before a crash is cleaned on restart`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob) = network.devices
        val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump()
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
        network.pump()

        // Simulate crash after marking CLOSED with walScrubPending = true before partial deletion/scrub completed.
        val closed = bob.db.storedSecretDao().getRecovery(req.id)!!.copy(
            state = StoredSecretRecoveryState.CLOSED,
            walScrubPending = true,
        )
        bob.db.storedSecretDao().upsert(closed)
        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                .any { StoredSecretEvents.parseRequestId(it.tags) == req.id }
        )

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                .none { StoredSecretEvents.parseRequestId(it.tags) == req.id }
        )
        assertEquals(false, bob.db.storedSecretDao().getRecovery(req.id)!!.walScrubPending)
        assertNull(StoredSecretRecoveryManager.open(bob.db, req.id, bob.publicKey, bob.privateKey))
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `an abandoned own OPENED recovery left by a crash before hide is closed and scrubbed on restart`() = runBlocking<Unit> {
        val appDir = Files.createTempDirectory("stored-secret-opened-restart").toFile()
        val passphrase = "test-passphrase-for-opened-restart"
        var firstDb: mobi.giza.compose.database.GizaDatabase? = null
        var reopenedDb: mobi.giza.compose.database.GizaDatabase? = null
        var bobDevice: StoredSecretNetwork.Device? = null
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        fun openDb() = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            JvmKeyStore.lock()
            JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
            val db = openDb()
            firstDb = db
            val alice = network.device(0)
            val bob = network.device(1, db)
            val carol = network.device(2)
            bobDevice = bob
            val holders = listOf(alice, bob, carol)

            val secret = StoredSecretManager.deal(
                alice.db, alice.room, alice.publicKey, alice.privateKey,
                StoredSecretType.OPAQUE, "Restart test", "opened plaintext",
            )
            network.pump(between = holders)
            network.approveAllSigning(holders)

            val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
            network.pump(between = holders)
            StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
            network.pump(between = holders)

            assertEquals(StoredSecretRecoveryState.OPENED, db.storedSecretDao().getRecovery(req.id)!!.state)
            assertEquals("opened plaintext", StoredSecretRecoveryManager.open(db, req.id, bob.publicKey, bob.privateKey))

            // Simulate process death before GroupSecretViewModel.hide() commits.
            val bobPub = bob.publicKey
            val bobPriv = bob.privateKey
            db.close()
            firstDb = null
            network.devices.remove(bob)
            bobDevice = null
            JvmKeyStore.lock()
            JvmKeyStore.unlock(passphrase.toCharArray(), appDir)

            val reopened = openDb()
            reopenedDb = reopened
            assertEquals(StoredSecretRecoveryState.OPENED, reopened.storedSecretDao().getRecovery(req.id)!!.state)

            assertTrue(StoredSecretManager.resume(reopened, bobPub, bobPriv) >= 1)
            val cleaned = reopened.storedSecretDao().getRecovery(req.id)!!
            assertEquals(StoredSecretRecoveryState.CLOSED, cleaned.state)
            assertFalse(cleaned.walScrubPending)
            assertTrue(
                reopened.marmotInnerEventDao()
                    .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                    .none { StoredSecretEvents.parseRequestId(it.tags) == req.id }
            )
            assertNull(StoredSecretRecoveryManager.open(reopened, req.id, bobPub, bobPriv))
            assertNull(StoredSecretRecoveryManager.reveal(reopened, req.id, bobPub, bobPriv))
            assertEquals(0, StoredSecretManager.resume(reopened, bobPub, bobPriv))
        } finally {
            bobDevice?.let(network.devices::remove)
            firstDb?.close()
            reopenedDb?.close()
            JvmKeyStore.lock()
            appDir.deleteRecursively()
        }
    }

    @Test
    fun `an abandoned own REQUESTED recovery left by a crash before hide is closed on restart and rejects late partials`() = runBlocking<Unit> {
        val appDir = Files.createTempDirectory("stored-secret-requested-restart").toFile()
        val passphrase = "test-passphrase-for-requested-restart"
        var firstDb: mobi.giza.compose.database.GizaDatabase? = null
        var reopenedDb: mobi.giza.compose.database.GizaDatabase? = null
        var bobDevice: StoredSecretNetwork.Device? = null
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        fun openDb() = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            JvmKeyStore.lock()
            JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
            val db = openDb()
            firstDb = db
            val alice = network.device(0)
            val bob = network.device(1, db)
            val carol = network.device(2)
            bobDevice = bob
            val holders = listOf(alice, bob, carol)

            val secret = StoredSecretManager.deal(
                alice.db, alice.room, alice.publicKey, alice.privateKey,
                StoredSecretType.OPAQUE, "Requested restart", "requested plaintext",
            )
            network.pump(between = holders)
            network.approveAllSigning(holders)

            val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
            network.pump(between = holders)
            assertEquals(StoredSecretRecoveryState.REQUESTED, db.storedSecretDao().getRecovery(req.id)!!.state)

            val bobRoom = bob.room
            val bobPub = bob.publicKey
            val bobPriv = bob.privateKey
            db.close()
            firstDb = null
            network.devices.remove(bob)
            bobDevice = null
            JvmKeyStore.lock()
            JvmKeyStore.unlock(passphrase.toCharArray(), appDir)

            val reopened = openDb()
            reopenedDb = reopened
            assertEquals(StoredSecretRecoveryState.REQUESTED, reopened.storedSecretDao().getRecovery(req.id)!!.state)

            assertTrue(StoredSecretManager.resume(reopened, bobPub, bobPriv) >= 1)
            val closed = reopened.storedSecretDao().getRecovery(req.id)!!
            assertEquals(StoredSecretRecoveryState.CLOSED, closed.state)
            assertFalse(closed.walScrubPending)
            assertEquals(0, StoredSecretManager.resume(reopened, bobPub, bobPriv))

            // A late partial arriving in the new session must not transition CLOSED to OPENED.
            StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
            val partialRow = alice.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                .single { StoredSecretEvents.parseRequestId(it.tags) == req.id }
            reopened.marmotInnerEventDao().upsert(partialRow)
            val partialEvent = Event(
                partialRow.id,
                partialRow.publicKey,
                partialRow.createdAt.epochSeconds,
                partialRow.kind,
                partialRow.tags,
                partialRow.content,
                "",
            )
            StoredSecretManager.process(reopened, bobRoom, partialEvent, bobPub, bobPriv)

            val afterLate = reopened.storedSecretDao().getRecovery(req.id)!!
            assertEquals(StoredSecretRecoveryState.CLOSED, afterLate.state)
            assertFalse(afterLate.walScrubPending)
            assertTrue(
                reopened.marmotInnerEventDao()
                    .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                    .none { StoredSecretEvents.parseRequestId(it.tags) == req.id }
            )
            assertNull(StoredSecretRecoveryManager.open(reopened, req.id, bobPub, bobPriv))
            assertNull(StoredSecretRecoveryManager.reveal(reopened, req.id, bobPub, bobPriv))
        } finally {
            bobDevice?.let(network.devices::remove)
            firstDb?.close()
            reopenedDb?.close()
            JvmKeyStore.lock()
            appDir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent partial deletion preserves walScrubPending when an earlier scrub finishes`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob, carol) = network.devices
        val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump()
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
        network.pump()

        val firstScrubStarted = CompletableDeferred<Unit>()
        val releaseFirstScrub = CompletableDeferred<Unit>()
        var scrubCalls = 0
        StoredSecretWalScrub.verifyScrub = { db ->
            scrubCalls++
            when (scrubCalls) {
                1 -> {
                    firstScrubStarted.complete(Unit)
                    releaseFirstScrub.await()
                    true
                }
                2 -> false
                else -> db.scrubFreedPagesVerified()
            }
        }

        val revealJob = launch {
            assertNotNull(StoredSecretRecoveryManager.reveal(bob.db, req.id, bob.publicKey, bob.privateKey))
        }
        withTimeout(2_000) { firstScrubStarted.await() }

        // A late partial arrives for the now-CLOSED request and is deleted while scrub #1 is still in flight.
        StoredSecretRecoveryManager.approve(carol.db, carol.room, carol.publicKey, carol.privateKey, req.id)
        val latePartial = carol.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
            .single { StoredSecretEvents.parseRequestId(it.tags) == req.id && it.publicKey == carol.publicKey }
        bob.db.marmotInnerEventDao().upsert(latePartial)
        val latePartialEvent = Event(
            id = latePartial.id,
            pubKey = latePartial.publicKey,
            createdAt = latePartial.createdAt.epochSeconds,
            kind = latePartial.kind,
            tags = latePartial.tags,
            content = latePartial.content,
            sig = "",
        )
        StoredSecretRecoveryManager.process(bob.db, bob.room, latePartialEvent, bob.publicKey, bob.privateKey)

        // Release scrub #1: it must NOT clear walScrubPending because scrub #2 failed after a newer deletion.
        releaseFirstScrub.complete(Unit)
        revealJob.join()

        assertTrue(
            bob.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                .none { StoredSecretEvents.parseRequestId(it.tags) == req.id }
        )
        assertTrue(bob.db.storedSecretDao().getRecovery(req.id)!!.walScrubPending)

        // Restart recovery scrub retries and clears walScrubPending once verified.
        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertFalse(bob.db.storedSecretDao().getRecovery(req.id)!!.walScrubPending)
    }

    @Test
    fun `file backed terminal wipe leaves no sealed share canary in aux db sidecars for either secret type`() = runBlocking<Unit> {
        val appDir = Files.createTempDirectory("stored-secret-deal-purge-").toFile()
        val passphrase = "stored-secret-deal-purge-passphrase"
        JvmKeyStore.lock()
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        val db = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            listOf(StoredSecretType.NSEC, StoredSecretType.OPAQUE).forEachIndexed { index, type ->
                val dealer = KeyPair()
                val holder = KeyPair()
                val holderPublic = holder.pubKey.toHexKey()
                val dealerPublic = dealer.pubKey.toHexKey()
                val roomId = "${index + 1}".padEnd(64, 'a')
                val secretId = "${index + 3}".padEnd(64, 'b')
                val dealEventId = "${index + 5}".padEnd(64, 'c')
                val profileEventId = "f$holderPublic".take(64)
                db.nostrEventDao().upsert(
                    NostrEvent(id = profileEventId, pubKey = holderPublic, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
                )
                db.profileDao().upsert(Profile(publicKey = holderPublic, nostrEventId = profileEventId))
                db.chatRoomDao().upsert(
                    ChatRoom(id = roomId, userPublicKey = holderPublic, subject = "Purge", description = null, mlsGroupState = null)
                )

                val dealerHost = ChillDkgRitualManager.deriveHostSecretKey(dealer.privKey!!)
                val holderHost = ChillDkgRitualManager.deriveHostSecretKey(holder.privKey!!)
                val share = PrivateKey(ByteVector32((index + 9).toString().padEnd(64, '1')))
                val sharePlaintext = "${share.value.toHex()}:$secretId"
                val canary = Nip44.encrypt(
                    sharePlaintext,
                    dealerHost.value.toByteArray(),
                    holderHost.publicKey().value.toHex().hexToByteArray().copyOfRange(1, 33),
                ).encodePayload()
                val tags = arrayOf(
                    arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
                    arrayOf(StoredSecretEvents.HOST_KEY_TAG, dealerHost.publicKey().value.toHex()),
                ) + StoredSecretEvents.shareTags(mapOf(holderHost.publicKey().value.toHex() to canary))
                db.marmotInnerEventDao().upsert(
                    MarmotInnerEvent(
                        id = dealEventId,
                        publicKey = dealerPublic,
                        chatRoomId = roomId,
                        kind = StoredSecretEvents.DEAL,
                        tags = tags,
                        content = "sealed deal body $type",
                        createdAt = Clock.System.now(),
                    )
                )
                db.storedSecretDao().upsert(
                    StoredSecret(
                        id = secretId,
                        chatRoomId = roomId,
                        userPublicKey = holderPublic,
                        type = type,
                        label = "Purged $type",
                        thresholdPublicKey = share.publicKey().value.toHex(),
                        threshold = 2,
                        dealerPublicKey = dealerPublic,
                        dealEventId = dealEventId,
                        dealHash = "ab".repeat(32),
                        state = StoredSecretState.RETIRED,
                    )
                )
                assertEquals(
                    sharePlaintext,
                    Nip44.decrypt(canary, holderHost.value.toByteArray(), dealerHost.publicKey().value.toHex().hexToByteArray().copyOfRange(1, 33)),
                )

                assertTrue(StoredSecretManager.resume(db, holderPublic, holder.privKey!!) >= 1)
                val purged = db.marmotInnerEventDao().getById(dealEventId)!!
                assertEquals("", purged.content)
                assertTrue(StoredSecretEvents.parseShares(purged.tags).isEmpty())
                assertEquals(0, StoredSecretManager.resume(db, holderPublic, holder.privKey!!))

                val databaseFiles = appDir.walkTopDown().filter { it.isFile && it.name.startsWith("aux.db") }.toList()
                assertTrue(databaseFiles.isNotEmpty())
                databaseFiles.forEach { file ->
                    assertFalse(
                        file.readBytes().toString(Charsets.ISO_8859_1).contains(canary),
                        "$type sealed share survived in ${file.name}",
                    )
                }
            }
        } finally {
            db.close()
            JvmKeyStore.lock()
            appDir.deleteRecursively()
        }
    }

    @Test
    fun `two processes sharing aux db preserve walScrubPending when a second process deletes a late partial and fails its scrub`() = runBlocking<Unit> {
        val appDir = Files.createTempDirectory("stored-secret-two-proc-").toFile()
        val passphrase = "stored-secret-two-proc-passphrase"
        val alicePub = network.members[0]
        val bobPub = network.members[1]
        val bobPriv = network.keyPairs[1].privKey!!
        val carolPub = network.members[2]
        val roomId = network.roomId
        val secretId = "a1".repeat(32)
        val requestId = "b2".repeat(32)
        val partial1Id = "c3".repeat(32)
        val partial2Id = "d4".repeat(32)

        JvmKeyStore.lock()
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        val db = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            val profileEventId = "f0${bobPub}".take(64)
            db.nostrEventDao().upsert(NostrEvent(id = profileEventId, pubKey = bobPub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = bobPub, nostrEventId = profileEventId))
            db.chatRoomDao().upsert(
                ChatRoom(id = roomId, userPublicKey = bobPub, subject = "Ekklesia", description = SharedKeyDerivation.describe("Admins."), mlsGroupState = "00")
            )
            db.storedSecretDao().upsert(
                StoredSecret(
                    id = secretId,
                    chatRoomId = roomId,
                    userPublicKey = bobPub,
                    type = StoredSecretType.OPAQUE,
                    label = "Shared",
                    thresholdPublicKey = bobPub,
                    threshold = 2,
                    dealerPublicKey = alicePub,
                    dealEventId = "e5".repeat(32),
                    dealHash = "f6".repeat(32),
                    state = StoredSecretState.HELD,
                )
            )
            db.storedSecretDao().upsert(
                StoredSecretRecovery(
                    id = requestId,
                    secretId = secretId,
                    requesterPublicKey = bobPub,
                    requesterHostKey = "02" + "1".repeat(64),
                    reason = "",
                    state = StoredSecretRecoveryState.CLOSED,
                    walScrubPending = false,
                    walScrubGeneration = 0L,
                )
            )
            db.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = partial1Id,
                    publicKey = alicePub,
                    chatRoomId = roomId,
                    kind = StoredSecretEvents.RECOVERY_PARTIAL,
                    tags = arrayOf(
                        arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
                        arrayOf(StoredSecretEvents.REQUEST_TAG, requestId),
                        arrayOf(StoredSecretEvents.TO_TAG, bobPub),
                    ),
                    content = "partial-1",
                    createdAt = Clock.System.now(),
                )
            )

            val firstScrubCheckpointed = CompletableDeferred<Unit>()
            val releaseFirstScrub = CompletableDeferred<Unit>()
            var processACalls = 0
            StoredSecretWalScrub.verifyScrub = { database ->
                processACalls++
                if (processACalls == 1) {
                    val ok = database.scrubFreedPagesVerified()
                    firstScrubCheckpointed.complete(Unit)
                    releaseFirstScrub.await()
                    ok
                } else {
                    database.scrubFreedPagesVerified()
                }
            }

            // Process A deletes partial1 (generation -> 1), finishes WAL checkpoint, and pauses before DB clear.
            val forgetJob = launch(Dispatchers.IO) {
                StoredSecretRecoveryManager.forget(db, requestId, bobPub)
            }
            withTimeout(10_000) { firstScrubCheckpointed.await() }

            // Process B opens the same aux.db, deletes a late partial2 (generation -> 2), and fails its scrub.
            val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
            val classpath = System.getProperty("java.class.path")
            val process = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "mobi.giza.compose.managers.StoredSecretTwoProcessScrubProbe",
                appDir.absolutePath,
                passphrase,
                roomId,
                secretId,
                requestId,
                bobPub,
                partial2Id,
                carolPub,
            ).redirectErrorStream(true).start()
            val outputBuf = StringBuilder()
            val reader = Thread {
                process.inputStream.bufferedReader().use { outputBuf.append(it.readText()) }
            }.apply { start() }
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(2_000)
                error("StoredSecretTwoProcessScrubProbe timed out (output=$outputBuf)")
            }
            reader.join(5_000)
            assertEquals(0, process.exitValue(), "Child probe failed: $outputBuf")

            // Releasing Process A's stale clear for generation 1 must leave Process B's pending marker intact.
            releaseFirstScrub.complete(Unit)
            forgetJob.join()

            val afterRace = db.storedSecretDao().getRecovery(requestId)!!
            assertTrue(afterRace.walScrubPending, "Process A's stale scrub must not clear Process B's walScrubPending")
            assertEquals(2L, afterRace.walScrubGeneration)
            assertTrue(
                db.marmotInnerEventDao()
                    .getByChatRoomAndKinds(roomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
                    .none { StoredSecretEvents.parseRequestId(it.tags) == requestId }
            )

            // Restart recovery scrub verifies WAL and clears generation 2 cleanly.
            StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
            assertTrue(StoredSecretManager.resume(db, bobPub, bobPriv) >= 1)
            val reconciled = db.storedSecretDao().getRecovery(requestId)!!
            assertFalse(reconciled.walScrubPending)
            assertEquals(2L, reconciled.walScrubGeneration)
        } finally {
            StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
            db.close()
            JvmKeyStore.lock()
            appDir.deleteRecursively()
        }
    }

    @Test
    fun `conditional recovery state updates never overwrite a CLOSED row or its pending WAL scrub state`() = runBlocking<Unit> {
        val secret = held(StoredSecretType.OPAQUE)
        val (alice, bob, carol) = network.devices
        val req = StoredSecretRecoveryManager.request(bob.db, bob.room, bob.publicKey, bob.privateKey, secret.id, "")
        network.pump()
        StoredSecretRecoveryManager.approve(alice.db, alice.room, alice.publicKey, alice.privateKey, req.id)
        network.pump()

        StoredSecretWalScrub.verifyScrub = { false }
        assertNotNull(StoredSecretRecoveryManager.reveal(bob.db, req.id, bob.publicKey, bob.privateKey))
        val afterReveal = bob.db.storedSecretDao().getRecovery(req.id)!!
        assertEquals(StoredSecretRecoveryState.CLOSED, afterReveal.state)
        assertTrue(afterReveal.walScrubPending)
        assertEquals(1L, afterReveal.walScrubGeneration)

        // Direct conditional transitions and a late decline event must not overwrite CLOSED or scrub metadata.
        assertEquals(0, bob.db.storedSecretDao().markRecoveryOpenedIfRequested(req.id, Clock.System.now()))
        assertEquals(0, bob.db.storedSecretDao().markRecoveryDeclinedIfRequested(req.id, Clock.System.now()))
        val lateDecline = Event(
            id = "de".repeat(32),
            pubKey = carol.publicKey,
            createdAt = 1_700_000_100L,
            kind = StoredSecretEvents.RECOVERY_DECLINE,
            tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, secret.id), arrayOf(StoredSecretEvents.REQUEST_TAG, req.id)),
            content = "too late",
            sig = "",
        )
        StoredSecretRecoveryManager.process(bob.db, bob.room, lateDecline, bob.publicKey, bob.privateKey)

        val stillClosed = bob.db.storedSecretDao().getRecovery(req.id)!!
        assertEquals(StoredSecretRecoveryState.CLOSED, stillClosed.state)
        assertTrue(stillClosed.walScrubPending)
        assertEquals(1L, stillClosed.walScrubGeneration)

        StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertFalse(bob.db.storedSecretDao().getRecovery(req.id)!!.walScrubPending)
    }

    @Test
    fun `refusal tombstone and holder markers survive a crash before DECLINE broadcast`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val dealt = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.NSEC, "Atomic refusal", KeyPair().privKey!!.toHex(),
        )
        StoredSecretManager.beforeDeclineBroadcastForTest = {
            throw IllegalStateException("crash after refusal commit")
        }

        val crash = assertFailsWith<IllegalStateException> {
            network.pump(tamper = { event, to ->
                if (event.kind == StoredSecretEvents.DEAL && to.index == bob.index) {
                    event.copy(tags = event.tags.filterNot { tag ->
                        tag.size >= 2 && tag[0] == StoredSecretEvents.SHARE_TAG && tag[1] == network.hostKeys[bob.index]
                    }.toTypedArray())
                } else {
                    event
                }
            })
        }
        assertEquals("crash after refusal commit", crash.message)
        StoredSecretManager.beforeDeclineBroadcastForTest = null

        val failed = requireNotNull(bob.secret(dealt.id))
        assertEquals(StoredSecretState.FAILED, failed.state)
        val holders = bob.db.storedSecretDao().getHolders(dealt.id)
        assertEquals(network.devices.size, holders.size)
        val mine = holders.single { it.memberPublicKey == bob.publicKey }
        assertNotNull(mine.declinedAt)
        assertEquals(failed.failureReason, mine.declineReason)
        assertTrue(network.outbox(bob).none { it.kind == StoredSecretEvents.DECLINE })

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertEquals(1, network.outbox(bob).count { it.kind == StoredSecretEvents.DECLINE && StoredSecretEvents.parseSecretId(it.tags) == dealt.id })
    }

    @Test
    fun `bad deal is FAILED at first write and resume republishes a missing own DECLINE`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val dealt = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.NSEC, "Bad share", KeyPair().privKey!!.toHex(),
        )
        network.pump(tamper = { event, to ->
            if (event.kind == StoredSecretEvents.DEAL && to.index == bob.index) {
                event.copy(tags = event.tags.filterNot { tag ->
                    tag.size >= 2 && tag[0] == StoredSecretEvents.SHARE_TAG && tag[1] == network.hostKeys[bob.index]
                }.toTypedArray())
            } else {
                event
            }
        })
        assertEquals(StoredSecretState.FAILED, bob.secret(dealt.id)!!.state)
        assertEquals("The share sent to this device doesn't open", bob.secret(dealt.id)!!.failureReason)

        // Crash after the terminal tombstone but before Bob's DECLINE reached the outbox.
        bob.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(network.roomId, listOf(StoredSecretEvents.DECLINE))
            .filter { it.publicKey == bob.publicKey && StoredSecretEvents.parseSecretId(it.tags) == dealt.id }
            .forEach { bob.db.marmotInnerEventDao().deleteById(it.id) }

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertEquals(1, network.outbox(bob).count { it.kind == StoredSecretEvents.DECLINE && StoredSecretEvents.parseSecretId(it.tags) == dealt.id })
        StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey)
        assertEquals(1, network.outbox(bob).count { it.kind == StoredSecretEvents.DECLINE && StoredSecretEvents.parseSecretId(it.tags) == dealt.id })
        assertEquals(StoredSecretState.FAILED, bob.secret(dealt.id)!!.state)
    }

    @Test
    fun `resume consumes this devices stored DECLINE left between broadcast and terminal transition`() = runBlocking<Unit> {
        val (alice, bob) = network.all()
        val dealt = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.OPAQUE, "Crash after decline", "opaque plaintext",
        )
        network.pump(tamper = { event, to ->
            if (event.kind == StoredSecretEvents.DEAL && to.index == bob.index) {
                event.copy(tags = event.tags.filterNot { tag ->
                    tag.size >= 2 && tag[0] == StoredSecretEvents.SHARE_TAG && tag[1] == network.hostKeys[bob.index]
                }.toTypedArray())
            } else {
                event
            }
        })
        assertEquals(StoredSecretState.FAILED, bob.secret(dealt.id)!!.state)

        // Re-create the old crash window: own DECLINE durable, local row not yet terminal.
        bob.db.storedSecretDao().upsert(
            bob.secret(dealt.id)!!.copy(
                state = StoredSecretState.DEALING,
                failureReason = null,
                walScrubPending = false,
            )
        )

        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertEquals(StoredSecretState.FAILED, bob.secret(dealt.id)!!.state)
        assertNull(bob.db.dkgSessionDao().getSessionById(dealt.id, bob.publicKey)?.secretShare)
        assertEquals(0, StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey))
    }

    @Test
    fun `record completion cannot overwrite FAILED terminal erasure state`() = runBlocking<Unit> {
        val (alice, bob, carol) = network.all()

        val failing = StoredSecretManager.deal(
            alice.db, alice.room, alice.publicKey, alice.privateKey,
            StoredSecretType.NSEC, "FailingRace", KeyPair().privKey!!.toHex(),
        )
        network.pump()
        StoredSecretWalScrub.verifyScrub = { false }
        val decline = Event(
            id = "fa".repeat(32),
            pubKey = carol.publicKey,
            createdAt = 1_700_000_200L,
            kind = StoredSecretEvents.DECLINE,
            tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, failing.id)),
            content = "bad share",
            sig = "",
        )
        StoredSecretManager.process(bob.db, bob.room, decline, bob.publicKey, bob.privateKey)
        val failedRow = bob.secret(failing.id)!!
        assertEquals(StoredSecretState.FAILED, failedRow.state)
        assertTrue(failedRow.walScrubPending)
        val failedGen = failedRow.walScrubGeneration
        assertTrue(failedGen >= 1L)
        assertNull(bob.db.dkgSessionDao().getSessionById(failing.id, bob.publicKey)!!.secretShare)

        val roomSessionA = FrostSigningSession(
            id = "f1".repeat(32),
            chatRoomId = network.roomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = bob.publicKey,
            dkgSessionId = network.ceremonyId,
            threshold = network.t,
            participantCount = 3,
            signerId = network.idOf[bob.index],
            stage = FrostSigningStage.COMPLETE,
        )
        val recordContentA = StoredSecretStatement(secret = failing.id, deal = failing.dealHash).encode()
        val recordAuthor = network.keyMaterial.thresholdPublicKey.xOnly().value.toHex()
        val recordIdA = EventHasher.hashId(pubKey = recordAuthor, createdAt = 1_700_000_201L, kind = StoredSecretEvents.RECORD, tags = emptyArray(), content = recordContentA)
        val recordEventA = Event(recordIdA, recordAuthor, 1_700_000_201L, StoredSecretEvents.RECORD, emptyArray(), recordContentA, "")

        StoredSecretManager.onSigned(bob.db, roomSessionA, listOf(recordEventA))
        assertEquals(0, bob.db.storedSecretDao().markAwaitingRecordIfDealing(failing.id, Clock.System.now()))
        assertEquals(0, bob.db.storedSecretDao().setRecordSessionIfUnset(failing.id, roomSessionA.id, Clock.System.now()))

        val afterRaceA = bob.secret(failing.id)!!
        assertEquals(StoredSecretState.FAILED, afterRaceA.state)
        assertTrue(afterRaceA.walScrubPending)
        assertEquals(failedGen, afterRaceA.walScrubGeneration)
        assertNull(bob.db.dkgSessionDao().getSessionById(failing.id, bob.publicKey)!!.secretShare)

        StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertFalse(bob.secret(failing.id)!!.walScrubPending)
    }

    @Test
    fun `record completion cannot overwrite RETIRED terminal erasure state`() = runBlocking<Unit> {
        val retiredSecret = held(StoredSecretType.NSEC)
        val (alice, bob) = network.devices
        StoredSecretWalScrub.verifyScrub = { false }
        StoredSecretManager.proposeRetire(bob.db, bob.room, bob.publicKey, retiredSecret.id)
        network.pump()
        network.approveAllSigning()
        val retiredRow = bob.secret(retiredSecret.id)!!
        assertEquals(StoredSecretState.RETIRED, retiredRow.state)
        assertTrue(retiredRow.walScrubPending)
        val retiredGen = retiredRow.walScrubGeneration
        assertTrue(retiredGen >= 1L)
        assertNull(bob.db.dkgSessionDao().getSessionById(retiredSecret.id, bob.publicKey)!!.secretShare)

        val recordAuthor = network.keyMaterial.thresholdPublicKey.xOnly().value.toHex()
        val roomSessionB = FrostSigningSession(
            id = "f2".repeat(32),
            chatRoomId = network.roomId,
            coordinatorPublicKey = alice.publicKey,
            userPublicKey = bob.publicKey,
            dkgSessionId = network.ceremonyId,
            threshold = network.t,
            participantCount = 3,
            signerId = network.idOf[bob.index],
            stage = FrostSigningStage.COMPLETE,
        )
        val recordContentB = StoredSecretStatement(secret = retiredSecret.id, deal = retiredSecret.dealHash).encode()
        val recordIdB = EventHasher.hashId(pubKey = recordAuthor, createdAt = 1_700_000_202L, kind = StoredSecretEvents.RECORD, tags = emptyArray(), content = recordContentB)
        val recordEventB = Event(recordIdB, recordAuthor, 1_700_000_202L, StoredSecretEvents.RECORD, emptyArray(), recordContentB, "")

        StoredSecretManager.onSigned(bob.db, roomSessionB, listOf(recordEventB))
        val afterRaceB = bob.secret(retiredSecret.id)!!
        assertEquals(StoredSecretState.RETIRED, afterRaceB.state)
        assertTrue(afterRaceB.walScrubPending)
        assertEquals(retiredGen, afterRaceB.walScrubGeneration)
        assertNull(bob.db.dkgSessionDao().getSessionById(retiredSecret.id, bob.publicKey)!!.secretShare)

        StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
        assertTrue(StoredSecretManager.resume(bob.db, bob.publicKey, bob.privateKey) >= 1)
        assertFalse(bob.secret(retiredSecret.id)!!.walScrubPending)
    }
}

/**
 * Child JVM process spawned by `StoredSecretResumeJvmTest` to verify cross-process SQL CAS on
 * `walScrubPending` / `walScrubGeneration` against a shared `aux.db`.
 */
object StoredSecretTwoProcessScrubProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val appDir = File(args[0])
        val passphrase = args[1]
        val roomId = args[2]
        val secretId = args[3]
        val requestId = args[4]
        val userPublicKey = args[5]
        val latePartialId = args[6]
        val senderPublicKey = args[7]

        JvmKeyStore.lock()
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        val db = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            StoredSecretWalScrub.verifyScrub = { false }
            runBlocking {
                db.marmotInnerEventDao().upsert(
                    MarmotInnerEvent(
                        id = latePartialId,
                        publicKey = senderPublicKey,
                        chatRoomId = roomId,
                        kind = StoredSecretEvents.RECOVERY_PARTIAL,
                        tags = arrayOf(
                            arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
                            arrayOf(StoredSecretEvents.REQUEST_TAG, requestId),
                            arrayOf(StoredSecretEvents.TO_TAG, userPublicKey),
                        ),
                        content = "partial-2",
                        createdAt = Clock.System.now(),
                    )
                )
                StoredSecretRecoveryManager.forget(db, requestId, userPublicKey)
                val row = db.storedSecretDao().getRecovery(requestId)
                if (row == null || !row.walScrubPending || row.walScrubGeneration != 2L) {
                    System.err.println("Unexpected recovery row in child process: $row")
                    kotlin.system.exitProcess(2)
                }
            }
        } finally {
            StoredSecretWalScrub.verifyScrub = { it.scrubFreedPagesVerified() }
            db.close()
            JvmKeyStore.lock()
        }
    }
}
