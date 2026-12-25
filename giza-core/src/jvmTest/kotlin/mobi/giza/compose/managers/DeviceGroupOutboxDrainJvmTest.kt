package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.OutboundGroupEvent
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingest
import com.vitorpamplona.marmot.features.accountSync.AccountSyncStore
import com.vitorpamplona.marmot.features.accountSync.InMemoryAccountSyncStore
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutbox
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.DeviceHeartbeat
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupConfig
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.marmot.protocolCore.LocalOutboundGate
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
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
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupOutboxDrainJvmTest {
    private val databases = mutableListOf<GizaDatabase>()
    private val engines = mutableListOf<MarmotEngine>()

    @AfterTest
    fun closeDatabases() {
        runBlocking {
            engines.forEach { runCatching { it.awaitDrained() } }
        }
        databases.forEach { it.close() }
    }

    private suspend fun seedChatRoom(device: Device, chatGroupId: String, subject: String) {
        val profileEventId = device.owner.take(32).padEnd(64, 'a')
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = device.owner,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        device.db.profileDao().upsert(
            Profile(publicKey = device.owner, userName = "dev", nostrEventId = profileEventId),
        )
        device.db.chatRoomDao().upsert(
            ChatRoom(
                id = chatGroupId,
                subject = subject,
                description = null,
                userPublicKey = device.owner,
                mlsGroupState = null,
                createdAt = Instant.fromEpochSeconds(1_800_000_000L),
            ),
        )
        device.db.marmotRoutingDao().upsert(MarmotRouting(routingId = chatGroupId, chatRoomId = chatGroupId))
    }

    private fun openPersistentDb(dir: File): GizaDatabase {
        JvmKeyStore.unlock("test-pass".toCharArray(), dir)
        return getRoomDatabase(
            Room.databaseBuilder<GizaDatabase>(name = File(dir, "device-group-outbox.db").absolutePath),
            DatabaseSecretKeySource.PlatformKeyStore(dir.absolutePath.toPath()),
        ).also { databases += it }
    }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = 1_800_000_000L,
        database: GizaDatabase? = null,
        val configRelays: List<String> = listOf("wss://relay.invalid"),
        accountSyncStore: AccountSyncStore = InMemoryAccountSyncStore(),
    ) {
        val db = (database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())).also { databases += it }
        val owner = keys.pubKey.toHexKey()
        var allowAck = true
        var publishInterceptor: (suspend (Event) -> Boolean?)? = null
        var publishRelayInterceptor: (suspend (Event, Set<NormalizedRelayUrl>) -> Boolean?)? = null
        val acked = mutableListOf<Event>()
        val attempts = mutableListOf<Event>()
        val attemptRelays = mutableListOf<Pair<Event, Set<NormalizedRelayUrl>>>()

        lateinit var manager: MarmotManager
            private set
        lateinit var stores: DeviceGroupStores
            private set

        init {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = Any(),
                factory = { database ->
                    var isEngineActive: () -> Boolean = { true }
                    val deviceStores = DeviceGroupStores(database, owner) { isEngineActive() }.also { stores = it }
                    MarmotEngine(
                        database = database,
                        deviceStores = deviceStores,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(keys),
                                store = store,
                                messageStore = null,
                                keyPackageStore = deviceStores.keyPackageRotation,
                                publisher = MarmotPublisher { event, relays ->
                                    attempts += event
                                    attemptRelays += event to relays
                                    val decision = publishRelayInterceptor?.invoke(event, relays)
                                        ?: publishInterceptor?.invoke(event)
                                        ?: allowAck
                                    if (!decision) {
                                        false
                                    } else {
                                        acked += event
                                        true
                                    }
                                },
                                publishObligationStore = obligations,
                                scope = null,
                                deviceGroupConfig = MarmotDeviceGroupConfig(
                                    trustStore = deviceStores.trust,
                                    privateKeyPackageStore = deviceStores.privateKeyPackages,
                                    relays = configRelays,
                                    accountSyncStore = accountSyncStore,
                                    workStore = deviceStores.work,
                                    outboxStore = deviceStores.outbox,
                                ),
                            ).also { manager = it }
                        },
                    ).also { created ->
                        isEngineActive = { created.isActive }
                        engines += created
                    }
                },
            )
        }

        val engine: MarmotEngine get() = db.marmotEngine
        val router: DeviceGroupRouter get() = engine.deviceGroupRouter!!
        val groups get() = manager.deviceGroups!!
    }

    private suspend fun bootstrapDeviceGroup(device: Device): String {
        device.engine.ensureRestored()
        val peer = Device(device.keys)
        pair(device, peer)
        peer.engine.awaitDrained()
        return device.groups.deviceGroupNostrId()!!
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
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = Base64.decode(event.content),
            ),
        )
    }

    private suspend fun pair(a: Device, b: Device) {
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
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
    }

    private suspend fun sampleOutboxEvents(groupId: String, count: Int, startIndex: Int = 0): List<OutboundGroupEvent> {
        val signer = NostrSignerSync(KeyPair())
        return (startIndex until startIndex + count).map { i ->
            val ev = signer.signNormal<GroupEvent>(
                createdAt = 1_800_000_000L + i,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", groupId)),
                content = GroupEventEncryption.encrypt("filler-$i".encodeToByteArray(), ByteArray(32) { 7 }),
            )
            OutboundGroupEvent(ev, groupId, "filler-$i", epoch = 1L)
        }
    }

    @Test
    fun encryptedOutboxPersistsAcrossRestartEnforcesRetirementAndAcksOnlyRelayAcceptedIds() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-persist").toFile()
        val account = KeyPair()

        val d1 = Device(account, database = openPersistentDb(dir))
        val groupId = bootstrapDeviceGroup(d1)
        val entries = sampleOutboxEvents(groupId, count = 2)
        d1.allowAck = false
        d1.stores.outbox.save(DeviceGroupOutbox(entries))

        val rawBlob = d1.db.rawMarmotDeviceGroupBlobDao().get(d1.owner, "outbox")!!
        assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawBlob.bytes))
        val rawRelaysBlob = d1.db.rawMarmotDeviceGroupBlobDao().get(d1.owner, "outbox_relays")!!
        assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawRelaysBlob.bytes))

        d1.engine.awaitDrained()
        assertFailsWith<IllegalStateException> {
            d1.stores.outbox.save(DeviceGroupOutbox(emptyList()))
        }
        assertFailsWith<IllegalStateException> {
            d1.stores.work.save(DeviceGroupWork())
        }
        d1.db.close()

        // Cold restart while relay refuses: outbox survives intact and acknowledges nothing.
        val d2 = Device(account, database = openPersistentDb(dir))
        d2.allowAck = false
        d2.router.outboxRetryInitialDelayMs = 60_000L
        d2.engine.ensureRestored()
        assertEquals(entries.map { it.signedEvent.id }, d2.groups.peekOutbox().map { it.signedEvent.id })
        assertTrue(d2.acked.isEmpty())

        // Partial acknowledgement: only the relay-accepted event is removed.
        val firstId = entries[0].signedEvent.id
        val secondId = entries[1].signedEvent.id
        d2.publishInterceptor = { ev -> ev.id == firstId }
        d2.router.flushDeviceGroupOutbox()
        assertEquals(listOf(secondId), d2.groups.peekOutbox().map { it.signedEvent.id })
        assertEquals(listOf(firstId), d2.acked.map { it.id })

        // Tampered outbox and outbox_relays ciphertexts fail preflightRecovery closed.
        val partialAckedBlob = d2.db.rawMarmotDeviceGroupBlobDao().get(d2.owner, "outbox")!!
        val partialAckedRelays = d2.db.rawMarmotDeviceGroupBlobDao().get(d2.owner, "outbox_relays")!!
        d2.engine.awaitDrained()
        d2.db.close()
        val dTampered = openPersistentDb(dir)
        val tampered = partialAckedBlob.bytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        dTampered.rawMarmotDeviceGroupBlobDao().upsert(partialAckedBlob.copy(bytes = tampered))
        assertFailsWith<DatabaseSecretDecryptionException> {
            DeviceGroupStores(dTampered, d2.owner).preflightRecovery()
        }
        dTampered.rawMarmotDeviceGroupBlobDao().upsert(partialAckedBlob)
        val tamperedRelays = partialAckedRelays.bytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        dTampered.rawMarmotDeviceGroupBlobDao().upsert(partialAckedRelays.copy(bytes = tamperedRelays))
        assertFailsWith<DatabaseSecretDecryptionException> {
            DeviceGroupStores(dTampered, d2.owner).preflightRecovery()
        }
        dTampered.rawMarmotDeviceGroupBlobDao().upsert(partialAckedRelays)
        dTampered.close()

        // Restart and allow relay acceptance: remaining entry drains and empties outbox.
        val d3 = Device(account, database = openPersistentDb(dir))
        d3.allowAck = true
        d3.engine.ensureRestored()
        assertTrue(d3.groups.peekOutbox().isEmpty())
        assertEquals(listOf(secondId), d3.acked.map { it.id })
    }

    @Test
    fun fullOutboxDefersKeyPackageRequestInWorkStoreWithoutBurningKeyPackagesAndReconcilesAcrossRestart() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-full-kp-defer").toFile()
        val account = KeyPair()
        val a = Device(account)
        val b1 = Device(account, database = openPersistentDb(dir))
        a.engine.ensureRestored()
        b1.engine.ensureRestored()
        pair(a, b1)
        val groupId = b1.groups.deviceGroupNostrId()!!

        // Fill B's encrypted outbox to MAX_EVENTS (256) and restart with relay refusing outbox publishes.
        val filler = sampleOutboxEvents(groupId, DeviceGroupOutbox.MAX_EVENTS)
        val fillerIds = filler.mapTo(HashSet()) { it.signedEvent.id }
        b1.allowAck = false
        b1.router.outboxRetryInitialDelayMs = 60_000L
        b1.stores.outbox.save(DeviceGroupOutbox(filler))
        b1.engine.awaitDrained()
        b1.db.close()

        val b2 = Device(account, database = openPersistentDb(dir))
        b2.allowAck = false
        b2.router.outboxRetryInitialDelayMs = 60_000L
        b2.engine.ensureRestored()
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b2.groups.peekOutbox().size)
        val issuedBefore = b2.stores.privateKeyPackages.load()?.issued.orEmpty().size

        // With outbox at capacity, ingest does NOT throw and durably defers the request in DeviceGroupWorkStore
        // without issuing/burning private KeyPackages yet.
        val aSlot = a.groups.trust().ownSlot
        val req1 = a.groups.requestKeyPackages(b2.groups.trust().ownSlot, want = 2, now = b2.now + 1)
        assertTrue(b2.router.onGroupEvent(req1.signedEvent))
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b2.groups.peekOutbox().size)
        assertTrue(b2.acked.isEmpty())
        val deferredWork = assertNotNull(b2.stores.work.load())
        assertEquals(1, deferredWork.pendingKeyPackageRequests.size)
        assertEquals(aSlot, deferredWork.pendingKeyPackageRequests.single().senderSlot)
        assertEquals(issuedBefore, b2.stores.privateKeyPackages.load()?.issued.orEmpty().size)
        b2.engine.awaitDrained()
        b2.db.close()

        // Cold restart: deferred request survives, then ackOutbox drains fillers, fires onOutboxUpdated,
        // reconciles the deferred KP request, and delivers the handoff to A.
        val b3 = Device(account, database = openPersistentDb(dir))
        b3.allowAck = true
        b3.engine.ensureRestored()
        withTimeout(5_000) {
            while (b3.groups.peekOutbox().isNotEmpty()) {
                delay(20)
            }
        }
        assertTrue(b3.stores.work.load()?.pendingKeyPackageRequests.orEmpty().isEmpty())
        assertEquals(issuedBefore + 2, b3.stores.privateKeyPackages.load()?.issued.orEmpty().size)

        val handoffsToA = b3.acked.filterIsInstance<GroupEvent>().filter { ev ->
            ev.groupId() == groupId && ev.id !in fillerIds
        }
        assertTrue(handoffsToA.isNotEmpty(), "expected published KeyPackage handoff after outbox drained")
        assertTrue(handoffsToA.any { a.router.onGroupEvent(it) })
        assertTrue(a.stores.privateKeyPackages.load()?.held.orEmpty().isNotEmpty())
    }

    @Test
    fun waitingMoveOnFullOutboxCompletesAndPublishesActivationWhenOutboxDrains() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-move").toFile()
        val account = KeyPair()
        val a = Device(account)
        val b1 = Device(account, database = openPersistentDb(dir))
        val c = Device(account)
        val d = Device(account)
        a.engine.ensureRestored()
        b1.engine.ensureRestored()
        c.engine.ensureRestored()
        d.engine.ensureRestored()

        pair(a, b1)
        pair(c, d)
        val first = b1.groups.deviceGroupNostrId()!!
        val second = c.groups.deviceGroupNostrId()!!
        assertTrue(first != second)

        // Fill B's encrypted outbox to capacity and restart with relay refusing only those filler events.
        val filler = sampleOutboxEvents(first, DeviceGroupOutbox.MAX_EVENTS)
        val fillerIds = filler.mapTo(HashSet()) { it.signedEvent.id }
        b1.stores.outbox.save(DeviceGroupOutbox(filler))
        b1.db.close()

        val b = Device(account, database = openPersistentDb(dir))
        b.publishInterceptor = { ev -> ev.id !in fillerIds }
        b.engine.ensureRestored()
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b.groups.peekOutbox().size)

        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(c, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(c.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(c.router.confirmExistingDevice(sessionId))
        assertTrue(b.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(c.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = c.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(b.router.onGiftWrap(welcomeWrap))
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(c.router.onGroupEvent(firstCommit))

        // First commit applied, so the move is due, but the full outbox keeps it waiting cleanly.
        assertTrue(b.groups.isMoving())
        assertEquals(first, b.groups.deviceGroupNostrId())
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b.groups.peekOutbox().size)

        // Relays start accepting queued outbox events: tick() drains the 256 fillers, triggers
        // groups.refresh() to complete the move to `second`, and drains the new activation event.
        b.publishInterceptor = null
        b.allowAck = true
        val ackedBeforeDrain = b.acked.size
        b.router.tick()

        assertFalse(b.groups.isMoving())
        assertEquals(second, b.groups.deviceGroupNostrId())
        assertTrue(b.groups.peekOutbox().isEmpty())
        val drainedNow = b.acked.drop(ackedBeforeDrain)
        assertTrue(drainedNow.size > DeviceGroupOutbox.MAX_EVENTS, "expected fillers plus destination activation broadcast")
        assertTrue(drainedNow.filterIsInstance<GroupEvent>().any { it.groupId() == second })
    }

    @Test
    fun silentRelayFlushIsBoundedDoesNotBlockRouterMutexOrRetirementAndStopsOnFirstOk() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-silent").toFile()
        val account = KeyPair()
        val d1 = Device(account, database = openPersistentDb(dir))
        val groupId = bootstrapDeviceGroup(d1)
        val entries = sampleOutboxEvents(groupId, DeviceGroupOutbox.MAX_EVENTS)
        d1.allowAck = false
        d1.router.outboxRetryInitialDelayMs = 60_000L
        d1.stores.outbox.save(DeviceGroupOutbox(entries))
        d1.engine.awaitDrained()
        d1.db.close()

        val d = Device(account, database = openPersistentDb(dir))
        d.allowAck = false
        d.router.outboxFlushBudgetMs = 50L
        d.router.outboxRetryInitialDelayMs = 60_000L
        d.engine.ensureRestored()
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, d.groups.peekOutbox().size)
        d.attempts.clear()
        d.router.outboxFlushBudgetMs = 150L

        // Part A: Silent relay stalls must not block router mutex, must stop bounded on timeout,
        // and must cancel promptly when the engine retires.
        var publishStarted = CompletableDeferred<Unit>()
        d.publishInterceptor = {
            publishStarted.complete(Unit)
            CompletableDeferred<Boolean>().await()
        }
        val flushStart = TimeSource.Monotonic.markNow()
        val flushJob = launch(Dispatchers.Default) {
            d.router.flushDeviceGroupOutbox()
        }
        withTimeout(1_000) { publishStarted.await() }
        withTimeout(500) { assertTrue(d.router.refresh()) }
        withTimeout(2_000) { flushJob.join() }
        assertTrue(flushStart.elapsedNow().inWholeMilliseconds < 2_000L)
        assertEquals(1, d.attempts.size)

        d.router.outboxFlushBudgetMs = 60_000L
        publishStarted = CompletableDeferred()
        val flushJob2 = launch(Dispatchers.Default) {
            try {
                d.router.flushDeviceGroupOutbox()
            } catch (_: CancellationException) {
            }
        }
        withTimeout(1_000) { publishStarted.await() }
        withTimeout(1_000) { d.engine.awaitDrained() }
        withTimeout(1_000) { flushJob2.join() }

        // Part B: DeviceGroupMarmotPublisher completes immediately on the first relay OK(success=true).
        val relay1 = RelayUrlNormalizer.normalize("wss://fast-relay.invalid")
        val relay2 = RelayUrlNormalizer.normalize("wss://silent-relay.invalid")
        val sampleEvent = entries.first().signedEvent
        val transport = object : EventPublishTransport {
            override suspend fun publishEvent(
                nostrEvent: NostrEvent,
                relays: Set<RelayDTO>,
            ): Flow<NostrPublishResult> = flow {
                emit(
                    NostrPublishResult(
                        result = NostrIncomingMessage.OkMessage(
                            eventId = nostrEvent.id,
                            success = true,
                            message = "",
                        ),
                        error = null,
                        relayUrl = relay1.url,
                    ),
                )
                awaitCancellation()
            }
        }
        val publisher = DeviceGroupMarmotPublisher(transport)
        val published = withTimeout(1_000) {
            publisher.publish(sampleEvent, setOf(relay1, relay2))
        }
        assertTrue(published)
    }

    @Test
    fun failedStartupDrainRetriesAutomaticallyOnEngineScopeUntilOutboxEmpty() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-startup-retry").toFile()
        val account = KeyPair()

        val d1 = Device(account, database = openPersistentDb(dir))
        val groupId = bootstrapDeviceGroup(d1)
        val entries = sampleOutboxEvents(groupId, count = 2)
        d1.allowAck = false
        d1.router.outboxRetryInitialDelayMs = 60_000L
        d1.stores.outbox.save(DeviceGroupOutbox(entries))
        d1.engine.awaitDrained()
        d1.db.close()

        val d2 = Device(account, database = openPersistentDb(dir))
        d2.allowAck = false
        d2.router.outboxRetryInitialDelayMs = 25L
        d2.router.outboxRetryMaxDelayMs = 100L
        d2.engine.ensureRestored()
        assertEquals(entries.map { it.signedEvent.id }, d2.groups.peekOutbox().map { it.signedEvent.id })
        assertTrue(d2.acked.isEmpty())

        // Flip relay acceptance without calling tick(), inbound events, or flushDeviceGroupOutbox().
        d2.allowAck = true
        withTimeout(5_000) {
            while (d2.groups.peekOutbox().isNotEmpty()) {
                delay(20)
            }
        }
        d2.engine.awaitDrained()
        assertEquals(entries.map { it.signedEvent.id }, d2.acked.map { it.id })
    }

    @Test
    fun postLeaveChatSelfRemoveReplaysStrictlyToPersistedRoomRelaysAcrossRestart() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-room-relays").toFile()
        val account = KeyPair()
        val accountRelay = RelayUrlNormalizer.normalize("wss://account-dm.invalid")
        val roomRelay = RelayUrlNormalizer.normalize("wss://room-only.invalid")

        val d1 = Device(account, database = openPersistentDb(dir), configRelays = listOf(accountRelay.url))
        bootstrapDeviceGroup(d1)
        d1.allowAck = false
        d1.router.outboxRetryInitialDelayMs = 60_000L
        // Seed an ordinary MLS chat room with its own disjoint room relay before outbox save.
        val chatRoomId = "chat-room-leave-test"
        val createdChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatRoomId,
            name = "Leave Test",
            description = null,
            adminPublicKeys = listOf(d1.owner),
            relays = listOf(roomRelay.url),
        )
        val chatGroupId = createdChat.routingId
        d1.db.chatRoomDao().upsert(
            ChatRoom(
                id = chatRoomId,
                subject = "Leave Test",
                description = null,
                userPublicKey = d1.owner,
                mlsGroupState = createdChat.group.saveState().encodeTls().toHexKey(),
                createdAt = Instant.fromEpochSeconds(1_800_000_000L),
            ),
        )
        d1.db.marmotRoutingDao().upsert(MarmotRouting(routingId = chatGroupId, chatRoomId = chatRoomId))
        val selfRemove = sampleOutboxEvents(chatGroupId, count = 1)
        d1.stores.outbox.save(DeviceGroupOutbox(selfRemove))
        // Simulate leaveGroup erasing local MLS state after enqueueing SelfRemove.
        d1.db.chatRoomDao().upsert(
            d1.db.chatRoomDao().findChatRoomById(chatRoomId)!!.chatRoom.copy(mlsGroupState = null),
        )
        d1.engine.awaitDrained()
        d1.db.close()

        // Cold restart: persisted room relays are used strictly; account relay is never targeted.
        val d2 = Device(account, database = openPersistentDb(dir), configRelays = listOf(accountRelay.url))
        d2.allowAck = true
        d2.engine.ensureRestored()
        assertTrue(d2.groups.peekOutbox().isEmpty())
        val matchingAttempts = d2.attemptRelays.filter { it.first.id == selfRemove.single().signedEvent.id }
        assertTrue(matchingAttempts.isNotEmpty())
        assertTrue(matchingAttempts.all { it.second == setOf(roomRelay) })
        assertTrue(matchingAttempts.none { accountRelay in it.second })

        // An unknown non-device-group chat with no persisted relays must never fall back to account relays.
        val orphanChatId = "55".repeat(32)
        val orphanEntry = sampleOutboxEvents(orphanChatId, count = 1, startIndex = 10)
        d2.allowAck = false
        d2.router.outboxRetryInitialDelayMs = 60_000L
        d2.stores.outbox.save(DeviceGroupOutbox(orphanEntry))
        d2.engine.awaitDrained()
        d2.db.close()

        val d3 = Device(account, database = openPersistentDb(dir), configRelays = listOf(accountRelay.url))
        d3.allowAck = true
        d3.router.outboxRetryInitialDelayMs = 60_000L
        d3.engine.ensureRestored()
        assertEquals(listOf(orphanEntry.single().signedEvent.id), d3.groups.peekOutbox().map { it.signedEvent.id })
        assertTrue(d3.attemptRelays.none { it.first.id == orphanEntry.single().signedEvent.id })
    }

    @Test
    fun onOutboxUpdatedAutoSchedulesRetryWithoutManualFlush() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        pair(a, b)
        b.router.outboxRetryInitialDelayMs = 25L
        b.router.outboxRetryMaxDelayMs = 100L
        b.allowAck = true
        b.acked.clear()

        // Feed a KeyPackage request directly into B's upstream MarmotManager (bypassing DeviceGroupRouter),
        // exercising MarmotDeviceGroupManager.onOutboxUpdated -> scheduleOutboxRetry() without manual flush or tick().
        val req = a.groups.requestKeyPackages(b.groups.trust().ownSlot, want = 1, now = b.now + 1)
        b.manager.ingest(req.signedEvent)
        val queuedIds = b.groups.peekOutbox().map { it.signedEvent.id }
        assertTrue(queuedIds.isNotEmpty())

        withTimeout(5_000) {
            while (b.groups.peekOutbox().isNotEmpty()) {
                delay(20)
            }
        }
        assertTrue(queuedIds.all { id -> b.acked.any { it.id == id } })
    }

    @Test
    fun rejectedAndTimedOutHeadEntriesRotateBehindSiblingAndCoalescedWaitersStayBounded() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-rotate").toFile()
        val account = KeyPair()
        val d1 = Device(account, database = openPersistentDb(dir))
        val groupId = bootstrapDeviceGroup(d1)
        val entries = sampleOutboxEvents(groupId, count = 3)
        val poisonRejectId = entries[0].signedEvent.id
        val poisonTimeoutId = entries[1].signedEvent.id
        val goodId = entries[2].signedEvent.id
        d1.allowAck = false
        d1.router.outboxRetryInitialDelayMs = 60_000L
        d1.stores.outbox.save(DeviceGroupOutbox(entries))
        d1.engine.awaitDrained()
        d1.db.close()

        // Pass 1 (startup flush + 2 concurrent coalesced callers): poisonReject returns false,
        // poisonTimeout hangs until the 120ms budget expires, leaving goodId untried.
        val d = Device(account, database = openPersistentDb(dir))
        d.router.outboxRetryInitialDelayMs = 60_000L
        d.router.outboxFlushBudgetMs = 120L
        val timedOutStarted = CompletableDeferred<Unit>()
        d.publishInterceptor = { ev ->
            when (ev.id) {
                poisonRejectId -> false
                poisonTimeoutId -> {
                    timedOutStarted.complete(Unit)
                    CompletableDeferred<Boolean>().await()
                }
                else -> true
            }
        }
        val start = TimeSource.Monotonic.markNow()
        val startupJob = launch(Dispatchers.Default) { d.engine.ensureRestored() }
        withTimeout(1_000) { timedOutStarted.await() }
        val coalescedWaiters = List(2) {
            launch(Dispatchers.Default) {
                d.router.flushDeviceGroupOutbox()
            }
        }
        withTimeout(2_000) {
            startupJob.join()
            coalescedWaiters.forEach { it.join() }
        }
        assertTrue(start.elapsedNow().inWholeMilliseconds < 1_500L)
        assertEquals(3, d.groups.peekOutbox().size)
        assertTrue(d.acked.isEmpty())

        // Pass 2: both rejected and timed-out head entries are now deprioritized behind goodId,
        // so goodId is attempted first and acknowledged even while both poison entries still fail.
        d.acked.clear()
        d.router.flushDeviceGroupOutbox()
        assertEquals(listOf(goodId), d.acked.map { it.id })
        assertEquals(setOf(poisonRejectId, poisonTimeoutId), d.groups.peekOutbox().map { it.signedEvent.id }.toSet())
    }

    @Test
    fun fullOutboxDefersRewindBroadcastInWorkStoreAcrossRestartAndFlushesWhenDrained() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-outbox-rewind-defer").toFile()
        val account = KeyPair()
        val a = Device(account)
        val b1 = Device(account, database = openPersistentDb(dir))
        a.engine.ensureRestored()
        b1.engine.ensureRestored()
        pair(a, b1)
        val dgId = b1.groups.deviceGroupNostrId()!!

        // Fill B's encrypted outbox to MAX_EVENTS (256) and restart so MarmotDeviceGroupManager loads it.
        val filler = sampleOutboxEvents(dgId, DeviceGroupOutbox.MAX_EVENTS)
        val fillerIds = filler.mapTo(HashSet()) { it.signedEvent.id }
        b1.allowAck = false
        b1.router.outboxRetryInitialDelayMs = 60_000L
        b1.stores.outbox.save(DeviceGroupOutbox(filler))
        b1.engine.awaitDrained()
        b1.db.close()

        // On B2 (256 entries loaded in outbox), seed a small-state item and trigger rewind while relay refuses.
        val b2 = Device(account, database = openPersistentDb(dir))
        b2.allowAck = false
        b2.router.outboxRetryInitialDelayMs = 60_000L
        b2.engine.ensureRestored()
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b2.groups.peekOutbox().size)

        val chatGroupId = "aa".repeat(32)
        val createdChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Rewind Test",
            description = null,
            adminPublicKeys = listOf(b2.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(b2, chatGroupId, "Rewind Test")
        b2.manager.groupManager.adoptGroup(chatGroupId, createdChat.group)
        b2.groups.changeSetting(chatGroupId, "pin", "true", b2.now)
        b2.groups.onDeviceGroupRewound(dgId, b2.now + 1)

        assertTrue(assertNotNull(b2.stores.work.load()).rewindBroadcastPending)
        assertEquals(DeviceGroupOutbox.MAX_EVENTS, b2.groups.peekOutbox().size)

        // Drain on B2 once relays accept: ackOutbox -> reconcilePendingOutboxWork -> onOutboxUpdated
        // clears rewindBroadcastPending and publishes the owed small-state update.
        b2.router.outboxRetryInitialDelayMs = 25L
        b2.router.outboxRetryMaxDelayMs = 100L
        b2.allowAck = true
        b2.router.flushDeviceGroupOutbox()
        withTimeout(5_000) {
            while (b2.groups.peekOutbox().isNotEmpty() || b2.stores.work.load()?.rewindBroadcastPending == true) {
                delay(20)
            }
        }
        val rebroadcasts = b2.acked.filterIsInstance<GroupEvent>().filter { ev ->
            ev.groupId() == dgId && ev.id !in fillerIds
        }
        assertTrue(rebroadcasts.isNotEmpty(), "expected small-state rebroadcast after outbox drained")

        // Also prove rewindBroadcastPending survives cold restart while outbox remains full & relays refuse.
        b2.allowAck = false
        b2.router.outboxRetryInitialDelayMs = 60_000L
        b2.stores.outbox.save(DeviceGroupOutbox(filler))
        b2.engine.awaitDrained()
        b2.db.close()

        val sharedSyncStore = InMemoryAccountSyncStore()
        val b3 = Device(account, database = openPersistentDb(dir), accountSyncStore = sharedSyncStore)
        b3.allowAck = false
        b3.router.outboxRetryInitialDelayMs = 60_000L
        b3.engine.ensureRestored()
        assertNotNull(b3.manager.groupManager.getGroup(chatGroupId))
        b3.groups.changeSetting(chatGroupId, "pin", "true", b3.now + 2)
        b3.groups.onDeviceGroupRewound(dgId, b3.now + 3)
        assertTrue(assertNotNull(b3.stores.work.load()).rewindBroadcastPending)
        b3.engine.awaitDrained()
        b3.db.close()

        val b4 = Device(account, database = openPersistentDb(dir), accountSyncStore = sharedSyncStore)
        b4.allowAck = false
        b4.router.outboxRetryInitialDelayMs = 60_000L
        b4.engine.ensureRestored()
        assertTrue(assertNotNull(b4.stores.work.load()).rewindBroadcastPending)
        b4.router.outboxRetryInitialDelayMs = 25L
        b4.router.outboxRetryMaxDelayMs = 100L
        b4.allowAck = true
        b4.router.flushDeviceGroupOutbox()
        withTimeout(5_000) {
            while (b4.groups.peekOutbox().isNotEmpty() || b4.stores.work.load()?.rewindBroadcastPending == true) {
                delay(20)
            }
        }
        assertTrue(b4.acked.filterIsInstance<GroupEvent>().any { it.groupId() == dgId && it.id !in fillerIds })
    }

    @Test
    fun inlineRewoundConvergenceDuringOnGroupEventAndEngineSettlersTriggerRewindBroadcast() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        pair(a, b)
        val dgId = b.groups.deviceGroupNostrId()!!

        // Seed a small-state item on B so a rewound device group emits a small-state broadcast.
        val chatGroupId = "bb".repeat(32)
        val createdChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Inline Rewind Test",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(b, chatGroupId, "Inline Rewind Test")
        b.manager.groupManager.adoptGroup(chatGroupId, createdChat.group)
        b.groups.changeSetting(chatGroupId, "pin", "true", b.now)

        // Create a 2-commit branch on A and a 1-commit competing branch on B at the same epoch
        // so A wins on depth and B's branch rewinds when settled.
        val aCommit1 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-1")!!).event!!.signedEvent
        val aCommit2 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-2")!!).event!!.signedEvent
        val bCommit1 = b.groups.applyStaged(b.groups.stageRename(b.groups.trust().ownSlot, "B-lose")!!).event!!.signedEvent
        assertTrue(bCommit1.id != aCommit1.id)

        // Ingest A's fork commits into B (opens a convergence pass). Hold the background settler
        // past the 1s quiescence window, then feed an ordinary encrypted group event through
        // router.onGroupEvent so ingest settles inline!
        b.engine.convergenceSettleTickMsForTest = 2_500L
        b.acked.clear()
        assertTrue(b.router.onGroupEvent(aCommit1))
        assertTrue(b.router.onGroupEvent(aCommit2))
        delay(1_200L)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(dgId))

        // A small-state update from A triggers inline settlement in inboundProcessor.processGroupEventLocked
        // and DeviceGroupRouter.onGroupEvent detects the new rewound lastContestedResolution.
        val aChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Inline Rewind Test",
            description = null,
            adminPublicKeys = listOf(a.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(a, chatGroupId, "Inline Rewind Test")
        a.manager.groupManager.adoptGroup(chatGroupId, aChat.group)
        val triggerEvent = a.groups.changeSetting(chatGroupId, "mute", "true", a.now).single().signedEvent
        assertTrue(b.router.onGroupEvent(triggerEvent))

        withTimeout(5_000) {
            while (b.groups.peekOutbox().isNotEmpty() || b.acked.isEmpty()) {
                delay(20)
            }
        }
        assertEquals("A-2", b.groups.roster()?.device(a.groups.trust().ownSlot)?.label)
        assertTrue(b.acked.filterIsInstance<GroupEvent>().any { it.groupId() == dgId })

        // Part B: MarmotEngine.settleLater() forwards a rewound device-group resolution to onDeviceGroupRewound.
        b.engine.convergenceSettleTickMsForTest = MarmotEngine.SETTLE_TICK_MS
        val aNext1 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-3")!!).event!!.signedEvent
        val aNext2 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-4")!!).event!!.signedEvent
        val bNext1 = b.groups.applyStaged(b.groups.stageRename(b.groups.trust().ownSlot, "B-lose-2")!!).event!!.signedEvent
        assertTrue(bNext1.id != aNext1.id)

        b.acked.clear()
        b.router.outboxRetryInitialDelayMs = 25L
        b.router.outboxRetryMaxDelayMs = 100L
        assertTrue(b.router.onGroupEvent(aNext1))
        assertTrue(b.router.onGroupEvent(aNext2))
        b.engine.settleLater().join()
        withTimeout(5_000) {
            while (b.groups.peekOutbox().isNotEmpty() || b.acked.isEmpty()) {
                delay(20)
            }
        }
        assertEquals("A-4", b.groups.roster()?.device(a.groups.trust().ownSlot)?.label)
        assertTrue(b.acked.filterIsInstance<GroupEvent>().any { it.groupId() == dgId })
    }

    @Test
    fun startupConvergenceSettlementRunsUnderStateTransitionLock() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-startup-settler").toFile()
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account, database = openPersistentDb(dir))
        pair(a, b)
        val dgId = b.groups.deviceGroupNostrId()!!

        val aCommit1 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-1")!!).event!!.signedEvent
        val aCommit2 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-2")!!).event!!.signedEvent

        // Prepare B's competing branch with publish unconfirmed so a durable MarmotPublishObligation
        // remains pending in SQLite across restart, then advance B onto A's branch.
        b.allowAck = false
        b.router.outboxRetryInitialDelayMs = 60_000L
        b.groups.applyStaged(b.groups.stageRename(b.groups.trust().ownSlot, "B-lose")!!)
        assertTrue(b.db.marmotPublishObligationDao().getAll().isNotEmpty())
        b.engine.withStateTransition {
            b.manager.ingest(aCommit1)
            b.manager.ingest(aCommit2)
        }
        b.engine.settleLater().join()
        assertEquals("A-2", b.groups.roster()?.device(a.groups.trust().ownSlot)?.label)
        assertTrue(b.db.marmotPublishObligationDao().getAll().isNotEmpty())
        b.engine.awaitDrained()
        b.db.close()

        // On cold restore with relay acks restored, ensureRestored() confirms the stale obligation via
        // offerOwnCommit (reopening convergence at postRestore) and arms single-flight settleLater().
        val b2 = Device(account, database = openPersistentDb(dir))
        b2.allowAck = true
        var settlingPhase = false
        var settlerTransitionEntries = 0
        b2.engine.afterStateTransitionEntryCheckForTest = {
            if (settlingPhase) settlerTransitionEntries++
        }
        b2.engine.ensureRestored()
        assertTrue(b2.engine.inbound.openConvergencePasses().containsKey(dgId))
        assertEquals(0, settlerTransitionEntries)
        settlingPhase = true
        withTimeout(5_000) {
            while (b2.engine.inbound.openConvergencePasses().isNotEmpty()) {
                delay(25)
            }
        }
        b2.engine.awaitDrained()
        assertTrue(settlerTransitionEntries > 0)
        assertEquals("A-2", b2.groups.roster()?.device(a.groups.trust().ownSlot)?.label)
    }

    private suspend fun setupDisbandRaceRoom(
        peer: Device,
        b: Device,
        roomGroupId: String,
    ) {
        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val peerProfileEventId = peer.owner.take(32).padEnd(64, 'c')
        peer.db.nostrEventDao().upsert(
            NostrEvent(id = peerProfileEventId, pubKey = peer.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        peer.db.profileDao().upsert(
            Profile(publicKey = peer.owner, userName = "peer", nostrEventId = peerProfileEventId),
        )
        peer.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomGroupId,
                subject = "Disband Settle",
                description = null,
                userPublicKey = peer.owner,
                mlsGroupState = null,
                createdAt = Instant.fromEpochSeconds(1_800_000_000L),
            ),
        )
        peer.db.marmotRoutingDao().upsert(MarmotRouting(routingId = roomGroupId, chatRoomId = roomGroupId))
        val bProfileEventId = b.owner.take(32).padEnd(64, 'd')
        b.db.nostrEventDao().upsert(
            NostrEvent(id = bProfileEventId, pubKey = b.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        b.db.profileDao().upsert(
            Profile(publicKey = b.owner, userName = "b-dev", nostrEventId = bProfileEventId),
        )
        b.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomGroupId,
                subject = "Disband Settle",
                description = null,
                userPublicKey = b.owner,
                mlsGroupState = null,
                createdAt = Instant.fromEpochSeconds(1_800_000_000L),
            ),
        )
        b.db.marmotRoutingDao().upsert(MarmotRouting(routingId = roomGroupId, chatRoomId = roomGroupId))

        peer.manager.createCurrentProfileGroup(
            nostrGroupId = roomGroupId,
            relays = listOf(relay.url),
            profile = GroupProfileV1(name = "Disband Settle", description = ""),
        )
        val bKp = b.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, welcomes) = peer.manager.addMemberInvites(
            roomGroupId,
            listOf(MarmotManager.MemberInvite(b.owner, Base64.decode(bKp.content), bKp.id)),
            listOf(relay),
        )
        val unwrapped = assertNotNull(
            DeviceGroupDelivery.unwrapWelcomeEnvelope(welcomes.single().giftWrapEvent, b.manager.signer),
        )
        b.engine.withStateTransition {
            when (unwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> b.manager.processWelcome(unwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> b.manager.processPqWelcome(unwrapped.rumor)
            }
        }

        val peerCommit1 = peer.manager.selfUpdate(roomGroupId, listOf(relay)).signedEvent
        val peerDisband = peer.manager.disbandGroup(roomGroupId, listOf(relay)).signedEvent

        // Competing 1-commit branch on B + pending DISBANDING gate so B loses the race.
        b.manager.selfUpdate(roomGroupId, listOf(relay))
        b.engine.gate.raiseGate(roomGroupId, LocalOutboundGate.DISBANDING)
        b.engine.withStateTransition {
            b.manager.processGroupEvent(peerCommit1)
            b.manager.processGroupEvent(peerDisband)
        }
        assertEquals(LocalOutboundGate.DISBANDING, b.engine.gate.outboundGate(roomGroupId))
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(roomGroupId))
    }

    @Test
    fun settledResolutionDeduplicatesRewoundNotificationAndResolvesDisband() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        pair(a, b)
        val dgId = b.groups.deviceGroupNostrId()!!

        // Seed a small-state item so rewinding emits a rewind broadcast into the outbox.
        val chatGroupId = "bb".repeat(32)
        val createdChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Dedup Rewind Test",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(b, chatGroupId, "Dedup Rewind Test")
        b.manager.groupManager.adoptGroup(chatGroupId, createdChat.group)
        b.groups.changeSetting(chatGroupId, "pin", "true", b.now)

        val aCommit1 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-1")!!).event!!.signedEvent
        val aCommit2 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "A-2")!!).event!!.signedEvent
        val bCommit1 = b.groups.applyStaged(b.groups.stageRename(b.groups.trust().ownSlot, "B-lose")!!).event!!.signedEvent
        assertTrue(bCommit1.id != aCommit1.id)

        b.allowAck = false
        b.router.outboxRetryInitialDelayMs = 60_000L
        b.engine.withStateTransition {
            b.manager.ingest(aCommit1)
            b.manager.ingest(aCommit2)
        }
        b.engine.settleLater().join()
        val resolved = assertNotNull(b.manager.inboundProcessor.lastContestedResolution(dgId))
        assertTrue(resolved.rewound)
        val outboxIdsAfterSettle = b.groups.peekOutbox().map { it.signedEvent.id }
        assertTrue(outboxIdsAfterSettle.isNotEmpty())
        assertFalse(b.engine.handleRewoundDeviceGroupIfNew(dgId, resolved, b.now + 10))
        assertEquals(outboxIdsAfterSettle, b.groups.peekOutbox().map { it.signedEvent.id })

        // Part B: MarmotEngine.settleLater() runs resolveDisbandRequest when an ordinary room settles a winning disband branch.
        val peer = Device(KeyPair())
        peer.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "cc".repeat(32)
        setupDisbandRaceRoom(peer, b, roomGroupId)

        b.engine.settleLater().join()
        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertTrue(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
    }

    @Test
    fun inlineSettlementInProcessGroupEventResolvesDisbandWithoutArmingSettler() = runBlocking<Unit> {
        val peer = Device(KeyPair())
        val b = Device(KeyPair())
        peer.engine.ensureRestored()
        b.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "dd".repeat(32)
        b.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peer, b, roomGroupId)

        // Advance past the 1s quiescence window while the background settler is held, then deliver
        // another GroupEvent for the room via processGroupEvent so RetainedEpochAppGuard settles inline.
        delay(1_200L)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(roomGroupId))
        val extraEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        b.engine.processGroupEvent(extraEvent)

        assertTrue(b.engine.inbound.openConvergencePasses().isEmpty())
        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertTrue(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
    }

    @Test
    fun outerTransactionRollbackReconcilesInMemoryStateAndSkipsDisbandFollowThrough() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-tx-rollback").toFile()
        val peer = Device(KeyPair())
        val bKeys = KeyPair()
        val b = Device(bKeys, database = openPersistentDb(dir))
        peer.engine.ensureRestored()
        b.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "e1".repeat(32)
        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val peerProfileEventId = peer.owner.take(32).padEnd(64, 'c')
        peer.db.nostrEventDao().upsert(
            NostrEvent(id = peerProfileEventId, pubKey = peer.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        peer.db.profileDao().upsert(Profile(publicKey = peer.owner, userName = "peer", nostrEventId = peerProfileEventId))
        peer.db.chatRoomDao().upsert(
            ChatRoom(id = roomGroupId, subject = "Rollback", description = null, userPublicKey = peer.owner, mlsGroupState = null, createdAt = Instant.fromEpochSeconds(1_800_000_000L)),
        )
        peer.db.marmotRoutingDao().upsert(MarmotRouting(routingId = roomGroupId, chatRoomId = roomGroupId))
        val bProfileEventId = b.owner.take(32).padEnd(64, 'd')
        b.db.nostrEventDao().upsert(
            NostrEvent(id = bProfileEventId, pubKey = b.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        b.db.profileDao().upsert(Profile(publicKey = b.owner, userName = "b-dev", nostrEventId = bProfileEventId))
        b.db.chatRoomDao().upsert(
            ChatRoom(id = roomGroupId, subject = "Rollback", description = null, userPublicKey = b.owner, mlsGroupState = null, createdAt = Instant.fromEpochSeconds(1_800_000_000L)),
        )
        b.db.marmotRoutingDao().upsert(MarmotRouting(routingId = roomGroupId, chatRoomId = roomGroupId))

        peer.manager.createCurrentProfileGroup(roomGroupId, listOf(relay.url), GroupProfileV1("Rollback", ""))
        val bKp = b.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, welcomes) = peer.manager.addMemberInvites(
            roomGroupId,
            listOf(MarmotManager.MemberInvite(b.owner, Base64.decode(bKp.content), bKp.id)),
            listOf(relay),
        )
        val unwrapped = assertNotNull(DeviceGroupDelivery.unwrapWelcomeEnvelope(welcomes.single().giftWrapEvent, b.manager.signer))
        b.engine.withStateTransition {
            when (unwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> b.manager.processWelcome(unwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> b.manager.processPqWelcome(unwrapped.rumor)
            }
        }
        val peerCommit1 = peer.manager.selfUpdate(roomGroupId, listOf(relay)).signedEvent
        val peerDisband = peer.manager.disbandGroup(roomGroupId, listOf(relay)).signedEvent
        b.manager.selfUpdate(roomGroupId, listOf(relay))
        b.engine.convergenceSettleTickMsForTest = 60_000L
        b.engine.gate.raiseGate(roomGroupId, LocalOutboundGate.DISBANDING)
        b.engine.withStateTransition {
            b.manager.processGroupEvent(peerCommit1)
            b.manager.processGroupEvent(peerDisband)
        }
        b.attempts.clear()
        b.acked.clear()

        delay(1_200L)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(roomGroupId))
        val extraEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        val rollbackErr = assertFailsWith<IllegalStateException> {
            b.engine.withStateTransition {
                b.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        b.engine.processGroupEvent(extraEvent)
                        throw IllegalStateException("simulated-outer-tx-rollback")
                    }
                }
            }
        }
        assertEquals("simulated-outer-tx-rollback", rollbackErr.message)
        b.engine.awaitPostTxSettlementBarriersForTest()

        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertTrue(b.engine.canPrepareLocalCommit(roomGroupId))
        assertTrue(b.attempts.isEmpty())
        assertTrue(b.acked.isEmpty())
        assertFalse(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
        assertEquals(GroupLifecycleState.STABLE, b.engine.inbound.groupLifecycle(roomGroupId))
        val postRollbackEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        val postRollbackResult = b.engine.processGroupEvent(postRollbackEvent)
        assertFalse(postRollbackResult is GroupEventResult.RefusedByLifecycle)
        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertFalse(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
        b.engine.awaitDrained()
        b.db.close()

        // Verify SQLite stayed un-disbanded across cold restart after rollback.
        val b2 = Device(bKeys, database = openPersistentDb(dir))
        b2.allowAck = true
        b2.engine.ensureRestored()
        assertFalse(assertNotNull(b2.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)

        // Verify the committed outer-tx post-tx barrier path on a clean disband-race room.
        val roomGroupId2 = "e6".repeat(32)
        val peer2 = Device(KeyPair())
        peer2.engine.ensureRestored()
        peer2.allowAck = true
        b2.allowAck = true
        b2.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peer2, b2, roomGroupId2)
        delay(1_200L)
        assertTrue(b2.engine.inbound.openConvergencePasses().containsKey(roomGroupId2))
        b2.engine.withStateTransition {
            b2.db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    b2.engine.processGroupEvent(sampleOutboxEvents(roomGroupId2, count = 1).single().signedEvent)
                }
            }
        }
        b2.engine.awaitPostTxSettlementBarriersForTest()
        assertNull(b2.engine.gate.outboundGate(roomGroupId2))
        assertTrue(assertNotNull(b2.manager.groupManager.getGroup(roomGroupId2)).currentGroupState().isDisbanded)
        b2.engine.awaitDrained()
        b2.db.close()
    }

    @Test
    fun ensureRestoredResolvesPersistedDisbandingGateAfterSettledDisband() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-restore-disband").toFile()
        val peer = Device(KeyPair())
        val bKeys = KeyPair()
        val b = Device(bKeys, database = openPersistentDb(dir))
        peer.engine.ensureRestored()
        b.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "e2".repeat(32)
        setupDisbandRaceRoom(peer, b, roomGroupId)
        b.engine.settleLater().join()
        assertTrue(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
        // Simulate crash between SQLite committing the disbanded branch and clearing DISBANDING.
        b.engine.gate.raiseGate(roomGroupId, LocalOutboundGate.DISBANDING)
        assertEquals(LocalOutboundGate.DISBANDING, b.engine.gate.outboundGate(roomGroupId))
        b.engine.awaitDrained()
        b.db.close()

        val b2 = Device(bKeys, database = openPersistentDb(dir))
        b2.allowAck = true
        b2.engine.ensureRestored()
        assertNull(b2.engine.gate.outboundGate(roomGroupId))
        assertTrue(assertNotNull(b2.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
    }

    @Test
    fun engineProcessGroupEventDispatchesSettledResolutionOnPostGuardThrowAndDuplicateDelivery() = runBlocking<Unit> {
        val peer = Device(KeyPair())
        val b = Device(KeyPair())
        peer.engine.ensureRestored()
        b.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "e3".repeat(32)
        b.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peer, b, roomGroupId)
        delay(1_200L)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(roomGroupId))
        val extraEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        var threw = false
        b.engine.afterGroupEventGuardedForTest = {
            if (!threw) {
                threw = true
                throw IllegalStateException("simulated-post-guard-failure")
            }
        }
        val err = assertFailsWith<IllegalStateException> {
            b.engine.processGroupEvent(extraEvent)
        }
        assertEquals("simulated-post-guard-failure", err.message)
        assertTrue(threw)
        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertTrue(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)

        // Exact duplicate delivery succeeds idempotently with gate still clear.
        b.engine.processGroupEvent(extraEvent)
        assertNull(b.engine.gate.outboundGate(roomGroupId))
    }

    private suspend fun setupRouterRewindTrigger(
        account: KeyPair,
        chatGroupId: String,
        labelPrefix: String,
    ): Triple<Device, GroupEvent, String> {
        val a = Device(account)
        val b = Device(account)
        pair(a, b)
        val dgId = b.groups.deviceGroupNostrId()!!

        val createdChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Router Exception Test",
            description = null,
            adminPublicKeys = listOf(b.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(b, chatGroupId, "Router Exception Test")
        b.manager.groupManager.adoptGroup(chatGroupId, createdChat.group)
        b.groups.changeSetting(chatGroupId, "pin", "true", b.now)

        val aChat = MarmotGroupFactory.create(
            creator = account,
            roomId = chatGroupId,
            name = "Router Exception Test",
            description = null,
            adminPublicKeys = listOf(a.owner),
            relays = listOf("wss://relay.invalid"),
        )
        seedChatRoom(a, chatGroupId, "Router Exception Test")
        a.manager.groupManager.adoptGroup(chatGroupId, aChat.group)

        val aCommit1 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "$labelPrefix-1")!!).event!!.signedEvent
        val aCommit2 = a.groups.applyStaged(a.groups.stageRename(a.groups.trust().ownSlot, "$labelPrefix-2")!!).event!!.signedEvent
        b.groups.applyStaged(b.groups.stageRename(b.groups.trust().ownSlot, "B-lose-$labelPrefix")!!)
        b.allowAck = false
        b.router.outboxRetryInitialDelayMs = 60_000L
        b.engine.convergenceSettleTickMsForTest = 60_000L
        b.engine.withStateTransition {
            b.manager.ingest(aCommit1)
            b.manager.ingest(aCommit2)
        }
        delay(1_200L)
        val trigger = a.groups.changeSetting(chatGroupId, "mute", "true", a.now).single().signedEvent
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(dgId))
        return Triple(b, trigger, a.groups.trust().ownSlot)
    }

    @Test
    fun routerOnGroupEventDispatchesInlineResolutionOnPeekOutboxThrowAndCancellation() = runBlocking<Unit> {
        val account = KeyPair()

        // Case 1: non-cancellation throw right before peekOutbox still runs finally follow-through.
        val (b1, trigger1, aSlot1) = setupRouterRewindTrigger(account, "e4".repeat(32), "A")
        val dgId1 = b1.groups.deviceGroupNostrId()!!
        var threw1 = false
        b1.router.beforePeekOutboxInOnGroupEventHookForTest = {
            if (!threw1) {
                threw1 = true
                throw IllegalStateException("simulated-peek-outbox-failure")
            }
        }
        assertFailsWith<IllegalStateException> { b1.router.onGroupEvent(trigger1) }
        assertTrue(threw1)
        assertEquals("A-2", b1.groups.roster()?.device(aSlot1)?.label)
        assertTrue(b1.groups.peekOutbox().any { it.signedEvent.groupId() == dgId1 })

        // Case 2: CancellationException after ingest still runs NonCancellable finally follow-through.
        val (b2, trigger2, aSlot2) = setupRouterRewindTrigger(account, "e5".repeat(32), "C")
        val dgId2 = b2.groups.deviceGroupNostrId()!!
        var threw2 = false
        b2.router.beforePeekOutboxInOnGroupEventHookForTest = {
            if (!threw2) {
                threw2 = true
                throw CancellationException("simulated-cancel-after-ingest")
            }
        }
        assertFailsWith<CancellationException> { b2.router.onGroupEvent(trigger2) }
        assertTrue(threw2)
        assertEquals("C-2", b2.groups.roster()?.device(aSlot2)?.label)
        assertTrue(b2.groups.peekOutbox().any { it.signedEvent.groupId() == dgId2 })
    }

    @Test
    fun routerOnGroupEventOuterTransactionRollbackSkipsRewindAndRestoresConvergence() = runBlocking<Unit> {
        val account = KeyPair()
        val (b, trigger, _) = setupRouterRewindTrigger(account, "e7".repeat(32), "R")
        val dgId = b.groups.deviceGroupNostrId()!!
        val outboxBefore = b.groups.peekOutbox().map { it.signedEvent.id }

        val err = assertFailsWith<IllegalStateException> {
            b.engine.withStateTransition {
                b.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        b.router.onGroupEvent(trigger)
                        throw IllegalStateException("simulated-router-tx-rollback")
                    }
                }
            }
        }
        assertEquals("simulated-router-tx-rollback", err.message)
        b.engine.awaitPostTxSettlementBarriersForTest()

        assertEquals(outboxBefore, b.groups.peekOutbox().map { it.signedEvent.id })
        assertTrue(b.stores.work.load()?.rewindBroadcastPending != true)
        assertEquals(GroupLifecycleState.STABLE, b.engine.inbound.groupLifecycle(dgId))
        val postRollbackEvent = sampleOutboxEvents(dgId, count = 1).single().signedEvent
        val postRollbackOutcome = b.router.onGroupEventOutcome(postRollbackEvent)
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, postRollbackOutcome)
        assertEquals(GroupLifecycleState.STABLE, b.engine.inbound.groupLifecycle(dgId))
    }

    @Test
    fun settledResolutionFollowThroughSerializesAgainstCompetingProcessGroupEvent() = runBlocking<Unit> {
        val peer = Device(KeyPair())
        val b = Device(KeyPair())
        peer.engine.ensureRestored()
        b.engine.ensureRestored()
        peer.allowAck = true
        b.allowAck = true

        val roomGroupId = "e8".repeat(32)
        b.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peer, b, roomGroupId)
        delay(1_200L)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(roomGroupId))

        val enteredFollowThrough = CompletableDeferred<Unit>()
        val releaseFollowThrough = CompletableDeferred<Unit>()
        var latched = false
        b.engine.insideSettledResolutionFollowThroughForTest = { groupId ->
            if (!latched && groupId == roomGroupId) {
                latched = true
                enteredFollowThrough.complete(Unit)
                releaseFollowThrough.await()
            }
        }

        val extraEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        val competingEvent = sampleOutboxEvents(roomGroupId, count = 1).single().signedEvent
        val job1 = launch(Dispatchers.Default) {
            b.engine.processGroupEvent(extraEvent)
        }
        withTimeout(5_000) { enteredFollowThrough.await() }

        val job2EnteredLockAttempt = CompletableDeferred<Unit>()
        b.engine.afterStateTransitionEntryCheckForTest = {
            job2EnteredLockAttempt.complete(Unit)
        }
        val job2Completed = CompletableDeferred<Unit>()
        val job2 = launch(Dispatchers.Default) {
            b.engine.processGroupEvent(competingEvent)
            job2Completed.complete(Unit)
        }
        withTimeout(5_000) { job2EnteredLockAttempt.await() }
        delay(150L)
        assertFalse(job2Completed.isCompleted, "Competing processGroupEvent must wait for settlement follow-through")
        b.engine.afterStateTransitionEntryCheckForTest = null

        releaseFollowThrough.complete(Unit)
        withTimeout(5_000) {
            job1.join()
            job2.join()
        }
        assertTrue(job2Completed.isCompleted)
        assertNull(b.engine.gate.outboundGate(roomGroupId))
        assertTrue(assertNotNull(b.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded)
    }

    @Test
    fun ensureRestoredRetriesTransientDisbandRegenerationFailureWithoutSpinningOnWaiting() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-disband-retry").toFile()
        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val keys = KeyPair()
        val a = Device(keys, database = openPersistentDb(dir))
        a.allowAck = true
        a.engine.ensureRestored()

        val roomGroupId = "e9".repeat(32)
        seedChatRoom(a, roomGroupId, "Disband Retry")
        a.manager.createCurrentProfileGroup(roomGroupId, listOf(relay.url), GroupProfileV1("Disband Retry", ""))
        a.engine.gate.raiseGate(roomGroupId, LocalOutboundGate.DISBANDING)
        assertEquals(LocalOutboundGate.DISBANDING, a.engine.gate.outboundGate(roomGroupId))
        assertTrue(a.db.marmotPublishObligationDao().getAll().isEmpty())
        assertTrue(a.engine.inbound.openConvergencePasses().isEmpty())
        a.engine.awaitDrained()
        a.db.close()

        // Sub-case 1: throw once on attempt 1 -> ensureRestored returns cleanly and retry succeeds on attempt 2.
        val a2 = Device(keys, database = openPersistentDb(dir))
        a2.allowAck = true
        a2.engine.disbandRecoveryRetryInitialMsForTest = 50L
        var attempts = 0
        a2.engine.beforeDisbandRegenerationForTest = { gid ->
            if (gid == roomGroupId) {
                attempts += 1
                if (attempts == 1) {
                    throw IllegalStateException("simulated-transient-disband-failure")
                }
            }
        }
        a2.engine.ensureRestored()
        withTimeout(5_000) {
            while (a2.engine.gate.outboundGate(roomGroupId) != null ||
                assertNotNull(a2.manager.groupManager.getGroup(roomGroupId)).currentGroupState().isDisbanded != true
            ) {
                delay(20)
            }
        }
        assertEquals(2, attempts)
        a2.engine.awaitDrained()
        a2.db.close()

        // Sub-case 2: legitimate WAITING (pending obligation when relay refuses ACK) must NOT spin.
        val dirWait = Files.createTempDirectory("giza-dg-disband-wait").toFile()
        val roomWait = "ea".repeat(32)
        val w1 = Device(keys, database = openPersistentDb(dirWait))
        w1.allowAck = true
        w1.engine.ensureRestored()
        seedChatRoom(w1, roomWait, "Disband Wait")
        w1.manager.createCurrentProfileGroup(roomWait, listOf(relay.url), GroupProfileV1("Disband Wait", ""))
        w1.engine.gate.raiseGate(roomWait, LocalOutboundGate.DISBANDING)
        w1.engine.awaitDrained()
        w1.db.close()

        val w2 = Device(keys, database = openPersistentDb(dirWait))
        w2.allowAck = false
        w2.engine.disbandRecoveryRetryInitialMsForTest = 30L
        var waitAttempts = 0
        w2.engine.beforeDisbandRegenerationForTest = { gid ->
            if (gid == roomWait) waitAttempts += 1
        }
        w2.engine.ensureRestored()
        delay(200L)
        assertEquals(1, waitAttempts)
        assertEquals(LocalOutboundGate.DISBANDING, w2.engine.gate.outboundGate(roomWait))
        w2.engine.awaitDrained()
        w2.db.close()
    }

    @Test
    fun twoGroupRollbackPreservesUnrelatedOpenPassUntilDrainThenResetsRolledBackGroup() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-two-group-rollback").toFile()
        val peerA = Device(KeyPair())
        val peerB = Device(KeyPair())
        val b = Device(KeyPair(), database = openPersistentDb(dir))
        peerA.engine.ensureRestored()
        peerB.engine.ensureRestored()
        b.engine.ensureRestored()
        peerA.allowAck = true
        peerB.allowAck = true
        b.allowAck = true

        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val groupA = "eb".repeat(32)
        val groupB = "ec".repeat(32)
        val groupC = "ed".repeat(32)

        b.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peerA, b, groupA)

        // Ordinary room C with no open convergence pass.
        seedChatRoom(b, groupC, "Group C")
        b.manager.createCurrentProfileGroup(groupC, listOf(relay.url), GroupProfileV1("Group C", ""))

        // Room B: prepare a 2-commit winning branch on peerB vs 1-commit losing branch on b,
        // without opening B's pass yet so A becomes due strictly before B opens.
        seedChatRoom(peerB, groupB, "Group B")
        seedChatRoom(b, groupB, "Group B")
        peerB.manager.createCurrentProfileGroup(groupB, listOf(relay.url), GroupProfileV1("Group B", ""))
        val bKp = b.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, welcomes) = peerB.manager.addMemberInvites(
            groupB,
            listOf(MarmotManager.MemberInvite(b.owner, Base64.decode(bKp.content), bKp.id)),
            listOf(relay),
        )
        val unwrapped = assertNotNull(DeviceGroupDelivery.unwrapWelcomeEnvelope(welcomes.single().giftWrapEvent, b.manager.signer))
        b.engine.withStateTransition {
            when (unwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> b.manager.processWelcome(unwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> b.manager.processPqWelcome(unwrapped.rumor)
            }
        }
        val peerBCommit1 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        val peerBCommit2 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        b.manager.selfUpdate(groupB, listOf(relay))

        // Let A's pass pass its 1s quiescence window first, then open B's fresh pass.
        delay(1_200L)
        b.engine.withStateTransition {
            b.manager.processGroupEvent(peerBCommit1)
            b.manager.processGroupEvent(peerBCommit2)
        }
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupA))
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupB))
        assertFalse(b.engine.inbound.convergenceStatus(groupB).allowsOutboundWork)

        val rollbackErr = assertFailsWith<IllegalStateException> {
            b.engine.withStateTransition {
                b.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        b.engine.processGroupEvent(sampleOutboxEvents(groupA, count = 1).single().signedEvent)
                        throw IllegalStateException("simulated-group-a-tx-rollback")
                    }
                }
            }
        }
        assertEquals("simulated-group-a-tx-rollback", rollbackErr.message)
        b.engine.awaitPostTxSettlementBarriersForTest()

        // While B's pass is still open, global clear is deferred and unrelated/quarantined transitions block.
        assertTrue(b.engine.hasPendingConvergenceResetForTest())
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupB))
        assertFalse(b.engine.inbound.convergenceStatus(groupB).allowsOutboundWork)
        assertFalse(b.engine.canPrepareLocalCommit(groupA))
        assertFalse(b.engine.canPrepareLocalCommit(groupB))
        assertFailsWith<MarmotConvergencePendingException> {
            b.engine.processGroupEvent(sampleOutboxEvents(groupA, count = 1).single().signedEvent)
        }
        assertFailsWith<MarmotConvergencePendingException> {
            b.engine.processGroupEvent(sampleOutboxEvents(groupC, count = 1).single().signedEvent)
        }
        assertEquals(LocalOutboundGate.DISBANDING, b.engine.gate.outboundGate(groupA))
        assertFalse(assertNotNull(b.manager.groupManager.getGroup(groupA)).currentGroupState().isDisbanded)

        // Delivering an event to B while its pass is open (not yet due) proceeds without blocking and keeps B open.
        val bMidPassResult = b.engine.processGroupEvent(sampleOutboxEvents(groupB, count = 1).single().signedEvent)
        assertFalse(bMidPassResult is GroupEventResult.RefusedByLifecycle)
        assertTrue(b.engine.hasPendingConvergenceResetForTest())
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupB))

        // After B's quiescence window expires, settling B drains the unrelated pass and flushes the deferred reset.
        delay(1_200L)
        b.engine.processGroupEvent(sampleOutboxEvents(groupB, count = 1).single().signedEvent)

        assertFalse(b.engine.hasPendingConvergenceResetForTest())
        assertTrue(b.engine.inbound.openConvergencePasses().isEmpty())
        assertEquals(
            assertNotNull(peerB.manager.groupManager.getGroup(groupB)).epoch,
            assertNotNull(b.manager.groupManager.getGroup(groupB)).epoch,
        )
        assertEquals(GroupLifecycleState.STABLE, b.engine.inbound.groupLifecycle(groupB))
        assertEquals(GroupLifecycleState.STABLE, b.engine.inbound.groupLifecycle(groupA))
        assertFalse(assertNotNull(b.manager.groupManager.getGroup(groupA)).currentGroupState().isDisbanded)
        assertNull(b.engine.gate.outboundGate(groupA))
        assertTrue(b.engine.canPrepareLocalCommit(groupA))
        assertFalse(
            b.engine.processGroupEvent(sampleOutboxEvents(groupA, count = 1).single().signedEvent) is
                GroupEventResult.RefusedByLifecycle,
        )
        assertFalse(
            b.engine.processGroupEvent(sampleOutboxEvents(groupC, count = 1).single().signedEvent) is
                GroupEventResult.RefusedByLifecycle,
        )

        b.engine.awaitDrained()
        b.db.close()
        peerA.engine.awaitDrained()
        peerB.engine.awaitDrained()
    }

    @Test
    fun deferredConvergenceResetFlushRetriesAdminDisbandOnTransientFailure() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-dg-deferred-disband-retry").toFile()
        val peerA = Device(KeyPair())
        val peerB = Device(KeyPair())
        val b = Device(KeyPair(), database = openPersistentDb(dir))
        peerA.engine.ensureRestored()
        peerB.engine.ensureRestored()
        b.engine.ensureRestored()
        peerA.allowAck = true
        peerB.allowAck = true
        b.allowAck = true

        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val groupA = "ee".repeat(32)
        val groupB = "ef".repeat(32)
        b.engine.convergenceSettleTickMsForTest = 3_500L
        b.engine.disbandRecoveryRetryInitialMsForTest = 50L

        // Room A: b is sole admin and holds a pending DISBANDING gate plus an open convergence pass.
        seedChatRoom(b, groupA, "Admin Disband Retry")
        b.manager.createCurrentProfileGroup(groupA, listOf(relay.url), GroupProfileV1("Admin Disband Retry", ""))
        val peerAKp = peerA.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, aWelcomes) = b.manager.addMemberInvites(
            groupA,
            listOf(MarmotManager.MemberInvite(peerA.owner, Base64.decode(peerAKp.content), peerAKp.id)),
            listOf(relay),
        )
        val aUnwrapped = assertNotNull(
            DeviceGroupDelivery.unwrapWelcomeEnvelope(aWelcomes.single().giftWrapEvent, peerA.manager.signer),
        )
        peerA.engine.withStateTransition {
            when (aUnwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> peerA.manager.processWelcome(aUnwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> peerA.manager.processPqWelcome(aUnwrapped.rumor)
            }
        }
        // b makes 2 commits (wins race, remains admin) vs peerA makes 1 commit (opens pass on b).
        val aLosing = peerA.manager.selfUpdate(groupA, listOf(relay)).signedEvent
        b.manager.selfUpdate(groupA, listOf(relay))
        b.manager.selfUpdate(groupA, listOf(relay))
        b.engine.withStateTransition { b.manager.processGroupEvent(aLosing) }
        b.engine.gate.raiseGate(groupA, LocalOutboundGate.DISBANDING)
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupA))

        // Room B: unrelated 2-vs-1 branch opened AFTER groupA's quiescence window expires.
        seedChatRoom(peerB, groupB, "Group B")
        seedChatRoom(b, groupB, "Group B")
        peerB.manager.createCurrentProfileGroup(groupB, listOf(relay.url), GroupProfileV1("Group B", ""))
        val bKp = b.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, welcomes) = peerB.manager.addMemberInvites(
            groupB,
            listOf(MarmotManager.MemberInvite(b.owner, Base64.decode(bKp.content), bKp.id)),
            listOf(relay),
        )
        val unwrapped = assertNotNull(
            DeviceGroupDelivery.unwrapWelcomeEnvelope(welcomes.single().giftWrapEvent, b.manager.signer),
        )
        b.engine.withStateTransition {
            when (unwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> b.manager.processWelcome(unwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> b.manager.processPqWelcome(unwrapped.rumor)
            }
        }
        val peerBCommit1 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        val peerBCommit2 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        b.manager.selfUpdate(groupB, listOf(relay))

        delay(1_200L)
        b.engine.withStateTransition {
            b.manager.processGroupEvent(peerBCommit1)
            b.manager.processGroupEvent(peerBCommit2)
        }
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupA))
        assertTrue(b.engine.inbound.openConvergencePasses().containsKey(groupB))

        // Roll back an outer tx that settles groupA -> groupA stays queued in pendingConvergenceResetGroups.
        assertFailsWith<IllegalStateException> {
            b.engine.withStateTransition {
                b.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        b.engine.processGroupEvent(sampleOutboxEvents(groupA, count = 1).single().signedEvent)
                        throw IllegalStateException("simulated-admin-disband-rollback")
                    }
                }
            }
        }
        b.engine.awaitPostTxSettlementBarriersForTest()
        assertTrue(b.engine.hasPendingConvergenceResetForTest())
        assertEquals(LocalOutboundGate.DISBANDING, b.engine.gate.outboundGate(groupA))

        var attempts = 0
        b.engine.beforeDisbandRegenerationForTest = { gid ->
            if (gid == groupA) {
                attempts += 1
                if (attempts == 1) {
                    throw IllegalStateException("simulated-transient-disband-failure-after-flush")
                }
            }
        }

        // Settling groupB flushes the deferred reset, triggers recoverPendingDisbandRequestsLocked(),
        // hits the transient failure on attempt 1, and arms scheduleDisbandRecoveryRetry() -> attempt 2 disbands.
        delay(1_200L)
        b.engine.convergenceSettleTickMsForTest = 100L
        b.engine.processGroupEvent(sampleOutboxEvents(groupB, count = 1).single().signedEvent)
        assertFalse(b.engine.hasPendingConvergenceResetForTest())

        withTimeout(5_000) {
            while (b.engine.gate.outboundGate(groupA) != null ||
                assertNotNull(b.manager.groupManager.getGroup(groupA)).currentGroupState().isDisbanded != true
            ) {
                delay(20)
            }
        }
        assertEquals(2, attempts)

        b.engine.awaitDrained()
        b.db.close()
        peerA.engine.awaitDrained()
        peerB.engine.awaitDrained()
    }

    @Test
    fun pendingAppEventDrainDefersWhileConvergenceResetPendingThenDispatchesAfterFlush() = runBlocking<Unit> {
        val account = KeyPair()
        val devA = Device(account)
        val devB = Device(account)
        pair(devA, devB)
        val dgId = assertNotNull(devB.groups.deviceGroupNostrId())
        val devASlot = assertNotNull(devA.groups.trust().ownSlot)

        val relay = RelayUrlNormalizer.normalize("wss://relay.invalid")
        val peerA = Device(KeyPair())
        val peerB = Device(KeyPair())
        peerA.engine.ensureRestored()
        peerB.engine.ensureRestored()
        peerA.allowAck = true
        peerB.allowAck = true
        devB.allowAck = true

        val groupA = "f1".repeat(32)
        val groupB = "f2".repeat(32)
        devB.engine.convergenceSettleTickMsForTest = 60_000L
        setupDisbandRaceRoom(peerA, devB, groupA)

        seedChatRoom(peerB, groupB, "Group B")
        seedChatRoom(devB, groupB, "Group B")
        peerB.manager.createCurrentProfileGroup(groupB, listOf(relay.url), GroupProfileV1("Group B", ""))
        val bKp = devB.manager.generateKeyPackageEvent(listOf(relay), currentProfile = true)
        val (_, welcomes) = peerB.manager.addMemberInvites(
            groupB,
            listOf(MarmotManager.MemberInvite(devB.owner, Base64.decode(bKp.content), bKp.id)),
            listOf(relay),
        )
        val unwrapped = assertNotNull(
            DeviceGroupDelivery.unwrapWelcomeEnvelope(welcomes.single().giftWrapEvent, devB.manager.signer),
        )
        devB.engine.withStateTransition {
            when (unwrapped) {
                is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> devB.manager.processWelcome(unwrapped.welcome)
                is DeviceGroupDelivery.UnwrappedWelcome.Pq -> devB.manager.processPqWelcome(unwrapped.rumor)
            }
        }
        val peerBCommit1 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        val peerBCommit2 = peerB.manager.selfUpdate(groupB, listOf(relay)).signedEvent
        devB.manager.selfUpdate(groupB, listOf(relay))

        delay(1_200L)
        devB.engine.withStateTransition {
            devB.manager.processGroupEvent(peerBCommit1)
            devB.manager.processGroupEvent(peerBCommit2)
        }
        assertFailsWith<IllegalStateException> {
            devB.engine.withStateTransition {
                devB.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        devB.engine.processGroupEvent(sampleOutboxEvents(groupA, count = 1).single().signedEvent)
                        throw IllegalStateException("simulated-app-event-gate-rollback")
                    }
                }
            }
        }
        devB.engine.awaitPostTxSettlementBarriersForTest()
        assertTrue(devB.engine.hasPendingConvergenceResetForTest())

        val dgEpoch = assertNotNull(devB.engine.groupManager.getGroup(dgId)).epoch
        val innerJson = Event(
            id = "55".repeat(32),
            pubKey = devA.owner,
            createdAt = devB.now,
            kind = DeviceHeartbeat.KIND,
            tags = emptyArray(),
            content = DeviceHeartbeat.CONTENT,
            sig = "00".repeat(64),
        ).toJson()
        val pendingEntry = PendingDeviceGroupAppEvent(
            key = "$dgId:${"55".repeat(32)}",
            groupId = dgId,
            senderSlot = devASlot,
            innerEventJson = innerJson,
            senderLeafIndex = 0,
            epoch = dgEpoch,
            createdAt = devB.now,
        )
        devB.stores.savePendingAppEvent(pendingEntry)

        var dispatchedCount = 0
        devB.router.beforeAppEventDispatchForTest = {
            dispatchedCount += 1
        }

        // While deferred convergence reset is pending, flushPendingAppEvents must NOT invoke groups.onAppEvent
        // and must retain the durable continuation.
        devB.router.flushPendingAppEvents()
        assertEquals(0, dispatchedCount)
        assertEquals(1, devB.stores.loadPendingAppEvents().size)

        // Drain groupB to flush the deferred reset, then flushPendingAppEvents dispatches and drops the entry.
        delay(1_200L)
        devB.engine.processGroupEvent(sampleOutboxEvents(groupB, count = 1).single().signedEvent)
        assertFalse(devB.engine.hasPendingConvergenceResetForTest())

        devB.router.flushPendingAppEvents()
        assertEquals(1, dispatchedCount)
        assertTrue(devB.stores.loadPendingAppEvents().isEmpty())

        devB.engine.awaitDrained()
        devA.engine.awaitDrained()
        peerA.engine.awaitDrained()
        peerB.engine.awaitDrained()
    }
}
