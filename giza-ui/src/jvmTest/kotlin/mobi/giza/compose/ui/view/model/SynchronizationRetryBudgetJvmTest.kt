package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.SynchronizationEngine
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.nostr.FailedBroadcastRetryTracker
import mobi.giza.compose.repository.RelayRepository
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class SynchronizationRetryBudgetJvmTest {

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

    private class FakeSocketClient(
        override val socketUrl: String,
        private val onOpened: SocketConnectionOpenedCallback? = null,
    ) : NostrSocketClient {
        private val _incomingMessages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
        override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incomingMessages.asSharedFlow()
        override var autoReconnect: Boolean = false
        override suspend fun close() = Unit
        override suspend fun ensureSocketConnectionOrThrow() {
            onOpened?.invoke(socketUrl)
        }
        override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
        override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        override suspend fun sendCLOSE(subscriptionId: String) = Unit
        override suspend fun sendCOUNT(data: JsonObject): String = "unused"
        override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
        override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
    }

    @Test
    fun `M11 - identity switch does not reset FailedBroadcastRetryTracker budget`() = runBlocking {
        val idA = identity("0a".repeat(32), "alpha")
        val idB = identity("0b".repeat(32), "beta")
        val relayUrl = "wss://retry-budget.example"
        val activeIdentity = MutableStateFlow<Identity?>(null)

        val relayLists = mapOf(
            idA.nostrPublicKey to MutableStateFlow(
                listOf(Relay(publicKey = idA.nostrPublicKey, type = "user", url = relayUrl, read = true, write = true)),
            ),
            idB.nostrPublicKey to MutableStateFlow(
                listOf(Relay(publicKey = idB.nostrPublicKey, type = "user", url = relayUrl, read = true, write = true)),
            ),
        )
        val observations = Channel<String>(Channel.UNLIMITED)
        val relayRepository = object : RelayRepository {
            override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                emit(relayLists[publicKey]?.value.orEmpty())
                // emit resumes only after RelaysSocketManager processed this identity's list.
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
            ): NostrSocketClient = FakeSocketClient(wssUrl, onSocketConnectionOpened).also {
                onSocketConnectionOpened?.invoke(wssUrl)
            }
        }

        val tracker = FailedBroadcastRetryTracker(
            maxAttempts = 1,
            baseDelay = 0.seconds,
            reconnectCooldown = 0.seconds,
        )
        val nostrRepository = DatabaseNostrRepository(db, repoScope, activeIdentity)
        val chatRepository = DatabaseChatRepository(db, repoScope, activeIdentity)
        val vm = SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            relayRepository = relayRepository,
            scope = vmScope,
            nostrSocketClientFactory = socketFactory,
            failedBroadcastRetryTracker = tracker,
        )

        suspend fun awaitRelayObservation(expected: Identity) = withTimeout(30_000) {
            assertEquals(expected.nostrPublicKey, observations.receive())
        }

        activeIdentity.value = idA
        awaitRelayObservation(idA)

        // Seed a failed global broadcast row and consume its single retry attempt.
        val past = Clock.System.now() - 60.seconds
        val eventId = "ab".repeat(32)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = eventId,
                pubKey = idA.nostrPublicKey,
                kind = 1,
                tags = emptyArray(),
                content = "retry-budget-test",
                sig = "0".repeat(128),
            ),
        )
        db.broadcastNostrEventRequestDao().upsert(
            BroadcastNostrEventRequest(
                nostrEventId = eventId,
                relayURL = relayUrl,
                status = BroadcastStatus.FAILED,
                createdAt = past,
                updatedAt = past,
            ),
        )
        val req = assertNotNull(
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(eventId).singleOrNull(),
        )

        vm.sweepFailedBroadcastsForTest(reconnectedRelays = setOf(relayUrl))
        assertEquals(1, tracker.attemptCount(req.id))
        assertEquals(
            BroadcastStatus.PENDING,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )

        // Mark FAILED again so the row is eligible unless its retry budget is exhausted.
        val failedAgain = assertNotNull(db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id))
        db.broadcastNostrEventRequestDao().upsert(
            failedAgain.copy(status = BroadcastStatus.FAILED, updatedAt = past),
        )

        // Switch identities A -> null -> B -> A; M11 requires retry budget NOT to reset across switches.
        activeIdentity.value = null
        activeIdentity.value = idB
        awaitRelayObservation(idB)
        activeIdentity.value = idA
        awaitRelayObservation(idA)

        assertEquals(1, tracker.attemptCount(req.id), "Identity switch must not reset retry attempt counter")
        vm.sweepFailedBroadcastsForTest(reconnectedRelays = setOf(relayUrl))
        assertEquals(1, tracker.attemptCount(req.id))
        assertEquals(
            BroadcastStatus.FAILED,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
            "Exhausted broadcast row must remain FAILED after identity switch",
        )
    }
}
