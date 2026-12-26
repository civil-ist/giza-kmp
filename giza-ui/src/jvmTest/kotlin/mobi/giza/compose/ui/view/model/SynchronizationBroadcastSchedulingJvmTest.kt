package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.SynchronizationEngine
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.nostr.normalizedRelayComparisonKey
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.RelayRepository
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class SynchronizationBroadcastSchedulingJvmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val vmJob = SupervisorJob()
    private val repoJob = SupervisorJob()
    private val vmScope = CoroutineScope(vmJob + Dispatchers.IO)
    private val repoScope = CoroutineScope(repoJob + Dispatchers.IO)

    @AfterTest
    fun tearDown() {
        vmJob.cancel()
        repoJob.cancel()
        runBlocking {
            vmJob.join()
            repoJob.join()
        }
        db.close()
    }

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun identity(keyHex: String, name: String): Identity {
        val key = PrivateKey(ByteVector32(keyHex))
        return Identity.signing(
            id = key.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = key,
            userPrefs = UserPrefs(prefsStore("$name-user")),
            internalPrefs = InternalPrefs(prefsStore("$name-internal")),
        )
    }

    private class TestSocketClient(
        override val socketUrl: String,
        private val connectGate: CompletableDeferred<Unit>?,
        private val onOpened: SocketConnectionOpenedCallback?,
        private val onConnectEntered: ((String) -> Unit)? = null,
        private val onConnectExited: ((String) -> Unit)? = null,
        private val onEventSent: ((String, String) -> Unit)? = null,
        private val onEventGate: (suspend (String) -> Unit)? = null,
    ) : NostrSocketClient {
        private val _incomingMessages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 16)
        override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incomingMessages.asSharedFlow()
        override var autoReconnect: Boolean = false

        override suspend fun close() = Unit

        override suspend fun ensureSocketConnectionOrThrow() {
            if (connectGate != null) {
                onConnectEntered?.invoke(socketUrl)
                try {
                    connectGate.await()
                } finally {
                    onConnectExited?.invoke(socketUrl)
                }
            }
            onOpened?.invoke(socketUrl)
        }

        override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
        override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        override suspend fun sendCLOSE(subscriptionId: String) = Unit
        override suspend fun sendCOUNT(data: JsonObject): String = "unused"
        override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit

        override suspend fun sendEVENT(signedEvent: JsonObject) {
            val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
            onEventSent?.invoke(socketUrl, id)
            onEventGate?.invoke(id)
            _incomingMessages.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
        }
    }

    private suspend fun seedBroadcast(
        eventHex: String,
        authorPubKey: String,
        relayUrl: String,
        status: String = BroadcastStatus.PENDING,
        createdAt: kotlin.time.Instant,
    ): Long {
        if (db.nostrEventDao().getNostrEventById(eventHex) == null) {
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = eventHex,
                    pubKey = authorPubKey,
                    kind = 1,
                    tags = emptyArray(),
                    content = "test-$eventHex",
                    createdAt = createdAt,
                    updatedAt = createdAt,
                    sig = "0".repeat(128),
                )
            )
        }
        return db.broadcastNostrEventRequestDao().upsert(
            BroadcastNostrEventRequest(
                nostrEventId = eventHex,
                relayURL = relayUrl,
                status = status,
                createdAt = createdAt,
                updatedAt = createdAt,
            )
        )
    }

    private suspend fun awaitStatus(requestId: Long, expected: String) {
        try {
            withTimeout(15_000) {
                while (true) {
                    val current = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requestId)
                    if (current?.status == expected) return@withTimeout
                    delay(20)
                }
            }
        } catch (t: Throwable) {
            val all = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
                .map { "${it.id}:${it.relayURL}=${it.status}" }
            val heads = db.broadcastNostrEventRequestDao().observePendingBroadcastHeadPerRelay().first()
                .map { "${it.broadcastNostrEventRequest.id}:${it.broadcastNostrEventRequest.relayURL}" }
            throw AssertionError("Timed out waiting for id=$requestId -> $expected; rows=$all; heads=$heads", t)
        }
    }

    @Test
    fun `dead relay backlog does not head-of-line block a connected healthy relay`(): Unit = runBlocking {
        val user = identity("0c".repeat(32), "hol-test")
        val deadRelay = "wss://dead.example/"
        val healthyRelay = "wss://healthy.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val deadGate = CompletableDeferred<Unit>()
        val deadInFlight = AtomicInteger(0)

        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(
                    listOf(
                        Relay(publicKey = publicKey, type = "user", url = healthyRelay, read = true, write = true),
                    )
                )
                observations.send(publicKey)
            }
        }

        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                val isHealthy = normalizedRelayComparisonKey(wssUrl) == normalizedRelayComparisonKey(healthyRelay)
                return TestSocketClient(
                    socketUrl = wssUrl,
                    connectGate = if (isHealthy) null else deadGate,
                    onOpened = onSocketConnectionOpened,
                    onConnectEntered = if (isHealthy) null else { _ -> deadInFlight.incrementAndGet() },
                    onConnectExited = if (isHealthy) null else { _ -> deadInFlight.decrementAndGet() },
                ).also {
                    if (isHealthy) onSocketConnectionOpened?.invoke(wssUrl)
                }
            }
        }

        val nostrRepository = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
        )

        val now = Clock.System.now()
        val deadReqIds = (1..10).map { idx ->
            seedBroadcast(
                eventHex = idx.toString(16).padStart(64, 'a'),
                authorPubKey = user.nostrPublicKey,
                relayUrl = deadRelay,
                createdAt = now - (100 - idx).hours,
            )
        }
        val healthyReqId = seedBroadcast(
            eventHex = "f".repeat(64),
            authorPubKey = user.nostrPublicKey,
            relayUrl = healthyRelay,
            createdAt = now,
        )

        activeIdentity.value = user
        withTimeout(10_000) { assertEquals(user.nostrPublicKey, observations.receive()) }

        // Even while deadRelay is stalled, healthyRelay must publish promptly.
        awaitStatus(healthyReqId, BroadcastStatus.PUBLISHED)
        withTimeout(5_000) {
            while (deadInFlight.get() == 0) delay(20)
        }
        assertEquals(1, deadInFlight.get(), "only 1 row for disconnected deadRelay may be in flight at once")

        val deadStatuses = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .filter { it.id in deadReqIds }
            .map { it.status }
        assertEquals(1, deadStatuses.count { it == BroadcastStatus.PROCESSING })
        assertEquals(9, deadStatuses.count { it == BroadcastStatus.PENDING })

        deadGate.complete(Unit)
    }

    @Test
    fun `multiple stalled disconnected relays cannot starve reserved connected publish slots`(): Unit = runBlocking {
        val user = identity("0d".repeat(32), "reserved-test")
        val deadRelays = (1..4).map { "wss://dead-$it.example/" }
        val healthyRelay = "wss://healthy-reserved.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val deadGate = CompletableDeferred<Unit>()
        val activeDeadCount = AtomicInteger(0)
        val maxObservedDeadCount = AtomicInteger(0)

        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(
                    listOf(
                        Relay(publicKey = publicKey, type = "user", url = healthyRelay, read = true, write = true),
                    )
                )
                observations.send(publicKey)
            }
        }

        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                val isHealthy = normalizedRelayComparisonKey(wssUrl) == normalizedRelayComparisonKey(healthyRelay)
                return TestSocketClient(
                    socketUrl = wssUrl,
                    connectGate = if (isHealthy) null else deadGate,
                    onOpened = onSocketConnectionOpened,
                    onConnectEntered = if (isHealthy) null else { _ ->
                        val current = activeDeadCount.incrementAndGet()
                        maxObservedDeadCount.updateAndGet { prev -> maxOf(prev, current) }
                    },
                    onConnectExited = if (isHealthy) null else { _ ->
                        activeDeadCount.decrementAndGet()
                    },
                ).also {
                    if (isHealthy) onSocketConnectionOpened?.invoke(wssUrl)
                }
            }
        }

        val nostrRepository = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        val vm = SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
            maxConcurrentPublishes = 3,
            reservedConnectedPublishSlots = 1,
        )

        val now = Clock.System.now()
        deadRelays.forEachIndexed { idx, relay ->
            seedBroadcast(
                eventHex = (idx + 1).toString(16).padStart(64, 'b'),
                authorPubKey = user.nostrPublicKey,
                relayUrl = relay,
                createdAt = now - (50 - idx).hours,
            )
        }

        activeIdentity.value = user
        withTimeout(10_000) { assertEquals(user.nostrPublicKey, observations.receive()) }

        // Wait until disconnected relays fill the 2-slot non-connected cap (3 - 1 reserved).
        withTimeout(10_000) {
            while (activeDeadCount.get() < 2) delay(20)
        }
        delay(100)
        assertTrue(
            maxObservedDeadCount.get() <= 2,
            "disconnected relays exceeded non-reserved budget (max=${maxObservedDeadCount.get()})",
        )

        // Foregrounding calls reconnectAll(), which marks healthyRelay disconnected until opened.
        // Re-establish healthyRelay as connected before asserting reserved connected-slot dispatch.
        vm.relaysSocketManager.tryConnectingToAllRelays()
        withTimeout(10_000) {
            while (vm.relaysSocketManager.userRelayPoolStatus.value.none { (url, connected) ->
                connected && normalizedRelayComparisonKey(url) == normalizedRelayComparisonKey(healthyRelay)
            }) {
                delay(20)
            }
        }

        // Enqueue a brand-new message for the connected healthy relay while both disconnected slots are wedged.
        val healthyReqId = seedBroadcast(
            eventHex = "e".repeat(64),
            authorPubKey = user.nostrPublicKey,
            relayUrl = healthyRelay,
            createdAt = Clock.System.now(),
        )
        awaitStatus(healthyReqId, BroadcastStatus.PUBLISHED)

        deadGate.complete(Unit)
    }

    @Test
    fun `same relay requests drain in FIFO createdAt ASC, id ASC order`(): Unit = runBlocking {
        val user = identity("0e".repeat(32), "fifo-test")
        val healthyRelay = "wss://fifo-healthy.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val sentOrder = Collections.synchronizedList(mutableListOf<String>())

        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(
                    listOf(
                        Relay(publicKey = publicKey, type = "user", url = healthyRelay, read = true, write = true),
                    )
                )
                observations.send(publicKey)
            }
        }

        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = TestSocketClient(
                socketUrl = wssUrl,
                connectGate = null,
                onOpened = onSocketConnectionOpened,
                onEventSent = { _, id -> sentOrder += id },
            ).also {
                onSocketConnectionOpened?.invoke(wssUrl)
            }
        }

        val nostrRepository = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
            maxConcurrentPublishesPerConnectedRelay = 1,
        )

        val t0 = Clock.System.now() - 10.hours
        val id1 = "1".repeat(64)
        val id2 = "2".repeat(64)
        val id3 = "3".repeat(64)
        val req1 = seedBroadcast(id1, user.nostrPublicKey, healthyRelay, createdAt = t0)
        val req2 = seedBroadcast(id2, user.nostrPublicKey, healthyRelay, createdAt = t0 + 1.hours)
        val req3 = seedBroadcast(id3, user.nostrPublicKey, healthyRelay, createdAt = t0 + 2.hours)

        activeIdentity.value = user
        withTimeout(10_000) { assertEquals(user.nostrPublicKey, observations.receive()) }

        awaitStatus(req1, BroadcastStatus.PUBLISHED)
        awaitStatus(req2, BroadcastStatus.PUBLISHED)
        awaitStatus(req3, BroadcastStatus.PUBLISHED)
        assertEquals(listOf(id1, id2, id3), sentOrder.toList())
    }

    @Test
    fun `startup requeue preserves recent failures and interrupted processing while leaving ancient failures alone`(): Unit = runBlocking {
        val user = identity("0f".repeat(32), "startup-requeue-test")
        val nostrRepository = DatabaseNostrRepository(db, repoScope, MutableStateFlow(user))
        val now = Clock.System.now()

        val oldProcessing = seedBroadcast(
            eventHex = "10".padEnd(64, '0'),
            authorPubKey = user.nostrPublicKey,
            relayUrl = "wss://dead.example/",
            status = BroadcastStatus.PROCESSING,
            createdAt = now - 48.hours,
        )
        val ancientFailed = seedBroadcast(
            eventHex = "20".padEnd(64, '0'),
            authorPubKey = user.nostrPublicKey,
            relayUrl = "wss://dead.example/",
            status = BroadcastStatus.FAILED,
            createdAt = now - 48.hours,
        )
        val recentFailed = seedBroadcast(
            eventHex = "30".padEnd(64, '0'),
            authorPubKey = user.nostrPublicKey,
            relayUrl = "wss://dead.example/",
            status = BroadcastStatus.FAILED,
            createdAt = now - 1.hours,
        )

        val changed = nostrRepository.requeueStaleBroadcastNostrEventRequests()
        assertEquals(2, changed)
        assertEquals(
            BroadcastStatus.PENDING,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(oldProcessing)?.status,
        )
        assertEquals(
            BroadcastStatus.FAILED,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(ancientFailed)?.status,
        )
        assertEquals(
            BroadcastStatus.PENDING,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(recentFailed)?.status,
        )
    }

    @Test
    fun `identity switch cancelling mid-claim handoff restores pending status so replacement pump still publishes`(): Unit = runBlocking {
        val user1 = identity("1a".repeat(32), "switch-user-1")
        val user2 = identity("1b".repeat(32), "switch-user-2")
        val healthyRelay = "wss://handoff-healthy.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)

        val relayObservations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(listOf(Relay(publicKey = publicKey, type = "user", url = healthyRelay, read = true, write = true)))
                relayObservations.send(publicKey)
            }
        }

        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = TestSocketClient(
                socketUrl = wssUrl,
                connectGate = null,
                onOpened = onSocketConnectionOpened,
            ).also {
                onSocketConnectionOpened?.invoke(wssUrl)
            }
        }

        val delegateRepo = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        val firstClaimLatched = AtomicBoolean(false)
        val claimCommitted = CompletableDeferred<Unit>()
        val user1PumpCancelled = CompletableDeferred<Unit>()
        val releaseClaimHandoff = CompletableDeferred<Unit>()

        val wrappedRepo = object : NostrRepository by delegateRepo {
            override suspend fun observePendingSynchronizeNostrEventRequests(
                ownerPublicKey: String,
            ) = delegateRepo.observePendingSynchronizeNostrEventRequests(ownerPublicKey).onCompletion { cause ->
                if (ownerPublicKey == user1.nostrPublicKey && cause is CancellationException) {
                    user1PumpCancelled.complete(Unit)
                }
            }

            override suspend fun claimPendingBroadcastRequest(
                broadcastNostrEventRequest: BroadcastNostrEventRequest,
            ): Boolean {
                val claimed = delegateRepo.claimPendingBroadcastRequest(broadcastNostrEventRequest)
                if (claimed && firstClaimLatched.compareAndSet(false, true)) {
                    claimCommitted.complete(Unit)
                    releaseClaimHandoff.await()
                }
                return claimed
            }
        }

        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = wrappedRepo,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
        )

        val reqId = seedBroadcast(
            eventHex = "9".repeat(64),
            authorPubKey = user1.nostrPublicKey,
            relayUrl = healthyRelay,
            createdAt = Clock.System.now(),
        )

        activeIdentity.value = user1
        withTimeout(10_000) {
            assertEquals(user1.nostrPublicKey, relayObservations.receive())
            claimCommitted.await()
        }
        assertEquals(
            BroadcastStatus.PROCESSING,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqId)?.status,
        )

        // Cancel user1's pump during claim-to-worker handoff by switching active identity.
        activeIdentity.value = user2
        withTimeout(10_000) {
            user1PumpCancelled.await()
        }
        releaseClaimHandoff.complete(Unit)

        // Replacement pump for user2 must still see and publish the request (one-shot startup requeue is already spent).
        awaitStatus(reqId, BroadcastStatus.PUBLISHED)
    }

    @Test
    fun `production defaults claim same-relay requests in createdAt ASC order and cap at 2 in flight`(): Unit = runBlocking {
        val user = identity("1c".repeat(32), "prod-defaults-test")
        val healthyRelay = "wss://prod-defaults.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val claimedOrder = Collections.synchronizedList(mutableListOf<String>())
        val activeEvents = AtomicInteger(0)
        val maxActiveEvents = AtomicInteger(0)
        val firstTwoEntered = CompletableDeferred<Unit>()
        val releaseFirstTwo = CompletableDeferred<Unit>()

        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(listOf(Relay(publicKey = publicKey, type = "user", url = healthyRelay, read = true, write = true)))
                observations.send(publicKey)
            }
        }

        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = TestSocketClient(
                socketUrl = wssUrl,
                connectGate = null,
                onOpened = onSocketConnectionOpened,
                onEventGate = { id ->
                    val current = activeEvents.incrementAndGet()
                    maxActiveEvents.updateAndGet { prev -> maxOf(prev, current) }
                    if (current == 2) {
                        firstTwoEntered.complete(Unit)
                    }
                    try {
                        if (id != "3".repeat(64)) {
                            releaseFirstTwo.await()
                        }
                    } finally {
                        activeEvents.decrementAndGet()
                    }
                },
            ).also {
                onSocketConnectionOpened?.invoke(wssUrl)
            }
        }

        val delegateRepo = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val wrappedRepo = object : NostrRepository by delegateRepo {
            override suspend fun claimPendingBroadcastRequest(
                broadcastNostrEventRequest: BroadcastNostrEventRequest,
            ): Boolean {
                val claimed = delegateRepo.claimPendingBroadcastRequest(broadcastNostrEventRequest)
                if (claimed) {
                    claimedOrder += broadcastNostrEventRequest.nostrEventId
                }
                return claimed
            }
        }
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)

        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = wrappedRepo,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
        )

        val t0 = Clock.System.now() - 10.hours
        val id1 = "1".repeat(64)
        val id2 = "2".repeat(64)
        val id3 = "3".repeat(64)
        val req1 = seedBroadcast(id1, user.nostrPublicKey, healthyRelay, createdAt = t0)
        val req2 = seedBroadcast(id2, user.nostrPublicKey, healthyRelay, createdAt = t0 + 1.hours)
        val req3 = seedBroadcast(id3, user.nostrPublicKey, healthyRelay, createdAt = t0 + 2.hours)

        activeIdentity.value = user
        withTimeout(10_000) {
            assertEquals(user.nostrPublicKey, observations.receive())
            firstTwoEntered.await()
        }
        delay(100)
        assertEquals(listOf(id1, id2), claimedOrder.toList())
        assertEquals(2, maxActiveEvents.get(), "production default allows at most 2 concurrent connected publishes per relay")
        assertEquals(BroadcastStatus.PENDING, db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req3)?.status)

        releaseFirstTwo.complete(Unit)
        awaitStatus(req1, BroadcastStatus.PUBLISHED)
        awaitStatus(req2, BroadcastStatus.PUBLISHED)
        awaitStatus(req3, BroadcastStatus.PUBLISHED)
        assertEquals(listOf(id1, id2, id3), claimedOrder.toList())
    }

    @Test
    fun `cancelled opt-out under contention still cancels the publisher before relay handoff`(): Unit = runBlocking {
        val user = identity("2c".repeat(32), "receipt-opt-out-test")
        val relayUrl = "wss://receipt-opt-out.example/"
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val connectGate = CompletableDeferred<Unit>()
        val connectEntered = CompletableDeferred<Unit>()
        val connectExited = CompletableDeferred<Unit>()
        val eventSent = AtomicBoolean(false)

        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(listOf(Relay(publicKey = publicKey, type = "user", url = relayUrl, read = true, write = true)))
                observations.send(publicKey)
            }
        }
        val socketFactory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = TestSocketClient(
                socketUrl = wssUrl,
                connectGate = connectGate,
                onOpened = onSocketConnectionOpened,
                onConnectEntered = { connectEntered.complete(Unit) },
                onConnectExited = { connectExited.complete(Unit) },
                onEventSent = { _, _ -> eventSent.set(true) },
            )
        }

        val nostrRepository = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
        )

        val groupEventId = "ab".repeat(32)
        val innerEventId = "cd".repeat(32)
        val now = Clock.System.now()
        db.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId,
                pubKey = user.nostrPublicKey,
                kind = MarmotGroupEvent.KIND,
                tags = emptyArray(),
                content = "encrypted",
                sig = "0".repeat(128),
                createdAt = now,
            )
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId,
                userPublicKey = user.nostrPublicKey,
                publicKey = user.nostrPublicKey,
                chatRoomId = "receipt-room",
                signature = "0".repeat(128),
                encryptedContent = "encrypted",
                expiresAt = null,
                createdAt = now,
            )
        )
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = innerEventId,
                publicKey = user.nostrPublicKey,
                marmotGroupEventId = groupEventId,
                tags = emptyArray(),
                content = "",
                chatRoomId = "receipt-room",
                kind = DeliveryReceipt.KIND,
                createdAt = now,
            )
        )
        val requestId = seedBroadcast(groupEventId, user.nostrPublicKey, relayUrl, createdAt = now)

        activeIdentity.value = user
        withTimeout(10_000) {
            assertEquals(user.nostrPublicKey, observations.receive())
            connectEntered.await()
        }

        val settings = DeliveryReceiptSettingsStore(db)
        val contentionStarted = CompletableDeferred<Unit>()
        val releaseRegistry = CompletableDeferred<Unit>()
        val contention = async(Dispatchers.Default) {
            db.deliveryReceiptDispatchRegistry.register(
                eventId = "ef".repeat(32),
                sender = user.nostrPublicKey,
                job = Job(),
                isEnabled = {
                    contentionStarted.complete(Unit)
                    releaseRegistry.await()
                    true
                },
            )
        }
        try {
            withTimeout(10_000) { contentionStarted.await() }
            val saveJob = async(Dispatchers.Default) { settings.save(user.nostrPublicKey, false) }
            withTimeout(10_000) {
                while (settings.isEnabled(user.nostrPublicKey)) delay(20)
            }
            // Cancel while the post-commit revocation is waiting behind the contending registration.
            saveJob.cancel()
            releaseRegistry.complete(Unit)
            withTimeout(10_000) { contention.await() }
            // The connection remains paused: only cooperative cancellation can reach this finally.
            withTimeout(10_000) { connectExited.await() }
            saveJob.join()
            connectGate.complete(Unit)
            vmJob.cancel()
            vmJob.join()
        } finally {
            releaseRegistry.complete(Unit)
            connectGate.complete(Unit)
        }

        assertFalse(eventSent.get(), "the cancelled receipt reached the relay")
        assertNull(db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requestId))
    }
}
