package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotWelcomeSender
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.MarmotGroupState
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.dao.currentProfileKeyPackageEventFor
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.NotesToSelf
import mobi.giza.compose.notifications.NotificationClassifier
import mobi.giza.compose.security.DatabaseStateRollbackException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRouterJvmTest {
    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = 1_800_000_000L,
        database: GizaDatabase? = null,
        defaultLabel: () -> String = { "Desktop" },
        bindToDatabase: Boolean = false,
    ) {
        val db = (database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())).also { databases += it }
        val owner = keys.pubKey.toHexKey()
        var allowAck = true
        var publishInterceptor: (suspend (Event) -> Boolean?)? = null
        val acked = mutableListOf<Event>()
        val attempts = mutableListOf<Event>()

        lateinit var manager: MarmotManager
            private set
        private var selfEngine: MarmotEngine? = null
        private var isEngineActive: () -> Boolean = { selfEngine?.isActive ?: true }
        val stores = DeviceGroupStores(db, owner) { isEngineActive() }
        private fun buildEngine(dbInstance: GizaDatabase): MarmotEngine = MarmotEngine(
            database = dbInstance,
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = null,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        attempts += event
                        val decision = publishInterceptor?.invoke(event) ?: allowAck
                        if (!decision) {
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
        ).also { selfEngine = it }
        val engine: MarmotEngine = if (bindToDatabase) {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance -> buildEngine(dbInstance) },
            )
            db.marmotEngine
        } else {
            buildEngine(db)
        }
        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, defaultLabel) { now }
        val groups get() = manager.deviceGroups!!
    }

    private suspend fun seedPeerProfileAndCurrentKeyPackage(
        targetDb: GizaDatabase,
        peerKeys: KeyPair,
        name: String = "Peer",
    ): MarmotKeyPackage {
        val peerHex = peerKeys.pubKey.toHexKey()
        val profileEventId = peerHex.take(32).padEnd(64, 'd')
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = peerHex,
                kind = 0,
                tags = emptyArray(),
                content = """{"name":"$name"}""",
                sig = "0".repeat(128),
            ),
        )
        targetDb.profileDao().upsert(
            Profile(publicKey = peerHex, displayName = name, userName = name, nostrEventId = profileEventId),
        )
        val (kpEvent, _) = currentProfileKeyPackageEventFor(peerKeys)
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = kpEvent.id,
                pubKey = kpEvent.pubKey,
                kind = kpEvent.kind,
                tags = kpEvent.tags,
                content = kpEvent.content,
                sig = kpEvent.sig,
                createdAt = Instant.fromEpochSeconds(kpEvent.createdAt),
            ),
        )
        val tlsBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
        return MarmotKeyPackage(
            id = kpEvent.id,
            publicKey = peerHex,
            tlsEncodedMarmotKeyPackage = tlsBytes,
            profile = MarmotProfile.CURRENT.wireName,
        ).also { targetDb.marmotKeyPackageDao().upsert(it) }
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

    private suspend fun pairDevicesOverSas(a: Device, b: Device, label: String = "Second Phone"): Triple<String, GroupEvent, List<SasEmojiSymbol>> {
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val revealWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(a.router.onGiftWrap(revealWrap))

        val bComparing = b.router.state.value.newDevicePairing as NewDevicePairingPhase.Comparing
        val aComparing = a.router.state.value.incomingRequests.single().state as IncomingLinkRequestState.Comparing
        assertEquals(7, bComparing.emojis.size)
        assertEquals(bComparing.emojis, aComparing.emojis)

        // Duplicate tap before commit stays idempotent and not Linked yet
        assertTrue(a.router.confirmExistingDevice(sessionId, label))
        assertTrue(a.router.confirmExistingDevice(sessionId, label))
        assertFalse(a.router.state.value.isLinked)
        assertTrue(a.router.state.value.incomingRequests.single().state is IncomingLinkRequestState.WaitingForNewDeviceConfirm)

        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(b.router.confirmNewDevice())
        assertFalse(b.router.state.value.isLinked)
        assertTrue(b.router.state.value.newDevicePairing is NewDevicePairingPhase.WaitingForWelcome)

        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        // New device B is still NOT marked linked until its first Commit completes
        assertTrue(a.router.state.value.incomingRequests.single().state is IncomingLinkRequestState.WaitingForFirstCommit)
        assertEquals(DeviceRosterStatus.FINISHING_LINK, a.router.state.value.otherDevices.single().status)
        assertFalse(a.router.state.value.otherDevices.single().canRemove)

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val decodedWelcome = assertNotNull(DeviceGroupDelivery.unwrapWelcome(welcomeWrap, b.manager.signer))
        b.manager.ingestWelcome(decodedWelcome)
        assertTrue(b.router.refresh())
        // Welcome ingested but first commit not yet sent: still NOT Linked
        assertFalse(b.router.state.value.isLinked)
        assertTrue(b.router.state.value.newDevicePairing is NewDevicePairingPhase.FinishingFirstCommit)

        b.router.completePendingFirstCommit()
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(b.router.state.value.isLinked)
        assertTrue(b.router.state.value.newDevicePairing is NewDevicePairingPhase.Linked)

        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.state.value.isLinked)
        assertEquals(IncomingLinkRequestState.Linked, a.router.state.value.incomingRequests.single().state)
        assertEquals(DeviceRosterStatus.ACTIVE, a.router.state.value.otherDevices.single().status)
        assertTrue(a.router.state.value.otherDevices.single().canRemove)
        return Triple(sessionId, firstCommit, bComparing.emojis)
    }

    @Test
    fun sasHappyPathShowsLinkedOnlyAfterFirstCommitAndUpdatesGroupedRoster() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val (_, _, emojis) = pairDevicesOverSas(a, b, label = "Work Phone")
        assertEquals(7, emojis.size)

        val aSnapshot = a.router.state.value
        assertNotNull(aSnapshot.thisDevice)
        assertEquals(1, aSnapshot.otherDevices.size)
        assertEquals("Work Phone", aSnapshot.otherDevices.single().label)
        assertTrue(aSnapshot.otherDevices.single().canRemove)

        val bSnapshot = b.router.state.value
        assertNotNull(bSnapshot.thisDevice)
        assertEquals("Work Phone", bSnapshot.thisDevice?.label)
        assertEquals(1, bSnapshot.otherDevices.size)
    }

    @Test
    fun declineMismatchTimeoutCompetingRequestsAndPostRestartCancelBehaveSafely() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b1 = Device(account)
        val b2 = Device(account)
        a.engine.ensureRestored()
        b1.engine.ensureRestored()
        b2.engine.ensureRestored()

        // 1. Mismatch on new device
        val sMismatch = b1.router.startPairing()
        recordPublishedKeyPackage(a, b1.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b1.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b1.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b1.router.rejectNewDeviceSas())
        val endedMismatch = b1.router.state.value.newDevicePairing as NewDevicePairingPhase.Ended
        assertEquals(DeviceLinkEndReason.CODES_DIFFER, endedMismatch.reason)
        assertTrue(a.router.onGiftWrap(b1.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertEquals(DeviceLinkEndReason.CODES_DIFFER, (a.router.state.value.incomingRequests.single().state as IncomingLinkRequestState.Ended).reason)
        a.router.dismissIncomingPrompt(sMismatch)
        assertTrue(a.router.state.value.incomingRequests.isEmpty())

        // 2. Competing requests lock approval until second request is declined, plus timeout
        a.now += 10L
        b1.now = a.now
        b2.now = a.now
        val s1 = b1.router.startPairing()
        recordPublishedKeyPackage(a, b1.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b1.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b1.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b1.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val s2 = b2.router.startPairing()
        recordPublishedKeyPackage(a, b2.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b2.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.state.value.competingRequests)
        assertFalse(a.router.confirmExistingDevice(s1))

        assertTrue(a.router.declineIncomingPairing(s2))
        val declinedItem = a.router.state.value.incomingRequests.first { it.sessionId == s2 }
        assertEquals(DeviceLinkEndReason.DECLINED, (declinedItem.state as IncomingLinkRequestState.Ended).reason)
        assertFalse(a.router.state.value.competingRequests)
        assertTrue(a.router.rejectIncomingPairing(s1))
        assertEquals(DeviceLinkEndReason.CODES_DIFFER, (a.router.state.value.incomingRequests.first { it.sessionId == s1 }.state as IncomingLinkRequestState.Ended).reason)
        a.router.dismissIncomingPrompt(s1)
        a.router.dismissIncomingPrompt(s2)

        // 3. Timeout via tick()
        a.now += 100L
        b1.now = a.now
        b1.router.startPairing()
        b1.now += 3600L
        b1.router.tick()
        assertEquals(DeviceLinkEndReason.TIMED_OUT, (b1.router.state.value.newDevicePairing as NewDevicePairingPhase.Ended).reason)

        // 4. Cancel after restart over persisted pending link
        val bPersist = Device(account)
        bPersist.engine.ensureRestored()
        bPersist.now = a.now
        val sCancel = bPersist.router.startPairing()
        recordPublishedKeyPackage(a, bPersist.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(bPersist.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(bPersist.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(bPersist.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sCancel))
        assertTrue(bPersist.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(bPersist.router.confirmNewDevice())
        assertNotNull(bPersist.groups.trust().pendingLink)

        val restarted = Device(account, now = a.now, database = bPersist.db)
        bPersist.engine.cancelForWipe()
        restarted.engine.ensureRestored()
        assertTrue(restarted.router.refresh())
        assertTrue(restarted.router.state.value.newDevicePairing is NewDevicePairingPhase.WaitingForWelcome)
        assertTrue(restarted.router.cancelNewDevicePairing())
        assertEquals(DeviceLinkEndReason.CANCELLED, (restarted.router.state.value.newDevicePairing as NewDevicePairingPhase.Ended).reason)
        assertEquals(null, restarted.groups.trust().pendingLink)
    }

    @Test
    fun renameKeepWhileInactiveRemoveAndLocalUnlinkPreserveUnrelatedProfile() = runBlocking<Unit> {
        val accountA = KeyPair()
        val accountB = KeyPair()
        val sharedDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

        val a1 = Device(accountA, database = sharedDb)
        val a2 = Device(accountA)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Laptop")
        val a1CommitsAfterPair = a1.acked.count { it is GroupEvent }

        val laptopSlot = a1.router.state.value.otherDevices.single().slot
        assertTrue(a1.router.renameDevice(laptopSlot, "Renamed Laptop"))
        assertEquals("Renamed Laptop", a1.router.state.value.otherDevices.single().label)

        assertTrue(a1.router.setKeepWhileInactive(laptopSlot, true))
        assertTrue(a1.router.state.value.otherDevices.single().keepWhileInactive)
        assertTrue(a1.router.setKeepWhileInactive(laptopSlot, false))
        assertFalse(a1.router.state.value.otherDevices.single().keepWhileInactive)

        // When removal ACK fails, device surfaces under beingRemovedDevices without disappearing silently;
        // once ACK resumes, tick() retries the pending publish obligation cleanly.
        a1.allowAck = false
        assertFalse(a1.router.removeDevice(laptopSlot))
        assertEquals(1, a1.router.state.value.beingRemovedDevices.size)
        a1.allowAck = true
        a1.router.tick()
        assertTrue(a1.router.state.value.otherDevices.isEmpty())
        assertTrue(a1.router.state.value.beingRemovedDevices.isEmpty())

        // Unrelated account B has its own trusted group; local unlink of A leaves B intact
        val bDevice = Device(accountB, database = sharedDb)
        val bPeer = Device(accountB)
        bDevice.engine.ensureRestored()
        bPeer.engine.ensureRestored()
        pairDevicesOverSas(bDevice, bPeer, label = "B Peer")

        // Deliver a1's post-pair commits (rename, settings updates, removal) in epoch order to a2
        a1.acked.filterIsInstance<GroupEvent>().drop(a1CommitsAfterPair).forEach { commit ->
            assertTrue(a2.router.onGroupEvent(commit))
        }
        assertTrue(a2.router.state.value.isUnlinked)
        assertTrue(a2.router.completeLocalUnlink())
        assertFalse(a2.router.state.value.isUnlinked)
        assertFalse(a2.router.state.value.isLinked)

        assertTrue(bDevice.router.refresh())
        assertTrue(bDevice.router.state.value.isLinked)
        assertEquals(1, bDevice.router.state.value.otherDevices.size)
    }

    @Test
    fun unknownIsNotEmptyRetainsPriorRosterOnReadErrorAndRecoversOnRetry() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Tablet")

        val priorThis = assertNotNull(a.router.state.value.thisDevice)
        val priorOthers = a.router.state.value.otherDevices
        assertEquals(1, priorOthers.size)

        a.router.readStateHookForTest = { error("transient sqlite read failure") }
        assertFalse(a.router.refresh())
        val degraded = a.router.state.value
        assertEquals(DeviceGroupReadError.STATE_READ_FAILED, degraded.readError)
        assertEquals(priorThis, degraded.thisDevice)
        assertEquals(priorOthers, degraded.otherDevices)

        a.router.readStateHookForTest = null
        assertTrue(a.router.refresh())
        assertEquals(null, a.router.state.value.readError)
        assertEquals(priorOthers, a.router.state.value.otherDevices)
    }

    @Test
    fun requestPublishTimeoutRetainsSessionAndWrapAndAllowsCancelOrAnswer() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b1 = Device(account)
        a.engine.ensureRestored()
        b1.engine.ensureRestored()

        // Relay acks KeyPackage, then OK times out on REQUEST (sendEVENT already left the client).
        b1.publishInterceptor = { event -> event is KeyPackageEvent }
        val sessionId = b1.router.startPairing()
        val kpEvent = b1.acked.filterIsInstance<KeyPackageEvent>().single()
        val firstRequestWrap = b1.attempts.last() as GiftWrapEvent
        assertEquals(
            NewDevicePairingPhase.WaitingForAnswer(sessionId, requestPendingAck = true),
            b1.router.state.value.newDevicePairing,
        )

        // tick() retries the exact same wrap id and clears requestPendingAck once acked.
        b1.publishInterceptor = null
        b1.allowAck = true
        b1.router.tick()
        val retriedRequestWrap = b1.acked.last() as GiftWrapEvent
        assertEquals(firstRequestWrap.id, retriedRequestWrap.id)
        assertEquals(
            NewDevicePairingPhase.WaitingForAnswer(sessionId, requestPendingAck = false),
            b1.router.state.value.newDevicePairing,
        )

        // Existing device answers the recovered request -> new device advances to Comparing (SAS).
        recordPublishedKeyPackage(a, kpEvent)
        assertTrue(a.router.onGiftWrap(firstRequestWrap))
        assertTrue(a.router.answerPairing(sessionId))
        val answerWrap = a.acked.last() as GiftWrapEvent
        assertTrue(b1.router.onGiftWrap(answerWrap))
        assertTrue(b1.router.state.value.newDevicePairing is NewDevicePairingPhase.Comparing)

        // Companion check: cancelling while REQUEST ACK is still pending cleans up wrap + session.
        val b2 = Device(account)
        b2.engine.ensureRestored()
        b2.publishInterceptor = { event -> event is KeyPackageEvent }
        val sCancel = b2.router.startPairing()
        assertEquals(
            NewDevicePairingPhase.WaitingForAnswer(sCancel, requestPendingAck = true),
            b2.router.state.value.newDevicePairing,
        )
        b2.publishInterceptor = null
        b2.allowAck = true
        assertTrue(b2.router.cancelNewDevicePairing())
        assertEquals(
            NewDevicePairingPhase.Ended(sCancel, DeviceLinkEndReason.CANCELLED),
            b2.router.state.value.newDevicePairing,
        )
        assertFalse(b2.router.confirmNewDevice())
    }

    @Test
    fun callerCancellationDuringRequestPublishDoesNotOrphanSession() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val requestStarted = CompletableDeferred<Unit>()
        val releaseRequestPublish = CompletableDeferred<Boolean>()
        b.publishInterceptor = { event ->
            if (event is KeyPackageEvent) {
                true
            } else {
                requestStarted.complete(Unit)
                releaseRequestPublish.await()
            }
        }

        val job = launch { b.router.startPairing() }
        requestStarted.await()
        // Simulate Back navigation cancelling the caller's coroutine while REQUEST publish is in flight.
        job.cancel()
        yield()
        releaseRequestPublish.complete(true)
        job.join()

        val waiting = b.router.state.value.newDevicePairing as? NewDevicePairingPhase.WaitingForAnswer
        assertNotNull(waiting, "Session must stay installed despite caller cancellation during REQUEST publish")
        assertFalse(waiting.requestPendingAck)

        val kpEvent = b.acked.filterIsInstance<KeyPackageEvent>().single()
        val requestWrap = b.acked.last() as GiftWrapEvent
        recordPublishedKeyPackage(a, kpEvent)
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertTrue(a.router.answerPairing(waiting.sessionId))
        val answerWrap = a.acked.last() as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(answerWrap))
        assertTrue(b.router.state.value.newDevicePairing is NewDevicePairingPhase.Comparing)
        assertTrue(b.router.cancelNewDevicePairing())
        assertEquals(
            NewDevicePairingPhase.Ended(waiting.sessionId, DeviceLinkEndReason.CANCELLED),
            b.router.state.value.newDevicePairing,
        )
    }

    @Test
    fun failedKeyPackageFetchEnqueueDoesNotLatchAndRetriesLater() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        val requestWrap = b.acked.last { it is GiftWrapEvent } as GiftWrapEvent

        // First attempt throws during KeyPackage fetch enqueue: must not insert sync rows or latch ID.
        var attempts = 0
        a.router.keyPackageFetchHookForTest = {
            attempts += 1
            error("transient enqueue failure")
        }
        assertTrue(a.router.onGiftWrap(requestWrap))
        assertEquals(1, attempts)
        assertTrue(a.db.synchronizeNostrEventRequestDao().getAll().isEmpty())

        // Clearing the hook allows tick() to retry and insert the KeyPackage fetch request.
        a.router.keyPackageFetchHookForTest = null
        a.router.tick()
        val syncRows = a.db.synchronizeNostrEventRequestDao().getAll()
        assertTrue(syncRows.isNotEmpty(), "Retry after enqueue failure must queue KeyPackage sync rows")
        assertTrue(a.router.state.value.incomingRequests.any { it.sessionId == sessionId })
    }

    @Test
    fun engineRetirementDuringKeyPackagePublishBlocksRequestSend() = runBlocking<Unit> {
        val account = KeyPair()
        val b = Device(account)
        b.engine.ensureRestored()
        val productionRouter = assertNotNull(b.engine.deviceGroupRouter)

        val kpStarted = CompletableDeferred<Unit>()
        val releaseKp = CompletableDeferred<Boolean>()
        b.publishInterceptor = { event ->
            if (event is KeyPackageEvent) {
                kpStarted.complete(Unit)
                releaseKp.await()
            } else {
                true
            }
        }

        val startJob = launch {
            assertFailsWith<IllegalStateException> {
                productionRouter.startPairing()
            }
        }
        kpStarted.await()

        // Retire engine concurrently while startPairing() is suspended in KeyPackage publish.
        val drainJob = launch { b.engine.awaitDrained() }
        while (b.engine.isActive) {
            yield()
        }
        releaseKp.complete(true)

        startJob.join()
        drainJob.join()
        assertTrue(b.attempts.none { it is GiftWrapEvent }, "Retired router must never publish a REQUEST GiftWrap")
        assertEquals(NewDevicePairingPhase.Idle, productionRouter.state.value.newDevicePairing)
    }

    @Test
    fun crossThreadRetirementAtFinalRequestAdmissionBoundaryIsLinearizable() = runBlocking<Unit> {
        // 1. cancelForWipe() wins on another dispatcher at the final REQUEST admission boundary.
        run {
            val b = Device(KeyPair())
            b.engine.ensureRestored()
            val productionRouter = assertNotNull(b.engine.deviceGroupRouter)
            val atBoundary = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            productionRouter.beforeRequestAdmissionHookForTest = {
                atBoundary.complete(Unit)
                proceed.await()
            }
            val startJob = launch(Dispatchers.Default) {
                assertFailsWith<IllegalStateException> {
                    productionRouter.startPairing()
                }
            }
            atBoundary.await()
            val retireJob = launch(Dispatchers.Default) {
                b.engine.cancelForWipe()
            }
            retireJob.join()
            proceed.complete(Unit)
            startJob.join()
            assertTrue(b.attempts.none { it is GiftWrapEvent }, "cancelForWipe at boundary must block REQUEST send")
            assertEquals(NewDevicePairingPhase.Idle, productionRouter.state.value.newDevicePairing)
        }

        // 2. awaitDrained() wins on another dispatcher at the final REQUEST admission boundary.
        run {
            val b = Device(KeyPair())
            b.engine.ensureRestored()
            val productionRouter = assertNotNull(b.engine.deviceGroupRouter)
            val atBoundary = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            productionRouter.beforeRequestAdmissionHookForTest = {
                atBoundary.complete(Unit)
                proceed.await()
            }
            val startJob = launch(Dispatchers.Default) {
                assertFailsWith<IllegalStateException> {
                    productionRouter.startPairing()
                }
            }
            atBoundary.await()
            val drainJob = launch(Dispatchers.Default) {
                b.engine.awaitDrained()
            }
            while (b.engine.isActive) {
                yield()
            }
            proceed.complete(Unit)
            startJob.join()
            drainJob.join()
            assertTrue(b.attempts.none { it is GiftWrapEvent }, "awaitDrained at boundary must block REQUEST send")
            assertEquals(NewDevicePairingPhase.Idle, productionRouter.state.value.newDevicePairing)
        }

        // 3. Admission wins before awaitDrained(): awaitDrained() waits until in-flight REQUEST publish finishes.
        run {
            val b = Device(KeyPair())
            b.engine.ensureRestored()
            val productionRouter = assertNotNull(b.engine.deviceGroupRouter)
            val requestInFlight = CompletableDeferred<Unit>()
            val releaseRequest = CompletableDeferred<Boolean>()
            b.publishInterceptor = { event ->
                if (event is GiftWrapEvent) {
                    requestInFlight.complete(Unit)
                    releaseRequest.await()
                } else {
                    true
                }
            }
            val startJob = launch(Dispatchers.Default) {
                productionRouter.startPairing()
            }
            requestInFlight.await()
            val drainJob = launch(Dispatchers.Default) {
                b.engine.awaitDrained()
            }
            while (b.engine.isActive) {
                yield()
            }
            delay(50)
            assertTrue(drainJob.isActive, "awaitDrained must wait for admitted in-flight REQUEST publication")
            releaseRequest.complete(true)
            startJob.join()
            drainJob.join()
            assertEquals(DeviceGroupReadError.ENGINE_RETIRED, productionRouter.state.value.readError)
        }
    }

    @Test
    fun kind442DeviceLinkWelcomeRejectsSpoofJoinsAndHandlesRedeliveryAcrossRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val accountSigner = NostrSignerInternal(account)
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        val linkKpEvent = b.acked.filterIsInstance<KeyPackageEvent>().last()
        val linkKpBytes = Base64.decode(linkKpEvent.content)
        val linkKeyPackage = KeyPackageUtils.decodeKeyPackage(linkKpBytes)
        val linkKpRef = linkKeyPackage.reference()
        recordPublishedKeyPackage(a, linkKpEvent)

        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        val pendingBeforeJoin = assertNotNull(b.groups.trust().pendingLink)

        // Existing device stages/applies link Add and emits a Welcome; re-seal those Welcome bytes via 3.6.0 kind-442 MarmotWelcomeSender.
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val a444Wrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val inner444 = assertNotNull(DeviceGroupDelivery.unwrapWelcome(a444Wrap, accountSigner))
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())
        val relay = NormalizedRelayUrl("wss://relay.invalid")
        val genuinePqWrap = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
            welcomeBytes = Base64.decode(inner444.welcomeBase64()),
            recipientPubKey = account.pubKey.toHexKey(),
            keyPackageEventId = linkKpEvent.id,
            relays = listOf(relay),
            nostrGroupId = groupId,
            keyPackage = linkKeyPackage,
        ).giftWrapEvent

        // Spoofed kind-442 Welcome for an unrelated room sealed to the same 0x8014 wrap key must fail closed without clearing pendingLink or consuming the KeyPackage.
        val spoofedGroup = CurrentProfileGroupFactory.createGroup(
            signer = accountSigner,
            nostrGroupId = ByteArray(32) { 0x42 },
            relays = listOf(relay.url),
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val spoofedWelcomeBytes = checkNotNull(spoofedGroup.addMember(linkKeyPackage.toTlsBytes()).welcomeBytes)
        val spoofedPqWrap = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
            welcomeBytes = spoofedWelcomeBytes,
            recipientPubKey = account.pubKey.toHexKey(),
            keyPackageEventId = linkKpEvent.id,
            relays = listOf(relay),
            nostrGroupId = "42".repeat(32),
            keyPackage = linkKeyPackage,
        ).giftWrapEvent

        assertTrue(b.router.onGiftWrap(spoofedPqWrap))
        assertEquals(pendingBeforeJoin, b.groups.trust().pendingLink)
        assertFalse(b.router.state.value.isLinked)
        assertNotNull(b.manager.keyPackageRotationManager.findBundleByRef(linkKpRef))

        // Genuine kind-442 Welcome joins cleanly and completes first commit.
        assertTrue(b.router.onGiftWrap(genuinePqWrap))
        assertTrue(b.router.state.value.isLinked)
        assertFalse(b.groups.firstCommitDue())
        assertEquals(null, b.groups.trust().pendingLink)
        assertEquals(emptyList(), b.db.chatRoomDao().getChatRoomListByUserPublicKey(b.owner))

        // Immediate redelivery returns true without disturbing state or creating ordinary rooms.
        assertTrue(b.router.onGiftWrap(genuinePqWrap))
        assertTrue(b.router.state.value.isLinked)
        assertEquals(emptyList(), b.db.chatRoomDao().getChatRoomListByUserPublicKey(b.owner))

        // Cold restart redelivery of the kind-442 Welcome stays routed as a device-group wrap and does not fail or create a room.
        val restartedB = Device(account, now = b.now, database = b.db)
        b.engine.cancelForWipe()
        restartedB.engine.ensureRestored()
        assertTrue(restartedB.router.onGiftWrap(genuinePqWrap))
        assertTrue(restartedB.router.state.value.isLinked)
        assertEquals(emptyList(), restartedB.db.chatRoomDao().getChatRoomListByUserPublicKey(restartedB.owner))
    }

    @Test
    fun kind442RetryableFailureRetainsWelcomeForTickReplayAndLeavesSyncUnprocessedOnStoreFailure() = runBlocking<Unit> {
        val account = KeyPair()
        val accountSigner = NostrSignerInternal(account)
        val owner = account.pubKey.toHexKey()
        val testNow = TimeUtils.now()
        val a = Device(account, now = testNow)
        val b = Device(account, now = testNow)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        val linkKpEvent = b.acked.filterIsInstance<KeyPackageEvent>().last()
        val linkKeyPackage = KeyPackageUtils.decodeKeyPackage(Base64.decode(linkKpEvent.content))
        recordPublishedKeyPackage(a, linkKpEvent)

        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionId))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val a444Wrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val inner444 = assertNotNull(DeviceGroupDelivery.unwrapWelcome(a444Wrap, accountSigner))
        val groupId = assertNotNull(a.groups.deviceGroupNostrId())
        val relay = NormalizedRelayUrl("wss://relay.invalid")
        val genuinePqWrap = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
            welcomeBytes = Base64.decode(inner444.welcomeBase64()),
            recipientPubKey = owner,
            keyPackageEventId = linkKpEvent.id,
            relays = listOf(relay),
            nostrGroupId = groupId,
            keyPackage = linkKeyPackage,
        ).giftWrapEvent

        // Transient ingestion failure retains the validated kind-442 wrap for automatic tick() replay.
        b.stores.beforeTrustSaveHookForTest = {
            b.stores.beforeTrustSaveHookForTest = null
            error("transient sqlite write error")
        }
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, b.router.onGiftWrapOutcome(genuinePqWrap))
        assertFalse(b.router.state.value.isLinked)
        assertNotNull(b.groups.trust().pendingLink)
        assertEquals(listOf(genuinePqWrap.id), b.stores.loadPendingInboundLinkWelcomes().map { it.eventId })

        b.router.tick()
        assertTrue(b.router.state.value.isLinked)
        assertFalse(b.groups.firstCommitDue())
        assertEquals(null, b.groups.trust().pendingLink)
        assertTrue(b.stores.loadPendingInboundLinkWelcomes().isEmpty())

        // If retaining the failed Welcome also fails, DEFER_RETRY keeps the sync request unprocessed.
        val dbC = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        var storesC: DeviceGroupStores? = null
        val cAcked = mutableListOf<Event>()
        dbC.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = Any(),
            factory = { database ->
                var isActive: () -> Boolean = { true }
                val s = DeviceGroupStores(database, owner) { isActive() }.also { storesC = it }
                MarmotEngine(
                    database = database,
                    deviceStores = s,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = accountSigner,
                            store = store,
                            messageStore = null,
                            keyPackageStore = s.keyPackageRotation,
                            publisher = MarmotPublisher { event, _ ->
                                cAcked += event
                                true
                            },
                            publishObligationStore = obligations,
                            deviceGroupConfig = s.config(listOf(relay.url)),
                        )
                    },
                ).also { created -> isActive = { created.isActive } }
            },
        )
        dbC.marmotEngine.ensureRestored()
        val routerC = assertNotNull(dbC.marmotEngine.deviceGroupRouter)
        // Pair C with A reusing A's existing group.
        val sessionIdC = routerC.startPairing()
        val linkKpEventC = cAcked.filterIsInstance<KeyPackageEvent>().last()
        val linkKeyPackageC = KeyPackageUtils.decodeKeyPackage(Base64.decode(linkKpEventC.content))
        recordPublishedKeyPackage(a, linkKpEventC)
        assertTrue(a.router.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerC.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.confirmExistingDevice(sessionIdC))
        assertTrue(routerC.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(routerC.confirmNewDevice())
        val aAcksBeforeCWelcome = a.acked.size
        assertTrue(a.router.onGiftWrap(cAcked.last { it is GiftWrapEvent } as GiftWrapEvent))
        val c444Wrap = a.acked.drop(aAcksBeforeCWelcome).last { it is GiftWrapEvent } as GiftWrapEvent
        val inner444C = assertNotNull(DeviceGroupDelivery.unwrapWelcome(c444Wrap, accountSigner))
        val pqWrapC = MarmotWelcomeSender(accountSigner).wrapWelcomeBytes(
            welcomeBytes = Base64.decode(inner444C.welcomeBase64()),
            recipientPubKey = owner,
            keyPackageEventId = linkKpEventC.id,
            relays = listOf(relay),
            nostrGroupId = groupId,
            keyPackage = linkKeyPackageC,
        ).giftWrapEvent

        val activeStoresC = assertNotNull(storesC)
        activeStoresC.beforeTrustSaveHookForTest = {
            activeStoresC.beforeTrustSaveHookForTest = null
            error("transient sqlite write error")
        }
        activeStoresC.beforeInboundWelcomeSaveHookForTest = {
            activeStoresC.beforeInboundWelcomeSaveHookForTest = null
            error("disk full retaining inbound welcome")
        }
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val syncReq = SynchronizeNostrEventRequest(
                id = "defer-retry-on-retain-failure",
                relayURL = relay.url,
                synchronizationFilters = emptyArray(),
                purpose = "test-defer-retry",
                level = 0,
            )
            dbC.synchronizeNostrEventRequestDao().insert(listOf(syncReq))
            val repo = DatabaseNostrRepository(dbC, repoScope, MutableStateFlow(null))
            val nostrEventC = NostrEvent(
                id = pqWrapC.id,
                pubKey = pqWrapC.pubKey,
                kind = pqWrapC.kind,
                tags = pqWrapC.tags,
                content = pqWrapC.content,
                sig = pqWrapC.sig,
                createdAt = Instant.fromEpochSeconds(pqWrapC.createdAt),
            )
            // Production sync moves the row to `sent` before dispatching EventMessage/EOSE.
            repo.synchronizeNostrEventRequestProcessed(syncReq)
            val sentReq = dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == syncReq.id }
            assertEquals("sent", sentReq.status)

            repo.saveNostrEvent(
                nostrEvent = nostrEventC,
                synchronizeNostrEventRequest = sentReq,
                synchronizationRelayURLs = listOf(relay.url),
                activeKeyPair = account,
            )
            // EOSE arrival marks the original sent request complete, while DEFER_RETRY durably
            // preserves a targeted pending retry request that markCompleteIfSent cannot clobber.
            repo.synchronizeNostrEventRequestCompleted(sentReq)

            val afterFailure = dbC.synchronizeNostrEventRequestDao().getAll()
            assertEquals("complete", afterFailure.single { it.id == syncReq.id }.status)
            val retryReq = afterFailure.single { it.id.startsWith("dg-retry:1:") }
            assertEquals("pending", retryReq.status)
            assertEquals(listOf(pqWrapC.id), retryReq.synchronizationFilters.flatMap { it.ids?.toList().orEmpty() })
            assertEquals(null, dbC.nostrEventDao().getNostrEventById(pqWrapC.id))
            assertTrue(activeStoresC.loadPendingInboundLinkWelcomes().isEmpty())

            // Re-syncing the queued targeted retry request joins cleanly once storage clears.
            repo.synchronizeNostrEventRequestProcessed(retryReq)
            val sentRetry = dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == retryReq.id }
            repo.saveNostrEvent(
                nostrEvent = nostrEventC,
                synchronizeNostrEventRequest = sentRetry,
                synchronizationRelayURLs = listOf(relay.url),
                activeKeyPair = account,
            )
            repo.synchronizeNostrEventRequestCompleted(sentRetry)
            assertEquals("processed", dbC.synchronizeNostrEventRequestDao().getAll().single { it.id == retryReq.id }.status)
            assertTrue(routerC.state.value.isLinked)
            assertEquals(null, dbC.nostrEventDao().getNostrEventById(pqWrapC.id))
        } finally {
            repoScope.cancelAndJoin()
        }
    }

    @Test
    fun confirmExistingDeviceWithBlankLabelUsesNeutralFallbackInsteadOfApproverLabel() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account, defaultLabel = { "Approver Desktop" })
        val b = Device(account, defaultLabel = { "Joining Desktop" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        assertTrue(a.router.confirmExistingDevice(sessionId, "   "))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))

        val roster = assertNotNull(a.groups.roster())
        val ownEntry = assertNotNull(roster.device(a.groups.trust().ownSlot))
        val siblingEntry = assertNotNull(roster.device(b.groups.trust().ownSlot))
        assertEquals("Approver Desktop", ownEntry.label)
        assertEquals("Linked device", siblingEntry.label)
    }

    @Test
    fun hiddenApplicationEventDefersWhenGroupOrRosterUnavailableInsteadOfConsuming() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account, defaultLabel = { "Approver Desktop" })
        val b = Device(account, defaultLabel = { "Joining Desktop" })
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        assertTrue(a.router.confirmExistingDevice(sessionId, "Phone"))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))

        val dgId = assertNotNull(a.groups.deviceGroupNostrId())
        val hb = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))
        val slotB = b.groups.trust().ownSlot
        val stateBefore = assertNotNull(a.stores.mls.load(dgId))

        // Simulate cold restart where trust knows dgId (isOwnDeviceGroup == true) but MLS state/roster is missing.
        a.engine.cancelForWipe()
        a.db.marmotDeviceGroupStateDao().deleteIgnoringCase(a.owner, dgId)
        val aRestarted = Device(account, database = a.db)
        aRestarted.engine.ensureRestored()
        aRestarted.groups.refresh()
        assertEquals(null, aRestarted.groups.roster())

        // Hidden application event MUST return DEFER_RETRY (not CONSUMED) and leave state/activity untouched.
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, aRestarted.router.onGroupEventOutcome(hb.signedEvent))
        assertFalse(aRestarted.manager.isTerminallyIngested(hb.signedEvent.id))
        assertEquals(null, aRestarted.groups.lastActivity(slotB))

        // Restore valid state + roster and verify redelivery consumes and records the sibling heartbeat.
        aRestarted.engine.withStateTransition {
            aRestarted.stores.mls.save(dgId, stateBefore, advanceRollbackEpoch = false)
            aRestarted.engine.groupManager.restoreAll()
            aRestarted.groups.refresh()
        }
        assertNotNull(aRestarted.groups.roster())
        assertEquals(null, aRestarted.groups.lastActivity(slotB))
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, aRestarted.router.onGroupEventOutcome(hb.signedEvent))
        assertEquals(aRestarted.now, aRestarted.groups.lastActivity(slotB))
    }

    @Test
    fun setBringHistoryRoundTripFlushesOutboxAndNoOpsCleanly() = runBlocking<Unit> {
        val account = KeyPair()
        val a1 = Device(account)
        val a2 = Device(account)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Laptop")

        val a1CommitsAfterPair = a1.acked.count { it is GroupEvent }
        val laptopSlot = a1.router.state.value.otherDevices.single().slot
        assertTrue(a1.router.state.value.otherDevices.single().bringHistory)

        // Toggling to false flushes the roster-update Commit immediately via publisher.
        assertTrue(a1.router.setBringHistory(laptopSlot, false))
        assertFalse(a1.router.state.value.otherDevices.single().bringHistory)
        val commitsAfterFalse = a1.acked.count { it is GroupEvent }
        assertEquals(a1CommitsAfterPair + 1, commitsAfterFalse)

        // Redundant toggle to false is a clean no-op with zero extra publishes.
        assertTrue(a1.router.setBringHistory(laptopSlot, false))
        assertEquals(commitsAfterFalse, a1.acked.count { it is GroupEvent })

        // Toggling back to true flushes another Commit and converges on a2.
        assertTrue(a1.router.setBringHistory(laptopSlot, true))
        assertTrue(a1.router.state.value.otherDevices.single().bringHistory)
        val commitsAfterTrue = a1.acked.count { it is GroupEvent }
        assertEquals(commitsAfterFalse + 1, commitsAfterTrue)

        a1.acked.filterIsInstance<GroupEvent>().drop(a1CommitsAfterPair).forEach { commit ->
            assertTrue(a2.router.onGroupEvent(commit))
        }
        assertTrue(assertNotNull(a2.router.state.value.thisDevice).bringHistory)
    }

    @Test
    fun chatSyncSummaryClassifiesRoomsByProfileAndAccountIsolationAndUpdatesAfterActivation() = runBlocking<Unit> {
        val account = KeyPair()
        val otherAccount = KeyPair()
        val a1 = Device(account, bindToDatabase = true)
        val a2 = Device(account, bindToDatabase = true)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()

        // Unlinked state keeps remainingExpectedChats null.
        assertTrue(a1.router.refresh())
        assertNull(a1.router.state.value.chatSyncSummary.remainingExpectedChats)

        pairDevicesOverSas(a1, a2, label = "Phone")
        val ownerHex = a1.owner
        val profileEventId = ownerHex.take(32).padEnd(64, 'a')
        a1.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = ownerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a1.db.profileDao().upsert(Profile(publicKey = ownerHex, userName = "Owner", nostrEventId = profileEventId))

        // 1. Synced 0x800d DM room
        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a1.db, carol, "Carol")
        val syncedRoomId = a1.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Synced DM",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )

        // 2. Current-profile room WITHOUT 0x800d required (simulates pre-multi-device room)
        val preSyncRoomId = "1".repeat(64)
        val preSyncCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = preSyncRoomId,
            name = "Pre-Sync Room",
            description = null,
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        )
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = preSyncRoomId,
                userPublicKey = ownerHex,
                subject = "Pre-Sync Room",
                description = null,
                mlsGroupState = preSyncCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(a1.now),
            ),
        )
        a1.db.marmotRoutingDao().upsert(MarmotRouting(preSyncCreated.routingId, preSyncRoomId))
        a1.db.participantDao().upsert(
            listOf(
                Participant(participantPublicKey = ownerHex, chatRoomId = preSyncRoomId, relayHint = null, adminAt = Instant.fromEpochSeconds(a1.now)),
                Participant(participantPublicKey = carol.pubKey.toHexKey(), chatRoomId = preSyncRoomId, relayHint = null),
            ),
        )
        assertNotNull(a1.engine.groupFor(preSyncCreated.routingId))
        val stagedInvite = a1.engine.groupManager.stageFoundingAdd(
            nostrGroupId = preSyncCreated.routingId,
            keyPackagesBytes = listOf(carolKp.tlsEncodedMarmotKeyPackage),
            requireAccountDevices = false,
        )
        a1.engine.groupManager.installState(preSyncCreated.routingId, stagedInvite.pendingState)

        // 3. Legacy Marmot room
        val legacyRoomId = "2".repeat(64)
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = legacyRoomId,
                userPublicKey = ownerHex,
                subject = "Legacy Room",
                description = null,
                mlsGroupState = "00".repeat(32),
                joinedGroupAt = Instant.fromEpochSeconds(a1.now),
            ),
        )

        // 4. Left room
        val leftRoomId = "3".repeat(64)
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = leftRoomId,
                userPublicKey = ownerHex,
                subject = "Left Room",
                description = null,
                mlsGroupState = preSyncCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(a1.now),
                leftGroupAt = Instant.fromEpochSeconds(a1.now),
            ),
        )

        // 5. Disbanded current-profile room
        val disbandedRoomId = "4".repeat(64)
        val disbandedCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = disbandedRoomId,
            name = "Disbanded Room",
            description = null,
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        )
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = disbandedRoomId,
                userPublicKey = ownerHex,
                subject = "Disbanded Room",
                description = null,
                mlsGroupState = disbandedCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(a1.now),
            ),
        )
        a1.db.marmotRoutingDao().upsert(MarmotRouting(disbandedCreated.routingId, disbandedRoomId))
        assertNotNull(a1.engine.groupFor(disbandedCreated.routingId))
        a1.manager.disbandGroup(disbandedCreated.routingId, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        assertTrue(MarmotGroupState.fromExtensions(a1.engine.groupFor(disbandedCreated.routingId)!!.view().extensions).isDisbanded)

        // 6. Non-MLS NIP-17 room
        val nip17RoomId = "5".repeat(64)
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = nip17RoomId,
                userPublicKey = ownerHex,
                subject = "NIP-17 Room",
                description = null,
                mlsGroupState = null,
            ),
        )

        // 7. Another profile's room in the same DB must NOT leak into a1's summary
        val otherOwner = otherAccount.pubKey.toHexKey()
        val otherProfileEventId = otherOwner.take(32).padEnd(64, 'e')
        a1.db.nostrEventDao().upsert(
            NostrEvent(id = otherProfileEventId, pubKey = otherOwner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a1.db.profileDao().upsert(Profile(publicKey = otherOwner, userName = "Other", nostrEventId = otherProfileEventId))
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = "6".repeat(64),
                userPublicKey = otherOwner,
                subject = "Other Profile Room",
                description = null,
                mlsGroupState = null,
            ),
        )

        assertTrue(a1.router.refresh())
        val summary = a1.router.state.value.chatSyncSummary
        assertEquals(1, summary.syncedChatCount)
        assertTrue(summary.remainingExpectedChats == null || summary.remainingExpectedChats == 0L)
        val reasonsById = summary.unsyncedChats.associate { it.chatRoomId to it.reason }
        assertEquals(
            mapOf(
                preSyncRoomId to UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED,
                legacyRoomId to UnsyncedChatReason.LEGACY_PROFILE,
                leftRoomId to UnsyncedChatReason.CLOSED_OR_LEFT,
                disbandedRoomId to UnsyncedChatReason.CLOSED_OR_LEFT,
                nip17RoomId to UnsyncedChatReason.NON_MLS_NIP17,
            ),
            reasonsById,
        )
        assertFalse(reasonsById.containsKey(syncedRoomId))
        assertFalse(reasonsById.containsKey("6".repeat(64)))
        assertFalse(reasonsById.containsKey(a1.groups.deviceGroupNostrId()))

        // Activate 0x800d on Pre-Sync Room -> confirm obligation -> summary refreshes cleanly.
        val localPreRoom = assertNotNull(a1.db.chatRoomDao().findChatRoomById(preSyncRoomId))
        assertEquals(AccountDevicesActivationResult.ACTIVATED, a1.db.marmotOutboundDao().activateAccountDevices(localPreRoom))
        a1.db.marmotPublishObligationDao().getAll().forEach { obligation ->
            val commitRow = a1.db.marmotCommitResultDao().getByObligationId(obligation.obligationId)
            if (commitRow?.chatRoomId == preSyncRoomId) {
                a1.engine.confirmPublished(obligation.obligationId, commitRow.id)
            }
        }
        assertTrue(AccountDevicesV1.isRequired(a1.engine.groupFor(preSyncCreated.routingId)!!.view().extensions))

        assertTrue(a1.router.refresh())
        val updatedSummary = a1.router.state.value.chatSyncSummary
        assertEquals(2, updatedSummary.syncedChatCount)
        assertFalse(updatedSummary.unsyncedChats.any { it.chatRoomId == preSyncRoomId })
    }

    @Test
    fun privateKeyPackageStockNeverFallsBackToPublicKeyPackages() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account, bindToDatabase = true)
        val b = Device(account, bindToDatabase = true)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        // Plant a decoy public kind:30443 KeyPackage for the same account; sibling add must never consume it.
        val decoyPublicKp = seedPeerProfileAndCurrentKeyPackage(a.db, account, "OwnAccount")

        pairDevicesOverSas(a, b, label = "Second Phone")
        val bSlot = b.groups.trust().ownSlot
        assertEquals(0, a.groups.heldFrom(bSlot, a.now))

        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a.db, carol, "Carol")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Stock Guard Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        // Public kind:30443 KP must NEVER satisfy sibling Add when heldFrom == 0.
        val adds = a.groups.addNewDeviceToChats(bSlot, a.now)
        assertTrue(adds.none { add -> add.result.event?.nostrGroupId == routingId && add.missing.isEmpty() })
        assertEquals(0, a.groups.heldFrom(bSlot, a.now))

        // B delivers private KPs over the device group to A -> heldFrom > 0 while decoy public KP stays intact.
        val handOffs = b.groups.topUpSiblings(b.now)
        assertTrue(handOffs.isNotEmpty())
        handOffs.forEach { outbound ->
            assertTrue(a.router.onGroupEvent(outbound.signedEvent))
        }
        assertTrue(a.groups.heldFrom(bSlot, a.now) > 0)
        assertNotNull(a.db.marmotKeyPackageDao().getMarmotKeyPackageById(decoyPublicKp.id))
    }

    @Test
    fun ownAccountMessageFromSiblingAttributesAsUserMessageWithZeroUnread() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account, bindToDatabase = true)
        val b = Device(account, bindToDatabase = true)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Second Phone")
        val bSlot = b.groups.trust().ownSlot

        val handOffs = b.groups.topUpSiblings(b.now)
        assertTrue(handOffs.isNotEmpty())
        handOffs.forEach { outbound ->
            assertTrue(a.router.onGroupEvent(outbound.signedEvent))
        }

        val ownerHex = a.owner
        val profileEventId = ownerHex.take(32).padEnd(64, 'f')
        a.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = ownerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a.db.profileDao().upsert(Profile(publicKey = ownerHex, userName = "Owner", nostrEventId = profileEventId))

        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a.db, carol, "Carol")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Attribution Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        val siblingAdd = assertNotNull(a.groups.addSiblingToChat(routingId, bSlot, a.now))
        siblingAdd.deviceGroupEvents.forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))

        // Device A sends an MLS chat message; device B decrypts it as own-account (isUserMessage = true, 0 unread, no notification).
        val sentBundle = a.manager.buildTextMessage(routingId, "Hello from device A")
        val publishedGroupEvent = sentBundle.outbound.signedEvent
        b.db.nostrEventDao().upsert(
            NostrEvent(
                id = publishedGroupEvent.id,
                pubKey = publishedGroupEvent.pubKey,
                kind = publishedGroupEvent.kind,
                tags = publishedGroupEvent.tags,
                content = publishedGroupEvent.content,
                sig = publishedGroupEvent.sig,
                createdAt = Instant.fromEpochSeconds(publishedGroupEvent.createdAt),
            ),
        )
        b.db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = publishedGroupEvent.id,
                userPublicKey = b.owner,
                publicKey = publishedGroupEvent.pubKey,
                chatRoomId = roomId,
                signature = publishedGroupEvent.sig,
                encryptedContent = publishedGroupEvent.content,
                expiresAt = null,
                createdAt = Instant.fromEpochSeconds(publishedGroupEvent.createdAt),
            ),
        )
        val decrypted = b.manager.processGroupEvent(publishedGroupEvent) as GroupEventResult.ApplicationMessage
        val senderId = b.engine.groupFor(routingId)?.applicationSenderIdentity(decrypted)
        val chatMessage = ChatMessage.fromGroupEventResult(
            database = b.db,
            activeKeyPair = account,
            groupEvent = publishedGroupEvent,
            groupEventResult = decrypted.copy(groupId = roomId),
            senderIdentity = senderId,
        )
        assertNotNull(chatMessage)
        assertTrue(chatMessage.isUserMessage)
        b.db.chatMessageDao().upsert(chatMessage)
        assertEquals(0, b.db.notificationDao().unreadCount(roomId))
        assertNull(NotificationClassifier.categoryOf(chatMessage))
    }

    @Test
    fun setBringHistoryFailedAckStaysQueuedAndRetriesCleanlyOnNextFlush() = runBlocking<Unit> {
        val account = KeyPair()
        val a1 = Device(account)
        val a2 = Device(account)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Laptop")

        val laptopSlot = a1.router.state.value.otherDevices.single().slot
        val attemptsBefore = a1.attempts.count { it is GroupEvent }
        val ackedBefore = a1.acked.count { it is GroupEvent }

        a1.allowAck = false
        assertFalse(a1.router.setBringHistory(laptopSlot, false))
        assertEquals(attemptsBefore + 1, a1.attempts.count { it is GroupEvent })
        assertEquals(ackedBefore, a1.acked.count { it is GroupEvent })
        assertTrue(a1.db.marmotPublishObligationDao().getAll().isNotEmpty())
        assertTrue(assertNotNull(a2.router.state.value.thisDevice).bringHistory)

        a1.allowAck = true
        a1.router.tick()
        assertEquals(ackedBefore + 1, a1.acked.count { it is GroupEvent })
        assertTrue(a1.db.marmotPublishObligationDao().getAll().isEmpty())

        val retryCommit = a1.acked.filterIsInstance<GroupEvent>().last()
        assertTrue(a2.router.onGroupEvent(retryCommit))
        assertFalse(assertNotNull(a2.router.state.value.thisDevice).bringHistory)
    }

    @Test
    fun chatSyncSummaryReportsNonzeroRemainingExpectedChatsUntilSiblingWelcome() = runBlocking<Unit> {
        val account = KeyPair()
        val a1 = Device(account, bindToDatabase = true)
        val a2 = Device(account, bindToDatabase = true)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()

        pairDevicesOverSas(a1, a2, label = "Second Phone")
        val bSlot = a2.groups.trust().ownSlot

        val handOffs = a2.groups.topUpSiblings(a2.now)
        assertTrue(handOffs.isNotEmpty())
        handOffs.forEach { outbound ->
            assertTrue(a1.router.onGroupEvent(outbound.signedEvent))
        }

        val ownerHex = a1.owner
        val profileEventId = ownerHex.take(32).padEnd(64, 'c')
        a1.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = ownerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a1.db.profileDao().upsert(Profile(publicKey = ownerHex, userName = "Owner", nostrEventId = profileEventId))

        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a1.db, carol, "Carol")
        val roomId = a1.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Expected Sync Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val routingId = a1.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        val inventory = a1.groups.chatInventory(bSlot, 1L, a1.now)
        assertTrue(inventory.isNotEmpty())
        inventory.forEach { outbound ->
            assertTrue(a2.router.onGroupEvent(outbound.signedEvent))
        }
        assertTrue(a2.router.refresh())
        assertEquals(1L, a2.router.state.value.chatSyncSummary.remainingExpectedChats)

        val siblingAdd = assertNotNull(a1.groups.addSiblingToChat(routingId, bSlot, a1.now))
        siblingAdd.deviceGroupEvents.forEach { outbound ->
            assertTrue(a2.router.onGroupEvent(outbound.signedEvent))
        }
        assertTrue(a2.router.refresh())
        assertEquals(0L, a2.router.state.value.chatSyncSummary.remainingExpectedChats)
    }

    @Test
    fun chatSyncSummaryDecodesPersistedMlsFallbackSkipsDeviceGroupWhenNullAndResolvesUntitledRooms() = runBlocking<Unit> {
        val account = KeyPair()
        val a1 = Device(account, bindToDatabase = true)
        val a2 = Device(account, bindToDatabase = true)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Phone")
        val dgId = assertNotNull(a1.groups.deviceGroupNostrId())
        val dgStateHex = assertNotNull(a1.stores.mls.load(dgId)).toHex()

        // Fresh unlinked device with the same owner pubkey: deviceGroupId is null.
        val reader = Device(account, bindToDatabase = true)
        reader.engine.ensureRestored()
        assertNull(reader.groups.deviceGroupNostrId())
        assertNull(reader.groups.trust().trustedNostrGroupId)

        val ownerHex = reader.owner
        val ownerProfileId = ownerHex.take(32).padEnd(64, 'b')
        reader.db.nostrEventDao().upsert(
            NostrEvent(id = ownerProfileId, pubKey = ownerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        reader.db.profileDao().upsert(Profile(publicKey = ownerHex, userName = "Owner", nostrEventId = ownerProfileId))

        // Build two valid current-profile MLS states without loading them into reader's groupManager.
        val a1ProfileId = a1.owner.take(32).padEnd(64, 'd')
        a1.db.nostrEventDao().upsert(
            NostrEvent(id = a1ProfileId, pubKey = a1.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a1.db.profileDao().upsert(Profile(publicKey = a1.owner, userName = "Owner", nostrEventId = a1ProfileId))
        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a1.db, carol, "Carol")
        val enabledRoomId = a1.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Persisted Synced",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val enabledStateHex = assertNotNull(a1.db.chatRoomDao().findChatRoomById(enabledRoomId)?.chatRoom?.mlsGroupState)
        assertTrue(
            AccountDevicesV1.isRequired(
                com.vitorpamplona.mls.group.MlsGroupState.decodeTls(enabledStateHex.hexToByteArray()).groupContext.extensions,
            ),
        )
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = enabledRoomId,
                userPublicKey = ownerHex,
                subject = "Persisted Synced",
                description = null,
                mlsGroupState = enabledStateHex,
                joinedGroupAt = Instant.fromEpochSeconds(reader.now),
            ),
        )

        val notEnabledRoomId = "b".repeat(64)
        val carolKp2 = seedPeerProfileAndCurrentKeyPackage(a1.db, KeyPair(), "Dave")
        val notEnabledCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = notEnabledRoomId,
            name = "Persisted Pre-Sync",
            description = null,
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        )
        a1.db.chatRoomDao().upsert(
            ChatRoom(
                id = notEnabledRoomId,
                userPublicKey = ownerHex,
                subject = "Persisted Pre-Sync",
                description = null,
                mlsGroupState = notEnabledCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(a1.now),
            ),
        )
        a1.db.marmotRoutingDao().upsert(MarmotRouting(notEnabledCreated.routingId, notEnabledRoomId))
        assertNotNull(a1.engine.groupFor(notEnabledCreated.routingId))
        val stagedNoAd = a1.engine.groupManager.stageFoundingAdd(
            nostrGroupId = notEnabledCreated.routingId,
            keyPackagesBytes = listOf(carolKp2.tlsEncodedMarmotKeyPackage),
            requireAccountDevices = false,
        )
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = notEnabledRoomId,
                userPublicKey = ownerHex,
                subject = "Persisted Pre-Sync",
                description = null,
                mlsGroupState = stagedNoAd.pendingState.encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(reader.now),
            ),
        )

        // Device-group room row must be skipped by DeviceRosterV1 even when deviceGroupId == null.
        val dgRoomId = "c".repeat(64)
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = dgRoomId,
                userPublicKey = ownerHex,
                subject = "Hidden DG",
                description = null,
                mlsGroupState = dgStateHex,
                joinedGroupAt = Instant.fromEpochSeconds(reader.now),
            ),
        )

        // Untitled NIP-17 DM with Carol profile -> resolves to "Carol"
        val untitledDmId = "d".repeat(64)
        seedPeerProfileAndCurrentKeyPackage(reader.db, carol, "Carol")
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = untitledDmId,
                userPublicKey = ownerHex,
                subject = null,
                description = null,
                mlsGroupState = null,
            ),
        )
        reader.db.participantDao().upsert(
            listOf(
                Participant(participantPublicKey = ownerHex, chatRoomId = untitledDmId, relayHint = null),
                Participant(participantPublicKey = carol.pubKey.toHexKey(), chatRoomId = untitledDmId, relayHint = null),
            ),
        )

        // Notes to self -> name "" with isNotesToSelf = true
        val notesRoomId = NotesToSelf.roomIdFor(ownerHex)
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = notesRoomId,
                userPublicKey = ownerHex,
                subject = null,
                description = null,
                mlsGroupState = null,
            ),
        )

        // Untitled room with no other participants -> fallback room.id.take(12)
        val bareRoomId = "e".repeat(64)
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = bareRoomId,
                userPublicKey = ownerHex,
                subject = null,
                description = null,
                mlsGroupState = null,
            ),
        )

        assertNull(reader.manager.groupManager.getGroup(enabledRoomId))
        assertNull(reader.manager.groupManager.getGroup(notEnabledRoomId))

        assertTrue(reader.router.refresh())
        val summary1 = reader.router.state.value.chatSyncSummary
        assertEquals(1, summary1.syncedChatCount)
        assertFalse(summary1.unsyncedChats.any { it.chatRoomId == dgRoomId })

        val byId = summary1.unsyncedChats.associateBy { it.chatRoomId }
        assertEquals(UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED, byId[notEnabledRoomId]?.reason)
        assertEquals("Carol", byId[untitledDmId]?.name)
        assertFalse(byId[untitledDmId]!!.isNotesToSelf)
        assertEquals("", byId[notesRoomId]?.name)
        assertTrue(byId[notesRoomId]!!.isNotesToSelf)
        assertEquals(bareRoomId.take(12), byId[bareRoomId]?.name)
        assertFalse(byId[bareRoomId]!!.isNotesToSelf)

        // Second refresh reuses cached persisted-state classifications cleanly (no extra decodeTls calls).
        assertEquals(3, reader.router.persistedChatSyncDecodeCountForTest)
        assertEquals(3, reader.router.chatSyncDecodedCacheSizeForTest())
        assertTrue(reader.router.refresh())
        assertEquals(summary1, reader.router.state.value.chatSyncSummary)
        assertEquals(3, reader.router.persistedChatSyncDecodeCountForTest)

        // Mutating persisted MLS state invalidates cache entry and triggers exactly one re-decode.
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = notEnabledRoomId,
                userPublicKey = ownerHex,
                subject = "Persisted Pre-Sync",
                description = null,
                mlsGroupState = enabledStateHex,
                joinedGroupAt = Instant.fromEpochSeconds(reader.now),
            ),
        )
        assertTrue(reader.router.refresh())
        assertEquals(4, reader.router.persistedChatSyncDecodeCountForTest)
        val mutatedSummary = reader.router.state.value.chatSyncSummary
        assertEquals(2, mutatedSummary.syncedChatCount)
        assertFalse(mutatedSummary.unsyncedChats.any { it.chatRoomId == notEnabledRoomId })

        // Soft-deleting the room prunes its cache entry on the next refresh.
        reader.db.chatRoomDao().upsert(
            ChatRoom(
                id = notEnabledRoomId,
                userPublicKey = ownerHex,
                subject = "Persisted Pre-Sync",
                description = null,
                mlsGroupState = enabledStateHex,
                joinedGroupAt = Instant.fromEpochSeconds(reader.now),
                deletedAt = Instant.fromEpochSeconds(reader.now),
            ),
        )
        assertTrue(reader.router.refresh())
        assertEquals(2, reader.router.chatSyncDecodedCacheSizeForTest())
        assertEquals(1, reader.router.state.value.chatSyncSummary.syncedChatCount)
    }

    @Test
    fun chatSyncSummaryDaoFailurePreservesRosterAndPreviousSummaryWhileRollbackPropagates() = runBlocking<Unit> {
        val account = KeyPair()
        val a1 = Device(account, bindToDatabase = true)
        val a2 = Device(account, bindToDatabase = true)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Phone")

        val nip17Id = "9".repeat(64)
        val a2OwnerProfileId = a2.owner.take(32).padEnd(64, '9')
        a2.db.nostrEventDao().upsert(
            NostrEvent(id = a2OwnerProfileId, pubKey = a2.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a2.db.profileDao().upsert(Profile(publicKey = a2.owner, userName = "Owner", nostrEventId = a2OwnerProfileId))
        a2.db.chatRoomDao().upsert(
            ChatRoom(
                id = nip17Id,
                userPublicKey = a2.owner,
                subject = "Kept Room",
                description = null,
                mlsGroupState = null,
            ),
        )
        assertTrue(a2.router.refresh())
        val initialSummary = a2.router.state.value.chatSyncSummary
        assertTrue(initialSummary.unsyncedChats.any { it.chatRoomId == nip17Id })
        assertNull(initialSummary.remainingExpectedChats)

        // Deliver a chat inventory so remainingExpectedChats changes to 1L during the DAO failure.
        val bSlot = a2.groups.trust().ownSlot
        val handOffs = a2.groups.topUpSiblings(a2.now)
        assertTrue(handOffs.isNotEmpty())
        handOffs.forEach { outbound -> assertTrue(a1.router.onGroupEvent(outbound.signedEvent)) }
        val ownerHex = a1.owner
        val profileEventId = ownerHex.take(32).padEnd(64, 'a')
        a1.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = ownerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        a1.db.profileDao().upsert(Profile(publicKey = ownerHex, userName = "Owner", nostrEventId = profileEventId))
        val carol = KeyPair()
        val carolKp = seedPeerProfileAndCurrentKeyPackage(a1.db, carol, "Carol")
        a1.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Inventory Room",
            creator = account,
            peerPublicKey = carol.pubKey.toHexKey(),
            peerKeyPackage = carolKp,
        )
        val inventory = a1.groups.chatInventory(bSlot, 1L, a1.now)
        assertTrue(inventory.isNotEmpty())
        inventory.forEach { outbound -> assertTrue(a2.router.onGroupEvent(outbound.signedEvent)) }

        a2.router.beforeReadChatRoomsForSummaryHookForTest = { error("corrupt room row") }
        assertTrue(a2.router.refresh())
        assertNull(a2.router.state.value.readError)
        assertNotNull(a2.router.state.value.thisDevice)
        val preserved = a2.router.state.value.chatSyncSummary
        assertEquals(initialSummary.unsyncedChats, preserved.unsyncedChats)
        assertEquals(initialSummary.syncedChatCount, preserved.syncedChatCount)
        assertEquals(1L, preserved.remainingExpectedChats)

        a2.router.beforeReadChatRoomsForSummaryHookForTest = {
            throw DatabaseStateRollbackException("rollback detected")
        }
        assertFailsWith<DatabaseStateRollbackException> {
            a2.router.refresh()
        }
    }
}
