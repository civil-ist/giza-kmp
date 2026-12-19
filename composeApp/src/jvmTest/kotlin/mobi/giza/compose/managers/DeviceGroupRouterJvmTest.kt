package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRouterJvmTest {
    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = 1_800_000_000L,
        database: GizaDatabase? = null,
    ) {
        val db = (database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())).also { databases += it }
        val owner = keys.pubKey.toHexKey()
        var allowAck = true
        val acked = mutableListOf<Event>()
        val attempts = mutableListOf<Event>()

        lateinit var manager: MarmotManager
            private set
        private var isEngineActive: () -> Boolean = { true }
        val stores = DeviceGroupStores(db, owner) { isEngineActive() }
        val engine: MarmotEngine = MarmotEngine(
            database = db,
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = null,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        attempts += event
                        if (!allowAck) {
                            false
                        } else {
                            acked += event
                            true
                        }
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { created -> isEngineActive = { created.isActive } }
        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores) { now }
        val groups get() = manager.deviceGroups!!
    }

    private suspend fun recordPublishedKeyPackage(target: Device, event: KeyPackageEvent) {
        val profileEventId = target.owner.take(32).padEnd(64, 'c')
        target.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = target.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        target.db.profileDao().upsert(
            Profile(publicKey = target.owner, userName = "dev", nostrEventId = profileEventId),
        )
        target.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
        )
        val raw = Base64.decode(event.content)
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = raw,
            ),
        )
    }

    @Test
    fun pairingPublishFailuresFailClosedAndRetryExactSignedWrap() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // startPairing failure keeps newDevice unset and succeeds on retry
        b.allowAck = false
        assertFailsWith<IllegalStateException> { b.router.startPairing() }
        assertFalse(b.router.confirmNewDevice())
        val firstAttempt = b.attempts.last()
        assertEquals(KeyPackageEvent.KIND, firstAttempt.kind)

        b.allowAck = true
        val sessionId = b.router.startPairing()
        val kpEvent = b.acked.filterIsInstance<KeyPackageEvent>().last()
        recordPublishedKeyPackage(a, kpEvent)
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // Deliver Request to A while A refuses publish ACKs: must return false and retain exact Answer wrap
        a.allowAck = false
        assertTrue(a.router.onGiftWrap(requestWrap))
        val failedAnswerWrap = a.attempts.last() as GiftWrapEvent
        assertFalse(a.router.answerPairing(sessionId))
        val retriedFailedAnswerWrap = a.attempts.last() as GiftWrapEvent
        assertEquals(failedAnswerWrap.id, retriedFailedAnswerWrap.id)

        a.allowAck = true
        assertTrue(a.router.answerPairing(sessionId))
        val ackedAnswerWrap = a.acked.last() as GiftWrapEvent
        assertEquals(failedAnswerWrap.id, ackedAnswerWrap.id)

        assertTrue(b.router.onGiftWrap(ackedAnswerWrap))
        val revealWrap = b.acked.last() as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(revealWrap))

        // Existing confirm failure preserves exact wrap and succeeds on retry
        a.allowAck = false
        assertFalse(a.router.confirmExistingDevice(sessionId))
        val failedConfirmExisting = a.attempts.last() as GiftWrapEvent
        a.allowAck = true
        assertTrue(a.router.confirmExistingDevice(sessionId))
        val ackedConfirmExisting = a.acked.last() as GiftWrapEvent
        assertEquals(failedConfirmExisting.id, ackedConfirmExisting.id)

        assertTrue(b.router.onGiftWrap(ackedConfirmExisting))

        // New device confirm failure preserves exact wrap and succeeds on retry
        b.allowAck = false
        assertFalse(b.router.confirmNewDevice())
        val failedConfirmNew = b.attempts.last() as GiftWrapEvent
        b.allowAck = true
        assertTrue(b.router.confirmNewDevice())
        val ackedConfirmNew = b.acked.last() as GiftWrapEvent
        assertEquals(failedConfirmNew.id, ackedConfirmNew.id)

        assertTrue(a.router.onGiftWrap(ackedConfirmNew))
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())
        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        assertEquals(groupId, b.groups.deviceGroupNostrId())
        assertFalse(b.groups.firstCommitDue())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertEquals(DeviceGroupTrust.Outcome.MADE, a.groups.trust().approvals.single().outcome)
    }

    @Test
    fun pendingLinkWelcomeHonorsMinEpochGateAndCorruptBlobFailsPreflight() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        a.engine.ensureRestored()
        val groupId = "a".repeat(64)
        val welcome = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = byteArrayOf(1, 2, 3),
            recipientPubKey = a.owner,
            keyPackageEventId = "b".repeat(64),
            relays = emptyList(),
            nostrGroupId = groupId,
            signer = NostrSignerInternal(account),
            createdAt = a.now,
        ).giftWrapEvent

        a.stores.savePendingLinkWelcome(
            PendingLinkWelcome(
                eventId = welcome.id,
                nostrGroupId = groupId,
                minEpoch = 1L,
                relays = listOf("wss://relay.invalid"),
                expiresAt = a.now + 3600L,
                eventJson = welcome.toJson(),
            ),
        )
        // Group is missing (not installed yet): must neither publish nor delete the persisted Welcome
        a.router.flushPendingWelcomes()
        assertEquals(0, a.acked.size)
        assertEquals(1, a.stores.loadPendingLinkWelcomes().size)

        // Corrupt persisted blob must fail closed in preflightRecovery()
        a.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(a.owner, "pending_link_welcomes", byteArrayOf(0, 1, 99)),
        )
        assertFailsWith<IllegalArgumentException> { a.stores.preflightRecovery() }
    }

    @Test
    fun firstCommitDueRecoversOnIdempotentReplayAndRestore() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())

        // Simulate crash right after Welcome ingestion, before stageFirstCommit() ran
        val decodedWelcome = assertNotNull(DeviceGroupDelivery.unwrapWelcome(welcomeWrap, b.manager.signer))
        b.manager.ingestWelcome(decodedWelcome)
        assertTrue(b.groups.firstCommitDue())

        // Idempotent replay completes the first commit
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        assertFalse(b.groups.firstCommitDue())
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertEquals(groupId, firstCommit.groupId())

        // Also prove ensureRestored() recovers firstCommitDue() directly on a fresh manager
        val preCommitB = Device(account)
        preCommitB.engine.ensureRestored()
        val sessionId2 = preCommitB.router.startPairing()
        recordPublishedKeyPackage(a, preCommitB.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(preCommitB.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(preCommitB.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(preCommitB.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId2))
        assertTrue(preCommitB.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(preCommitB.router.confirmNewDevice())
        // Reconcile A with B's first commit so A can approve device 3
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.onGiftWrap(preCommitB.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val welcome2 = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val decoded2 = assertNotNull(DeviceGroupDelivery.unwrapWelcome(welcome2, preCommitB.manager.signer))
        preCommitB.manager.ingestWelcome(decoded2)
        assertTrue(preCommitB.groups.firstCommitDue())

        // Fresh engine over preCommitB's persisted state recovers firstCommitDue during ensureRestored()
        val recovered = Device(account, database = preCommitB.db)
        preCommitB.engine.cancelForWipe()
        recovered.engine.ensureRestored()
        assertFalse(recovered.groups.firstCommitDue())
        assertTrue(recovered.acked.any { it is GroupEvent })
    }

    @Test
    fun unrestoredRouterEntriesDoNotDeadlockWithEnsureRestored() = runBlocking<Unit> {
        val account = KeyPair()
        val fresh = Device(account)
        // Calling engine.deviceGroupRouter!!.startPairing() directly on an unrestored engine must not self-deadlock
        val freshSessionId = withTimeout(10_000) { fresh.engine.deviceGroupRouter!!.startPairing() }
        assertTrue(freshSessionId.isNotEmpty())

        val a = Device(account)
        val b = Device(account)
        val sessionId = withTimeout(10_000) { b.router.startPairing() }
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(withTimeout(10_000) { a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent) })
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())
        val signer = NostrSignerInternal(account)
        val pendingWelcome = DeviceGroupDelivery.wrapWelcome(
            welcomeBytes = byteArrayOf(4, 5, 6),
            recipientPubKey = account.pubKey.toHexKey(),
            keyPackageEventId = "9".repeat(64),
            relays = listOf(com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl("wss://relay.invalid")),
            nostrGroupId = groupId,
            signer = signer,
            createdAt = TimeUtils.now(),
        ).giftWrapEvent
        a.stores.savePendingLinkWelcome(
            PendingLinkWelcome(
                eventId = pendingWelcome.id,
                nostrGroupId = groupId,
                minEpoch = 1L,
                relays = listOf("wss://relay.invalid"),
                expiresAt = TimeUtils.now() + 3600L,
                eventJson = pendingWelcome.toJson(),
            ),
        )

        // Fresh engine with persisted PendingLinkWelcome receiving engine.deviceGroupRouter!!.onGiftWrap() before ensureRestored()
        val recoveredA = Device(account, database = a.db)
        a.engine.cancelForWipe()
        assertTrue(withTimeout(10_000) { recoveredA.engine.deviceGroupRouter!!.onGiftWrap(welcomeWrap) })
        assertTrue(recoveredA.acked.any { it.id == pendingWelcome.id })
        assertTrue(recoveredA.stores.loadPendingLinkWelcomes().isEmpty())
    }
}
