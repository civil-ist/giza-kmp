package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.exceptions.GiftWrapImpersonationException
import mobi.giza.compose.exceptions.GiftWrapPayloadUnsupportedException
import mobi.giza.compose.exceptions.GiftWrapSealDecryptionException
import mobi.giza.compose.exceptions.GiftWrapUnsealException
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.nostr.SignInSync
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.RelayRepository
import okio.Path.Companion.toPath
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SynchronizationEngineSyncRetryJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val relayUrl = "wss://sync-retry.example/"

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `classifies permanent gift wrap failures including cause chains without looping on cycles`() {
        assertTrue(SynchronizationEngine.isPermanentPerEventSyncFailure(GiftWrapUnsealException("bad seal")))
        assertTrue(SynchronizationEngine.isPermanentPerEventSyncFailure(GiftWrapSealDecryptionException("bad payload")))
        assertTrue(SynchronizationEngine.isPermanentPerEventSyncFailure(GiftWrapImpersonationException("spoof")))
        assertTrue(SynchronizationEngine.isPermanentPerEventSyncFailure(GiftWrapPayloadUnsupportedException("unsupported")))
        assertTrue(
            SynchronizationEngine.isPermanentPerEventSyncFailure(
                IllegalStateException("wrapped", GiftWrapUnsealException("inner"))
            )
        )
        assertFalse(SynchronizationEngine.isPermanentPerEventSyncFailure(IllegalStateException("transient db busy")))

        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertFalse(SynchronizationEngine.isPermanentPerEventSyncFailure(a))
    }

    @Test
    fun `permanent gift wrap failure in event and batch skips bad event and drains next request`() = runBlocking {
        val badSingle = sampleEvent("bad-single", 1_700_000_001L)
        val goodSingle = sampleEvent("good-single", 1_700_000_002L)
        val badInBatch = sampleEvent("bad-batch", 1_700_000_003L)
        val goodInBatch = sampleEvent("good-batch", 1_700_000_004L)
        val followUpEvent = sampleEvent("follow-up", 1_700_000_005L)

        val req1 = syncRequest(id = "req-1-permanent", createdAtSec = 100L)
        val req2 = syncRequest(id = "req-2-followup", createdAtSec = 200L)
        db.synchronizeNostrEventRequestDao().insert(listOf(req1, req2))

        val savedIds = mutableListOf<String>()
        val failedRequests = mutableListOf<String>()
        val baseRepo = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val repository = object : NostrRepository by baseRepo {
            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                synchronizeNostrEventRequest: SynchronizeNostrEventRequest,
                synchronizationRelayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                when (nostrEvent.id) {
                    badSingle.id -> throw GiftWrapUnsealException("cannot unseal")
                    badInBatch.id -> throw GiftWrapImpersonationException("pubkey mismatch")
                    else -> {
                        synchronized(savedIds) { savedIds += nostrEvent.id }
                        baseRepo.saveNostrEvent(nostrEvent, synchronizeNostrEventRequest, synchronizationRelayURLs, activeKeyPair)
                    }
                }
            }

            override suspend fun synchronizeNostrEventRequestFailed(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
                synchronized(failedRequests) { failedRequests += synchronizeNostrEventRequest.id }
                baseRepo.synchronizeNostrEventRequestFailed(synchronizeNostrEventRequest)
            }
        }

        val socketFactory = FakeSocketFactory { subId, emit ->
            when (subId) {
                req1.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, badSingle))
                    emit(NostrIncomingMessage.EventMessage(subId, goodSingle))
                    emit(NostrIncomingMessage.EventsMessage(subId, listOf(badInBatch, goodInBatch)))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
                req2.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, followUpEvent))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
            }
        }

        withEngine(repository, socketFactory) {
            withTimeout(15.seconds) {
                while (true) {
                    val statuses = db.synchronizeNostrEventRequestDao().getAll().associate { it.id to it.status }
                    if (statuses[req1.id] in setOf("processed", SignInSync.STATUS_COMPLETE) &&
                        statuses[req2.id] in setOf("processed", SignInSync.STATUS_COMPLETE)
                    ) {
                        break
                    }
                    kotlinx.coroutines.delay(50.milliseconds)
                }
            }
        }

        assertTrue(failedRequests.isEmpty(), "permanent per-event failures must not mark the whole request failed")
        synchronized(savedIds) {
            assertTrue(goodSingle.id in savedIds, "valid EventMessage sibling should be saved")
            assertTrue(goodInBatch.id in savedIds, "valid EventsMessage sibling should be saved")
            assertTrue(followUpEvent.id in savedIds, "subsequent queued request must not be starved")
        }
    }

    @Test
    fun `transient sync failure backs off and marks request failed at retry cap so next request drains`() = runBlocking {
        val transientEvent = sampleEvent("transient-event", 1_700_000_010L)
        val followUpEvent = sampleEvent("followup-event", 1_700_000_011L)

        val req1 = syncRequest(id = "req-1-transient", createdAtSec = 100L)
        val req2 = syncRequest(id = "req-2-after-cap", createdAtSec = 200L)
        db.synchronizeNostrEventRequestDao().insert(listOf(req1, req2))

        val recordedBackoffAttempts = mutableListOf<Int>()
        val req1DeliveryCount = java.util.concurrent.atomic.AtomicInteger(0)
        val req2Saved = java.util.concurrent.atomic.AtomicBoolean(false)

        val baseRepo = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val repository = object : NostrRepository by baseRepo {
            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                synchronizeNostrEventRequest: SynchronizeNostrEventRequest,
                synchronizationRelayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                if (synchronizeNostrEventRequest.id == req1.id) {
                    req1DeliveryCount.incrementAndGet()
                    throw IllegalStateException("simulated transient failure")
                }
                if (nostrEvent.id == followUpEvent.id) {
                    req2Saved.set(true)
                }
                baseRepo.saveNostrEvent(nostrEvent, synchronizeNostrEventRequest, synchronizationRelayURLs, activeKeyPair)
            }
        }

        val socketFactory = FakeSocketFactory { subId, emit ->
            when (subId) {
                req1.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, transientEvent))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
                req2.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, followUpEvent))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
            }
        }

        withEngine(
            repository = repository,
            socketFactory = socketFactory,
            configure = { engine ->
                engine.maxSyncRequestRetriesForTest = 3
                engine.syncRequestRetryDelayForTest = { attempt ->
                    synchronized(recordedBackoffAttempts) { recordedBackoffAttempts += attempt }
                    10.milliseconds
                }
            },
        ) {
            withTimeout(15.seconds) {
                while (true) {
                    val statuses = db.synchronizeNostrEventRequestDao().getAll().associate { it.id to it.status }
                    if (statuses[req1.id] == "failed" &&
                        statuses[req2.id] in setOf("processed", SignInSync.STATUS_COMPLETE)
                    ) {
                        break
                    }
                    kotlinx.coroutines.delay(50.milliseconds)
                }
            }
        }

        assertEquals(3, req1DeliveryCount.get(), "should stop retrying at maxSyncRequestRetriesForTest")
        assertEquals(listOf(1, 2), synchronized(recordedBackoffAttempts) { recordedBackoffAttempts.toList() })
        assertTrue(req2Saved.get(), "next queued request must drain after req1 hits retry cap")
    }

    @Test
    fun `undecryptable kind 1059 gift wrap throws GiftWrapUnsealException classified as permanent`() = runBlocking {
        val receiver = KeyPair()
        val throwaway = KeyPair()
        val badWrap = NostrSignerSync(throwaway).sign<Event>(
            createdAt = 1_700_000_050L,
            kind = GiftWrapEvent.KIND,
            tags = arrayOf(arrayOf("p", receiver.pubKey.toHexKey())),
            content = "not-valid-nip44-ciphertext",
        )
        val nostrEvent = NostrEvent(
            id = badWrap.id,
            pubKey = badWrap.pubKey,
            kind = badWrap.kind,
            tags = badWrap.tags,
            content = badWrap.content,
            sig = badWrap.sig,
            createdAt = Instant.fromEpochSeconds(badWrap.createdAt),
        )

        val thrown = assertFailsWith<GiftWrapUnsealException> {
            db.nostrDao().storeNostrEvent(
                nostrEvent = nostrEvent,
                relayURL = relayUrl,
                synchronizationRelayURLs = listOf(relayUrl),
                level = 0,
                activeKeyPair = receiver,
            )
        }
        assertTrue(SynchronizationEngine.isPermanentPerEventSyncFailure(thrown))
    }

    @Test
    fun `terminal failed write error schedules flusher retry and does not wedge sync queue`() = runBlocking {
        val transientEvent = sampleEvent("transient-retry-event", 1_700_000_020L)
        val followUpEvent = sampleEvent("followup-after-write-fail", 1_700_000_021L)

        val req1 = syncRequest(id = "req-1-mark-fail", createdAtSec = 100L)
        val req2 = syncRequest(id = "req-2-must-drain", createdAtSec = 200L)
        db.synchronizeNostrEventRequestDao().insert(listOf(req1, req2))

        val markFailedAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val req2Saved = java.util.concurrent.atomic.AtomicBoolean(false)

        val baseRepo = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        baseRepo.deferredInMemoryRetryDelayForTest = { 10.milliseconds }
        baseRepo.beforeSyncCompletionWriteHookForTest = { requestId ->
            if (requestId == req1.id && markFailedAttempts.incrementAndGet() == 1) {
                throw IllegalStateException("simulated transient markCompleteIfSent failure")
            }
        }
        val repository = object : NostrRepository by baseRepo {
            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                synchronizeNostrEventRequest: SynchronizeNostrEventRequest,
                synchronizationRelayURLs: List<String>,
                activeKeyPair: KeyPair,
            ) {
                if (synchronizeNostrEventRequest.id == req1.id) {
                    throw IllegalStateException("simulated transient sync failure")
                }
                if (nostrEvent.id == followUpEvent.id) {
                    req2Saved.set(true)
                }
                baseRepo.saveNostrEvent(nostrEvent, synchronizeNostrEventRequest, synchronizationRelayURLs, activeKeyPair)
            }
        }

        val socketFactory = FakeSocketFactory { subId, emit ->
            when (subId) {
                req1.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, transientEvent))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
                req2.id -> {
                    emit(NostrIncomingMessage.EventMessage(subId, followUpEvent))
                    emit(NostrIncomingMessage.EoseMessage(subId))
                }
            }
        }

        withEngine(
            repository = repository,
            socketFactory = socketFactory,
            configure = { engine ->
                engine.maxSyncRequestRetriesForTest = 2
                engine.syncRequestRetryDelayForTest = { 10.milliseconds }
            },
        ) {
            withTimeout(15.seconds) {
                while (true) {
                    val statuses = db.synchronizeNostrEventRequestDao().getAll().associate { it.id to it.status }
                    if (statuses[req1.id] == "failed" &&
                        statuses[req2.id] in setOf("processed", SignInSync.STATUS_COMPLETE)
                    ) {
                        break
                    }
                    kotlinx.coroutines.delay(50.milliseconds)
                }
            }
        }

        assertTrue(markFailedAttempts.get() >= 2, "flusher must retry failed markCompleteIfSent write")
        assertTrue(req2Saved.get(), "next queued request must drain after mark-failed recovery commits")
    }

    @Test
    fun `observeProfilesByPublicKeys chunks queries beyond SQLite bind limit`() = runBlocking {
        val totalKeys = 1_200
        val keys = (0 until totalKeys).map { idx -> idx.toString(16).padStart(64, '0') }
        val earlyKey = keys[5]
        val lateKey = keys[1_150]
        val anchorEvent = sampleEvent("profile-anchor", 1_700_000_100L)
        db.nostrEventDao().upsert(anchorEvent)
        db.profileDao().upsert(
            mobi.giza.compose.database.model.Profile(
                publicKey = earlyKey,
                displayName = "Early Member",
                nostrEventId = anchorEvent.id,
                createdAt = Instant.fromEpochSeconds(1_700_000_101L),
            )
        )
        db.profileDao().upsert(
            mobi.giza.compose.database.model.Profile(
                publicKey = lateKey,
                displayName = "Late Member",
                nostrEventId = anchorEvent.id,
                createdAt = Instant.fromEpochSeconds(1_700_000_102L),
            )
        )

        val repo = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val observed = withTimeout(5.seconds) {
            repo.observeProfilesByPublicKeys(keys).first()
        }
        assertEquals(setOf(earlyKey, lateKey), observed.map { it.publicKey }.toSet())
    }

    private fun sampleEvent(label: String, createdAtSec: Long): NostrEvent {
        val kp = KeyPair()
        val signed = NostrSignerSync(kp).sign<Event>(createdAtSec, 1, emptyArray(), label)
        return NostrEvent(
            id = signed.id,
            pubKey = signed.pubKey,
            kind = signed.kind,
            tags = signed.tags,
            content = signed.content,
            sig = signed.sig,
            createdAt = Instant.fromEpochSeconds(signed.createdAt),
        )
    }

    private fun syncRequest(id: String, createdAtSec: Long) = SynchronizeNostrEventRequest(
        id = id,
        purpose = "notes-history",
        status = "pending",
        relayURL = relayUrl,
        level = 0,
        synchronizationFilters = arrayOf(SynchronizationFilter(kinds = arrayOf(1))),
        createdAt = Instant.fromEpochSeconds(createdAtSec),
        updatedAt = Instant.fromEpochSeconds(createdAtSec),
    )

    private suspend fun withEngine(
        repository: NostrRepository,
        socketFactory: NostrSocketClientFactory,
        configure: (SynchronizationEngine) -> Unit = {},
        block: suspend (SynchronizationEngine) -> Unit,
    ) {
        val key = PrivateKey(ByteVector32("05".repeat(32)))
        val dir = kotlin.io.path.createTempDirectory("sync-retry-test").toFile()
        val identity = Identity.readOnly(
            id = key.publicKey().xOnly().toWalletId(),
            nostrPublicKey = key.nostrPublicKeyHex(),
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("u.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("i.preferences_pb").path.toPath() }),
        )
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val engine = SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = repository,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            relayRepository = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flowOf(emptyList())
            },
            scope = engineScope,
            nostrSocketClientFactory = socketFactory,
        )
        configure(engine)
        activeIdentity.value = identity
        try {
            block(engine)
        } finally {
            engineScope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    private class FakeSocketFactory(
        private val onReq: suspend (subId: String, emit: suspend (NostrIncomingMessage) -> Unit) -> Unit,
    ) : NostrSocketClientFactory {
        override fun create(
            wssUrl: String,
            incomingCompressionEnabled: Boolean,
            onSocketConnectionOpened: SocketConnectionOpenedCallback?,
            onSocketConnectionClosed: SocketConnectionClosedCallback?,
            onSocketConnectionReopened: SocketConnectionReopenedCallback?,
        ): NostrSocketClient = object : NostrSocketClient {
            private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            private val messages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 64)
            override val socketUrl: String = wssUrl
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = messages.asSharedFlow()
            override var autoReconnect: Boolean = false
            override suspend fun close() {
                scope.cancel()
            }
            override suspend fun ensureSocketConnectionOrThrow() {
                onSocketConnectionOpened?.invoke(wssUrl)
            }
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "0"
            override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) {
                dispatchReq(subscriptionId)
            }
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
                val array = runCatching { Json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return
                if (array.size >= 2 && array[0].jsonPrimitive.content == "REQ") {
                    dispatchReq(array[1].jsonPrimitive.content)
                }
            }
            private fun dispatchReq(subId: String) {
                scope.launch {
                    messages.subscriptionCount.first { it > 0 }
                    delay(10.milliseconds)
                    onReq(subId) { msg -> messages.emit(msg) }
                }
            }
        }
    }
}
