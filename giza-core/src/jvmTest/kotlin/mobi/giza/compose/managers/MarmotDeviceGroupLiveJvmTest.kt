package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.accessories.publishAndCollectResults
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.keyStoreEncryption
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.bunker.GroupBunkerWebsocketBuilder
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath
import org.junit.Assume.assumeTrue

class MarmotDeviceGroupLiveJvmTest {
    private val devices = mutableListOf<LiveDevice>()

    @AfterTest
    fun cleanup() = runBlocking {
        devices.forEach { it.close() }
    }

    private data class Publication(
        val event: Event,
        val relays: Set<NormalizedRelayUrl>,
    ) {
        val json: String = event.toJson()
    }

    private inner class ClientTransport(
        private val client: NostrClient,
    ) : EventPublishTransport {
        override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> = flow {
            val targets = relays.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it.url) }.toSet()
            val event = nostrEvent.toEvent()
            val results = client.publishAndCollectResults(event, targets, timeoutInSeconds = 10)
            results.forEach { (relay, result) ->
                emit(
                    NostrPublishResult(
                        result = NostrIncomingMessage.OkMessage(event.id, result.accepted, result.message),
                        relayUrl = relay.url,
                    ),
                )
            }
        }
    }

    private inner class LiveDevice(
        val keys: KeyPair,
        private val directory: File,
        private val relayUrl: String,
    ) {
        val owner = keys.pubKey.toHexKey()
        val publications = Collections.synchronizedList(mutableListOf<Publication>())

        @Volatile
        var dropOk = false

        @Volatile
        var blockGiftWrapNetwork = false

        private lateinit var scope: CoroutineScope
        private lateinit var incoming: Channel<Event>
        private lateinit var eose: Channel<String>
        private var worker: Job? = null
        private var groupSubscription: String? = null
        private var subscribedGroups = emptySet<HexKey>()
        private var subscriptionSequence = 0

        lateinit var db: GizaDatabase
            private set
        lateinit var client: NostrClient
            private set
        lateinit var engine: MarmotEngine
            private set
        lateinit var manager: MarmotManager
            private set
        lateinit var router: DeviceGroupRouter
            private set
        private lateinit var repository: DatabaseNostrRepository

        val groups get() = manager.deviceGroups!!

        init {
            directory.mkdirs()
            open()
        }

        private fun open() {
            val sharedStore = File(directory.parentFile, "keystore.properties")
            if (sharedStore.isFile) sharedStore.copyTo(File(directory, "keystore.properties"), overwrite = true)
            db = getRoomDatabase(
                Room.databaseBuilder<GizaDatabase>(name = File(directory, "aux.db").absolutePath),
                DatabaseSecretKeySource.PlatformKeyStore(directory.absolutePath.toPath()),
            )
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            incoming = Channel(Channel.UNLIMITED)
            eose = Channel(Channel.UNLIMITED)
            groupSubscription = null
            subscribedGroups = emptySet()
            client = NostrClient(GroupBunkerWebsocketBuilder(scope, allowInsecureRelaysForTest = true), scope)
            val realPublisher = DeviceGroupMarmotPublisher(ClientTransport(client))
            val publisher = MarmotPublisher { event, relays ->
                if (blockGiftWrapNetwork && event.kind == GiftWrapEvent.KIND) {
                    publications += Publication(event, relays)
                    return@MarmotPublisher false
                }
                val accepted = realPublisher.publish(event, relays)
                publications += Publication(event, relays)
                if (dropOk) false else accepted
            }
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = keys,
                factory = { database ->
                    var isEngineActive: () -> Boolean = { true }
                    val stores = DeviceGroupStores(database, owner) { isEngineActive() }
                    val engineScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                    MarmotEngine(
                        database = database,
                        scope = engineScope,
                        deviceStores = stores,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(keys),
                                store = store,
                                messageStore = null,
                                keyPackageStore = stores.keyPackageRotation,
                                publisher = publisher,
                                publishObligationStore = obligations,
                                scope = null,
                                deviceGroupConfig = stores.config(listOf(relayUrl)),
                            ).also { manager = it }
                        },
                    ).also { created -> isEngineActive = { created.isActive } }
                },
            )
            engine = db.marmotEngine
            router = engine.deviceGroupRouter!!
            repository = DatabaseNostrRepository(db, scope, MutableStateFlow(null))
        }

        suspend fun start() {
            client.connect()
            engine.ensureRestored()
            subscribeFixed()
            refreshGroupSubscription()
            resume()
            if (subscribedGroups.isNotEmpty()) awaitGroupSubscription()
        }

        private suspend fun awaitGroupSubscription() = withTimeout(10.seconds) {
            val wanted = groupSubscription
            while (true) {
                if (eose.receive() == wanted) return@withTimeout
            }
        }

        private suspend fun subscribeFixed() {
            val listener = object : SubscriptionListener {
                override suspend fun onEvent(event: Event, isLive: Boolean, relay: NormalizedRelayUrl, forFilters: List<Filter>?) {
                    incoming.trySend(event)
                }
            }
            client.subscribe("wraps", mapOf(relay() to listOf(manager.subscriptionManager.giftWrapFilter())), listener)
            client.subscribe(
                "packages",
                mapOf(relay() to listOf(Filter(kinds = listOf(KeyPackageEvent.KIND), authors = listOf(owner)))),
                listener,
            )
        }

        private suspend fun refreshGroupSubscription() {
            val active = manager.subscriptionManager.activeGroupIds()
            if (active == subscribedGroups && groupSubscription != null) return
            subscribedGroups = active
            groupSubscription?.let { client.unsubscribe(it) }
            val id = "groups-${subscriptionSequence++}"
            groupSubscription = id
            val listener = object : SubscriptionListener {
                override suspend fun onEvent(event: Event, isLive: Boolean, relay: NormalizedRelayUrl, forFilters: List<Filter>?) {
                    incoming.trySend(event)
                }

                override fun onEose(relay: NormalizedRelayUrl, forFilters: List<Filter>?) {
                    eose.trySend(id)
                }
            }
            client.subscribe(id, mapOf(relay() to manager.subscriptionManager.activeGroupFilters()), listener)
        }

        private fun relay(): NormalizedRelayUrl = checkNotNull(RelayUrlNormalizer.normalizeOrNull(relayUrl))

        suspend fun resume() {
            if (worker?.isActive == true) return
            worker = scope.launch {
                for (event in incoming) {
                    repository.saveNostrEvent(
                        nostrEvent = event.toWire(),
                        relayURL = relayUrl,
                        synchronizationRelayURLs = listOf(relayUrl),
                        level = 0,
                        activeKeyPair = keys,
                    )
                    if (event.kind == GiftWrapEvent.KIND || event.kind == GroupEvent.KIND) refreshGroupSubscription()
                }
            }
        }

        suspend fun pause() {
            worker?.cancelAndJoin()
            worker = null
        }

        suspend fun restart() {
            close()
            open()
            start()
        }

        suspend fun close() {
            if (!::db.isInitialized) return
            worker?.cancelAndJoin()
            worker = null
            client.close()
            engine.cancelForWipe()
            scope.cancelAndJoin()
            db.close()
        }
    }

    private fun Event.toWire() = NostrEvent(
        id = id,
        pubKey = pubKey,
        kind = kind,
        tags = tags,
        content = content,
        sig = sig,
        createdAt = Instant.fromEpochSeconds(createdAt),
    )

    private suspend fun <T> eventually(block: suspend () -> T?): T = withTimeout(20.seconds) {
        while (true) {
            block()?.let { return@withTimeout it }
            delay(50)
        }
        error("unreachable")
    }

    private suspend fun assertHiddenSideEffectsAbsent(device: LiveDevice, groupId: HexKey) {
        assertTrue(device.db.chatRoomDao().getChatRoomListByUserPublicKey(device.owner).isEmpty())
        assertNull(device.db.marmotRoutingDao().findByRoutingId(groupId))
        assertTrue(device.db.chatMessageDao().getChatMessagesByChatRoomId(groupId).isEmpty())
        assertTrue(device.db.deliveryReceiptDao().getAsks(groupId).isEmpty())
        assertTrue(device.db.deliveryReceiptDao().getUnsent(device.owner).isEmpty())
        assertTrue(device.db.marmotInnerEventDao().getByKinds(listOf(DeliveryReceipt.KIND)).isEmpty())
        assertEquals(0, device.db.notificationDao().unreadCount(groupId))
        device.publications.filter { it.event.kind == GiftWrapEvent.KIND || it.event.kind == GroupEvent.KIND }.forEach {
            assertNull(device.db.nostrEventDao().getNostrEventById(it.event.id), "hidden event entered generic storage: ${it.event.kind}")
        }
    }

    @Test
    fun twoProfilesLinkRestartAndRecoverAnUnconfirmedCommitOverLocalWok() = runBlocking {
        val binary = System.getenv("GIZA_E2E_WOK_BIN")
        assumeTrue("local wok binary is not configured", binary != null && File(binary).canExecute())
        val directory = Files.createTempDirectory("giza-device-live").toFile()
        JvmKeyStore.unlock("giza-device-live".toCharArray(), directory)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        DisposableWokRelay().use { relay ->
            try {
                relay.start()
                val account = KeyPair()
                val a = LiveDevice(account, directory.resolve("a"), relay.url).also { devices += it }
                val b = LiveDevice(account, directory.resolve("b"), relay.url).also { devices += it }
                try {
                    a.start()
                    b.start()
                    assertSame(a.manager.groupManager, a.engine.groupManager)
                    assertSame(b.manager.groupManager, b.engine.groupManager)

                    val session = b.router.startPairing()
                    eventually { if (a.router.answerPairing(session)) Unit else null }
                    eventually {
                        runCatching { a.router.confirmExistingDevice(session) }.getOrNull()?.let { if (it) Unit else null }
                    }
                    // Drop Welcome delivery over the network until A cold-restarts, proving durable retry
                    a.blockGiftWrapNetwork = true
                    eventually { if (b.router.confirmNewDevice()) Unit else null }
                    val groupId = eventually { a.groups.deviceGroupNostrId() }
                    val storesA = checkNotNull(a.engine.deviceStores)
                    val persistedWelcome = eventually { storesA.loadPendingLinkWelcomes().singleOrNull() }
                    eventually { a.publications.lastOrNull { it.event.id == persistedWelcome.eventId } }
                    a.pause()
                    assertNull(b.groups.deviceGroupNostrId())

                    a.blockGiftWrapNetwork = false
                    a.restart()
                    assertTrue(checkNotNull(a.engine.deviceStores).loadPendingLinkWelcomes().isEmpty())
                    assertTrue(a.publications.count { it.event.id == persistedWelcome.eventId } >= 2)
                    val retriedWelcome = a.publications.last { it.event.id == persistedWelcome.eventId }
                    assertEquals(persistedWelcome.eventJson, retriedWelcome.json)

                    eventually {
                        val made = a.groups.trust().approvals.singleOrNull()?.outcome == DeviceGroupTrust.Outcome.MADE
                        if (made && !b.groups.firstCommitDue() && b.groups.deviceGroupNostrId() == groupId) Unit else null
                    }
                    assertEquals(groupId, b.groups.deviceGroupNostrId())
                    assertTrue(a.groups.claims(groupId).isNotEmpty())
                    assertTrue(a.db.marmotPublishObligationDao().getAll().isEmpty())
                    assertTrue(b.db.marmotPublishObligationDao().getAll().isEmpty())
                    a.publications.filter { it.event.kind == GiftWrapEvent.KIND }.forEach {
                        assertTrue(it.event.tags.any { tag -> tag.size >= 2 && tag[0] == "expiration" })
                    }
                    assertHiddenSideEffectsAbsent(a, groupId)
                    assertHiddenSideEffectsAbsent(b, groupId)

                    val rosterBefore = a.groups.roster()
                    a.restart()
                    b.restart()
                    assertEquals(rosterBefore, a.groups.roster())
                    assertEquals(rosterBefore, b.groups.roster())
                    assertEquals(groupId, a.groups.deviceGroupNostrId())
                    assertEquals(groupId, b.groups.deviceGroupNostrId())

                    val epochBefore = a.manager.groupManager.getGroup(groupId)!!.epoch
                    val postRestart = assertNotNull(a.groups.applyStaged(a.groups.stageAnnouncement("a1".repeat(32))).event)
                    assertNotNull(postRestart)
                    eventually {
                        val other = b.manager.groupManager.getGroup(groupId)
                        if (other != null && other.epoch > epochBefore) Unit else null
                    }
                    assertEquals(a.manager.groupManager.getGroup(groupId)!!.epoch, b.manager.groupManager.getGroup(groupId)!!.epoch)

                    a.pause()
                    a.dropOk = true
                    val pendingEpoch = a.manager.groupManager.getGroup(groupId)!!.epoch
                    val unconfirmed = a.groups.applyStaged(a.groups.stageAnnouncement("b2".repeat(32)))
                    assertNull(unconfirmed.event)
                    assertEquals(pendingEpoch, a.manager.groupManager.getGroup(groupId)!!.epoch)
                    assertEquals(GroupLifecycleState.PENDING_PUBLISH, a.engine.gate.lifecycle(groupId))
                    assertEquals(1, a.db.marmotPublishObligationDao().getAll().size)
                    val original = a.publications.last { it.event.kind == GroupEvent.KIND }

                    a.dropOk = false
                    a.restart()
                    val retried = a.publications.last { it.event.kind == GroupEvent.KIND }
                    assertEquals(original.json, retried.json)
                    assertEquals(original.relays, retried.relays)
                    assertTrue(a.db.marmotPublishObligationDao().getAll().isEmpty())
                    assertEquals(GroupLifecycleState.STABLE, a.engine.gate.lifecycle(groupId))
                    eventually {
                        val left = a.manager.groupManager.getGroup(groupId)
                        val right = b.manager.groupManager.getGroup(groupId)
                        if (left != null && right != null && left.epoch == right.epoch && left.epoch > pendingEpoch) Unit else null
                    }
                    assertContentEquals(
                        a.manager.groupManager.getGroup(groupId)!!.epochAuthenticator,
                        b.manager.groupManager.getGroup(groupId)!!.epochAuthenticator,
                    )

                    assertNotNull(a.groups.applyStaged(a.groups.stageAnnouncement("c3".repeat(32))).event)
                    assertTrue(a.db.marmotPublishObligationDao().getAll().isEmpty())
                    assertHiddenSideEffectsAbsent(a, groupId)
                    assertHiddenSideEffectsAbsent(b, groupId)
                } finally {
                    a.close()
                    b.close()
                    JvmKeyStore.lock()
                    directory.deleteRecursively()
                }
            } catch (failure: Throwable) {
                runCatching { relay.preserveLog() }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
        }
    }
}
