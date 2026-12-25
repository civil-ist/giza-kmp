package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.client.EmptyNostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocketListener
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestLogout
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestPing
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerResponse
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectEvent
import com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.readText
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository

class GroupBunkerResourceBoundsJvmTest {
    @Test
    fun `blocked relay writer bounds the application queue and recovers in FIFO order`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = BlockedSocketSession()
        val listener = RecordingSocketListener()
        val socket = GroupBunkerWebsocketBuilder(
            scope = scope,
            outgoingCapacity = 2,
            openSession = { session },
        ).build(NormalizedRelayUrl("wss://relay.example"), listener)

        try {
            assertFalse(socket.send("before-open"))
            socket.connect()
            withTimeout(10_000) { listener.opened.await() }
            assertTrue(socket.send("first"))
            withTimeout(10_000) { session.firstWriteStarted.await() }
            assertTrue(socket.send("second"))
            assertTrue(socket.send("third"))
            assertFalse(socket.send("overflow"), "The full application queue must reject rather than retain")

            session.writeGate.complete(Unit)
            assertEquals("first", withTimeout(10_000) { session.written.receive() })
            assertEquals("second", withTimeout(10_000) { session.written.receive() })
            assertEquals("third", withTimeout(10_000) { session.written.receive() })
            assertNull(session.written.tryReceive().getOrNull())

            assertTrue(socket.send("fourth"), "Capacity must be reusable after the writer drains")
            assertEquals("fourth", withTimeout(10_000) { session.written.receive() })
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `disconnect cancels a writer parked on socket backpressure and rejects later sends`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = BlockedSocketSession()
        val listener = RecordingSocketListener()
        val socket = GroupBunkerWebsocketBuilder(
            scope = scope,
            outgoingCapacity = 1,
            openSession = { session },
        ).build(NormalizedRelayUrl("wss://relay.example"), listener)

        try {
            socket.connect()
            withTimeout(10_000) { listener.opened.await() }
            assertTrue(socket.send("blocked"))
            withTimeout(10_000) { session.firstWriteStarted.await() }
            assertTrue(socket.send("queued"))
            assertFalse(socket.send("overflow"))

            withTimeout(10_000) { socket.disconnect() }
            assertFalse(socket.send("after-disconnect"))
            assertTrue(socket.needsReconnect())
            assertFalse(session.writeGate.isCompleted)
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `stale connection cleanup cannot close a healthy replacement`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = BlockedSocketSession().apply { closeLatch = CountDownLatch(1) }
        val second = BlockedSocketSession().apply { writeGate.complete(Unit) }
        val sessions = ArrayDeque(listOf(first, second))
        val connectionJobs = mutableListOf<Job>()
        val listener = RecordingSocketListener()
        val socket = GroupBunkerWebsocketBuilder(
            scope = scope,
            outgoingCapacity = 2,
            openSession = {
                connectionJobs += checkNotNull(currentCoroutineContext()[Job])
                sessions.removeFirst()
            },
        ).build(NormalizedRelayUrl("wss://relay.example"), listener)

        try {
            socket.connect()
            withTimeout(10_000) { listener.openedTimes.receive() }
            socket.disconnect()
            withTimeout(10_000) { first.closeEntered.await() }

            socket.connect()
            withTimeout(10_000) { listener.openedTimes.receive() }
            assertTrue(socket.send("replacement"))
            assertEquals("replacement", withTimeout(10_000) { second.written.receive() })

            first.closeLatch?.countDown()
            withTimeout(10_000) { connectionJobs.first().join() }
            assertTrue(socket.send("after-old-cleanup"))
            assertEquals("after-old-cleanup", withTimeout(10_000) { second.written.receive() })
        } finally {
            first.closeLatch?.countDown()
            socket.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `stale connection failure never reaches the replacement listener`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val second = BlockedSocketSession().apply { writeGate.complete(Unit) }
        val connectionJobs = mutableListOf<Job>()
        var opens = 0
        val listener = RecordingSocketListener()
        val socket = GroupBunkerWebsocketBuilder(
            scope = scope,
            openSession = {
                connectionJobs += checkNotNull(currentCoroutineContext()[Job])
                if (opens++ == 0) {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) { releaseFirst.await() }
                    throw IllegalStateException("stale open failure")
                }
                second
            },
        ).build(NormalizedRelayUrl("wss://relay.example"), listener)

        try {
            socket.connect()
            withTimeout(10_000) { firstStarted.await() }
            socket.disconnect()
            socket.connect()
            withTimeout(10_000) { listener.openedTimes.receive() }
            releaseFirst.complete(Unit)
            withTimeout(10_000) { connectionJobs.first().join() }
            assertEquals(0, listener.failureCount)
            assertEquals(0, listener.closeCount)
            assertTrue(socket.send("healthy-replacement"))
            assertEquals("healthy-replacement", withTimeout(10_000) { second.written.receive() })
        } finally {
            releaseFirst.complete(Unit)
            socket.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `writer failure reports once and permits a healthy reconnect`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = BlockedSocketSession().apply { writeError = IllegalStateException("writer failed") }
        val second = BlockedSocketSession().apply { writeGate.complete(Unit) }
        val sessions = ArrayDeque(listOf(first, second))
        val connectionJobs = mutableListOf<Job>()
        val listener = RecordingSocketListener()
        val socket = GroupBunkerWebsocketBuilder(
            scope = scope,
            openSession = {
                connectionJobs += checkNotNull(currentCoroutineContext()[Job])
                sessions.removeFirst()
            },
        ).build(NormalizedRelayUrl("wss://relay.example"), listener)

        try {
            socket.connect()
            withTimeout(10_000) { listener.openedTimes.receive() }
            assertTrue(socket.send("trigger-writer-failure"))
            withTimeout(10_000) { listener.failures.receive() }
            withTimeout(10_000) { connectionJobs.first().join() }
            assertEquals(1, listener.failureCount)

            socket.connect()
            withTimeout(10_000) { listener.openedTimes.receive() }
            assertTrue(socket.send("after-reconnect"))
            assertEquals("after-reconnect", withTimeout(10_000) { second.written.receive() })
            assertEquals(1, listener.failureCount)
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `paired client sustains request burst above unpaired intake limit`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = LoopbackNostrClient()
        val frostRepository = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true
        }
        val manager = GroupBunkerManager(
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            frostSigningRepository = frostRepository,
            activeUserPublicKeyProvider = { "a".repeat(64) },
            scope = scope,
            clientFactory = { client },
        )
        val roomId = "b".repeat(64)
        val relay = NormalizedRelayUrl("wss://relay.twentyone.ist")
        val externalSigner = NostrSignerInternal(KeyPair())

        try {
            val active = manager.startBunker(roomId, listOf(relay.url)).getOrThrow()
            withTimeout(10_000) { client.subscribed.await() }
            val parsed = checkNotNull(NostrConnectURI.parseBunker(active.bunkerUri))
            suspend fun deliver(request: com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest) {
                val envelope = NostrConnectEvent.create(request, active.transportPublicKey, externalSigner)
                client.deliver(envelope, relay)
            }

            deliver(BunkerRequestConnect(id = "pair", remoteKey = active.transportPublicKey, secret = parsed.secret))
            withTimeout(10_000) {
                manager.activeBunkers.first { it[roomId]?.pairedClientCount == 1 }
            }
            val connectEvent = withTimeout(10_000) { client.published.receive() } as NostrConnectEvent
            assertEquals("pair", (connectEvent.decryptMessage(externalSigner) as BunkerResponse).id)

            repeat(15) { index ->
                deliver(BunkerRequestPing(id = "ping-$index"))
            }
            val pingIds = mutableSetOf<String>()
            withTimeout(10_000) {
                while (pingIds.size < 15) {
                    val event = client.published.receive() as NostrConnectEvent
                    val response = event.decryptMessage(externalSigner) as BunkerResponse
                    pingIds += response.id
                }
            }
            assertEquals((0 until 15).map { "ping-$it" }.toSet(), pingIds)
        } finally {
            manager.stopAll()
            scope.cancel()
        }
    }

    @Test
    fun `logout and revoke all immediately restore Quartz unpaired intake limits`() = runBlocking {
        assertRevokedClientLosesPrivilegedIntake(logout = false)
        assertRevokedClientLosesPrivilegedIntake(logout = true)
    }

    private suspend fun assertRevokedClientLosesPrivilegedIntake(logout: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = LoopbackNostrClient()
        val frostRepository = object : FrostSigningRepository by FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY {
            override suspend fun canSign(chatRoomId: String): Boolean = true
        }
        val manager = GroupBunkerManager(
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            frostSigningRepository = frostRepository,
            activeUserPublicKeyProvider = { "a".repeat(64) },
            scope = scope,
            clientFactory = { client },
        )
        val roomId = "b".repeat(64)
        val relay = NormalizedRelayUrl("wss://relay.twentyone.ist")
        val externalSigner = NostrSignerInternal(KeyPair())

        try {
            val active = manager.startBunker(roomId, listOf(relay.url)).getOrThrow()
            withTimeout(10_000) { client.subscribed.await() }
            val parsed = checkNotNull(NostrConnectURI.parseBunker(active.bunkerUri))
            suspend fun deliver(request: com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest) {
                val envelope = NostrConnectEvent.create(request, active.transportPublicKey, externalSigner)
                client.deliver(envelope, relay)
            }

            deliver(BunkerRequestConnect(id = "pair", remoteKey = active.transportPublicKey, secret = parsed.secret))
            withTimeout(10_000) {
                manager.activeBunkers.first { it[roomId]?.pairedClientCount == 1 }
            }
            deliver(BunkerRequestPing(id = "warm-known-paired"))
            withTimeout(10_000) {
                while (true) {
                    val event = client.published.receive() as NostrConnectEvent
                    val response = event.decryptMessage(externalSigner) as BunkerResponse
                    if (response.id == "warm-known-paired") break
                }
            }
            if (logout) {
                deliver(BunkerRequestLogout(id = "logout"))
                withTimeout(10_000) {
                    manager.activeBunkers.first { it[roomId]?.pairedClientCount == 0 }
                }
                withTimeout(10_000) {
                    while (true) {
                        val event = client.published.receive() as NostrConnectEvent
                        val response = event.decryptMessage(externalSigner) as BunkerResponse
                        if (response.id == "logout") break
                    }
                }
            } else {
                manager.revokeAllClients(roomId)
                withTimeout(10_000) {
                    manager.activeBunkers.first { it[roomId]?.pairedClientCount == 0 }
                }
            }
            while (client.published.tryReceive().isSuccess) {
                // Drain any remaining prior responses before counting the adversarial burst.
            }

            val burst = (0 until 11).map { index ->
                NostrConnectEvent.create(
                    BunkerRequestConnect(
                        id = "bad-connect-$index",
                        remoteKey = active.transportPublicKey,
                        secret = "bad-secret-$index",
                    ),
                    active.transportPublicKey,
                    externalSigner,
                )
            }
            burst.forEach { client.deliver(it, relay) }
            val responseIds = mutableListOf<String>()
            // One overall deadline, never a quiet-period heuristic: every response or explicit drop
            // is accounted for, and a stale privileged cache would let all eleven arrive before it.
            withTimeoutOrNull(10_000) {
                while (responseIds.size < 11) {
                    val event = client.published.receive() as NostrConnectEvent
                    val response = event.decryptMessage(externalSigner) as BunkerResponse
                    if (response.id.startsWith("bad-connect-")) responseIds += response.id
                }
            }
            val dropped = 11 - responseIds.size
            assertTrue(responseIds.isNotEmpty(), "Some unpaired requests should be serviced")
            assertTrue(
                dropped >= 1,
                "Revoked author bypassed per-author intake: ${responseIds.size} responses, $dropped dropped (logout=$logout)",
            )
        } finally {
            manager.stopAll()
            scope.cancel()
        }
    }

    internal class LoopbackNostrClient : INostrClient by EmptyNostrClient() {
        val subscribed = CompletableDeferred<Unit>()
        val published = Channel<Event>(Channel.UNLIMITED)
        private val listeners = mutableMapOf<String, SubscriptionListener>()

        override fun subscribe(
            subId: String,
            filters: Map<NormalizedRelayUrl, List<Filter>>,
            listener: SubscriptionListener?,
        ) {
            if (listener != null) listeners[subId] = listener
            subscribed.complete(Unit)
        }

        override fun unsubscribe(subId: String) {
            listeners.remove(subId)
        }

        override fun publish(event: Event, relayList: Set<NormalizedRelayUrl>) {
            published.trySend(event)
        }

        suspend fun deliver(event: Event, relay: NormalizedRelayUrl) {
            listeners.values.toList().forEach { listener ->
                listener.onEvent(event, true, relay, null)
            }
        }
    }

    private class RecordingSocketListener : WebSocketListener {
        val opened = CompletableDeferred<Unit>()
        val openedTimes = Channel<Unit>(Channel.UNLIMITED)
        val failures = Channel<Throwable>(Channel.UNLIMITED)
        var failureCount = 0
        var closeCount = 0

        override fun onOpen(pingMillis: Int, compression: Boolean) {
            opened.complete(Unit)
            openedTimes.trySend(Unit)
        }

        override suspend fun onMessage(text: String) = Unit

        override fun onClosed(code: Int, reason: String) {
            closeCount++
        }

        override fun onFailure(t: Throwable, code: Int?, response: String?) {
            failureCount++
            failures.trySend(t)
        }
    }

    private class BlockedSocketSession : DefaultWebSocketSession {
        val firstWriteStarted = CompletableDeferred<Unit>()
        val writeGate = CompletableDeferred<Unit>()
        val closeEntered = CompletableDeferred<Unit>()
        var closeLatch: CountDownLatch? = null
        var writeError: Throwable? = null
        val written = Channel<String>(Channel.UNLIMITED)

        override val coroutineContext: CoroutineContext = SupervisorJob() + Dispatchers.IO
        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE
        override var pingIntervalMillis: Long = 0L
        override var timeoutMillis: Long = Long.MAX_VALUE
        override val incoming: ReceiveChannel<Frame> = Channel()
        override val outgoing: SendChannel<Frame> = Channel()
        override val extensions: List<WebSocketExtension<*>> = emptyList()
        override val closeReason: Deferred<CloseReason?> = CompletableDeferred()

        @OptIn(io.ktor.utils.io.InternalAPI::class)
        override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit

        override suspend fun send(frame: Frame) {
            when (frame) {
                is Frame.Text -> {
                    written.trySend(frame.readText())
                    firstWriteStarted.complete(Unit)
                    writeError?.let { throw it }
                    writeGate.await()
                }
                is Frame.Close -> {
                    closeEntered.complete(Unit)
                    closeLatch?.await()
                }
                else -> Unit
            }
        }

        override suspend fun flush() = Unit

        @Suppress("OVERRIDE_DEPRECATION")
        override fun terminate() {
            coroutineContext[Job]?.cancel()
        }
    }
}
