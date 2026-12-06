package mobi.giza.compose.network

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.utils.TimeUtils
import io.ktor.client.HttpClient
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.Frame
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.exceptions.NetworkException
import mobi.giza.compose.identity.remote.KtorWebsocketBuilder
import mobi.giza.compose.managers.GroupInboxPublisher
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.sockets.MAX_WEBSOCKET_INCOMING_QUEUE
import mobi.giza.compose.network.sockets.MAX_WEBSOCKET_OUTGOING_QUEUE
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.NostrSocketClientImpl
import mobi.giza.compose.network.sockets.RelayInboundByteBudget
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.network.sockets.configureSocketsWebSockets
import mobi.giza.compose.network.sockets.defaultSocketsHttpClient
import mobi.giza.compose.nostr.RelayUrlSecurity
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.CachingImportRepository

@OptIn(ExperimentalCoroutinesApi::class)
class AppRelaySecurityJvmTest {

    @AfterTest
    fun resetOverrides() {
        RelayUrlSecurity.allowLoopbackCleartextOverride = null
    }

    private fun zlibCompress(bytes: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    @Test
    fun `M8 - binary frames are dropped when compression is not negotiated`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay.example.com",
            httpClient = HttpClient(),
            incomingCompressionEnabled = false,
            inboundDispatchContext = testDispatcher,
        )
        val received = mutableListOf<NostrIncomingMessage>()
        val job = launch(testDispatcher) {
            socket.incomingMessages.collect { received += it }
        }
        try {
            val compressed = zlibCompress("""["NOTICE","should-be-dropped"]""".encodeToByteArray())
            assertTrue(socket.handleIncomingFrame(Frame.Binary(fin = true, data = compressed)))
            assertTrue(received.isEmpty(), "unnegotiated binary frame must be ignored")
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `M8 - valid compressed binary frame is accepted when negotiated, while zlib bomb and oversized text frame are rejected`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay.example.com",
            httpClient = HttpClient(),
            incomingCompressionEnabled = true,
            inboundDispatchContext = testDispatcher,
        )
        val received = mutableListOf<NostrIncomingMessage>()
        val job = launch(testDispatcher) {
            socket.incomingMessages.collect { received += it }
        }
        try {
            // 1. Valid compressed NOTICE frame is accepted.
            val validCompressed = zlibCompress("""["NOTICE","hello-compressed"]""".encodeToByteArray())
            assertTrue(socket.handleIncomingFrame(Frame.Binary(fin = true, data = validCompressed)))
            assertEquals(1, received.size)
            assertEquals("hello-compressed", (received.single() as NostrIncomingMessage.NoticeMessage).message)

            // 2. Zlib bomb expanding past MAX_DECOMPRESSED_BYTES (5 MiB > 4 MiB) is rejected cleanly.
            val bombBytes = zlibCompress(ByteArray(5 * 1024 * 1024) { 'a'.code.toByte() })
            assertTrue(bombBytes.size < 32_768, "compressed bomb should be small on the wire")
            assertFailsWith<IllegalStateException> {
                socket.decompressMessage(bombBytes)
            }
            assertTrue(socket.handleIncomingFrame(Frame.Binary(fin = true, data = bombBytes)))
            assertEquals(1, received.size, "zlib bomb must not emit any incoming message")

            // 3. Oversized Text frame (> MAX_FRAME_BYTES) is dropped before parsing.
            val oversizedText = "x".repeat(NostrSocketClientImpl.MAX_FRAME_BYTES.toInt() + 1024)
            assertTrue(socket.handleIncomingFrame(Frame.Text(oversizedText)))
            assertEquals(1, received.size, "oversized text frame must be dropped")
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `M9 - relay URL policy requires wss outside explicit loopback-only dev mode`() {
        // Default (production): wss:// and https:// (upgraded) allowed; all ws:// and http:// rejected.
        assertEquals("wss://relay.example.com/", RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("wss://relay.example.com/", allowLoopbackCleartext = false)?.url)
        assertEquals("wss://relay.example.com/", RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("https://relay.example.com", allowLoopbackCleartext = false)?.url)
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("http://relay.example.com", allowLoopbackCleartext = false))
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://relay.example.com", allowLoopbackCleartext = false))
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1:7777", allowLoopbackCleartext = false))
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://localhost:7777", allowLoopbackCleartext = false))

        // Explicit loopback-only dev mode: strict loopback ws:// allowed; LAN, link-local,
        // CGNAT, IPv6 ULA, .local/.lan, single-label, remote ws://, and http:// remain rejected.
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1:7777", allowLoopbackCleartext = true))
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://127.255.0.1:7777", allowLoopbackCleartext = true))
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://localhost:7777", allowLoopbackCleartext = true))
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://[::1]:7777", allowLoopbackCleartext = true))
        val nonLoopbackCleartext = listOf(
            "ws://relay.example.com",
            "http://127.0.0.1:7777",
            "ws://192.168.1.10:7777",
            "ws://10.0.0.5:7777",
            "ws://172.16.0.1:7777",
            "ws://169.254.169.254:7777",
            "ws://100.64.0.1:7777",
            "ws://0.0.0.0:7777",
            "ws://[fc00::1]:7777",
            "ws://[fe80::1]:7777",
            "ws://relay.local:7777",
            "ws://relay.lan:7777",
            "ws://intranet:7777",
            "ws://localhost.evil.com:7777",
            "ws://127.0.0.1.evil.com:7777",
            "wss://user:pass@relay.example.com",
        )
        for (url in nonLoopbackCleartext) {
            assertNull(
                RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(url, allowLoopbackCleartext = true),
                "Expected non-loopback or credentialed URL to be rejected: $url",
            )
        }

        // DM relay override parsing filters out cleartext remote relays.
        val parsedProd = Relays.parseDmRelayOverrides(
            "wss://relay.twentyone.ist, ws://evil.example.com, ws://127.0.0.1:7777",
            allowLoopbackCleartext = false,
        )
        assertEquals(listOf("wss://relay.twentyone.ist/"), parsedProd.map { it.url })

        val parsedDev = Relays.parseDmRelayOverrides(
            "wss://relay.twentyone.ist, ws://evil.example.com, ws://127.0.0.1:7777",
            allowLoopbackCleartext = true,
        )
        assertEquals(listOf("wss://relay.twentyone.ist/", "ws://127.0.0.1:7777/"), parsedDev.map { it.url })
    }

    @Test
    fun `M9 - NostrSocketClientImpl does not rewrite http to ws and rejects cleartext ws connections`() = runTest {
        RelayUrlSecurity.allowLoopbackCleartextOverride = false

        val httpSocket = NostrSocketClientImpl(
            wssUrl = "http://relay.example.com",
            httpClient = HttpClient(),
        )
        assertFalse(httpSocket.socketUrl.startsWith("ws://"), "http:// must never be rewritten to ws://")
        assertFailsWith<NetworkException> {
            httpSocket.ensureSocketConnectionOrThrow()
        }

        val wsSocket = NostrSocketClientImpl(
            wssUrl = "ws://relay.example.com",
            httpClient = HttpClient(),
        )
        assertFailsWith<NetworkException> {
            wsSocket.ensureSocketConnectionOrThrow()
        }
    }

    @Test
    fun `M8 - Ktor WebSockets config bounds incoming and outgoing frame channels`() {
        val config = WebSockets.Config().apply { configureSocketsWebSockets(this) }
        assertEquals(NostrSocketClientImpl.MAX_FRAME_BYTES, config.maxFrameSize)

        val defaultWs = defaultSocketsHttpClient.plugin(WebSockets)
        assertEquals(NostrSocketClientImpl.MAX_FRAME_BYTES, defaultWs.maxFrameSize)
        assertEquals(MAX_WEBSOCKET_INCOMING_QUEUE, defaultWs.channelsConfig.incoming.capacity)
        assertEquals(ChannelOverflow.SUSPEND, defaultWs.channelsConfig.incoming.onOverflow)
        assertTrue(defaultWs.channelsConfig.incoming.capacity != Channel.UNLIMITED)
        assertEquals(MAX_WEBSOCKET_OUTGOING_QUEUE, defaultWs.channelsConfig.outgoing.capacity)
        assertEquals(ChannelOverflow.SUSPEND, defaultWs.channelsConfig.outgoing.onOverflow)

        val nip46Ws = KtorWebsocketBuilder.defaultRemoteSignerHttpClient.plugin(WebSockets)
        assertEquals(KtorWebsocketBuilder.MAX_INCOMING_QUEUE, nip46Ws.channelsConfig.incoming.capacity)
        assertEquals(ChannelOverflow.SUSPEND, nip46Ws.channelsConfig.incoming.onOverflow)
        assertTrue(nip46Ws.channelsConfig.incoming.capacity != Channel.UNLIMITED)
    }

    @Test
    fun `M9 - GroupInboxPublisher fails closed instead of broadcasting when all recipient relays are disallowed`(): Unit = runBlocking {
        RelayUrlSecurity.allowLoopbackCleartextOverride = false
        val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        try {
            val signer = NostrSignerInternal(KeyPair())
            val wrap = signer.sign(EventTemplate<Event>(TimeUtils.now(), 1059, emptyArray(), "private-wrap"))
            var publishInvocations = 0
            val transport = object : EventPublishTransport {
                override suspend fun publishEvent(
                    nostrEvent: NostrEvent,
                    relays: Set<RelayDTO>,
                ): Flow<NostrPublishResult> {
                    publishInvocations += 1
                    return emptyFlow()
                }
            }
            val publisher = GroupInboxPublisher(
                repository = DatabaseGroupInboxRepository(db, CoroutineScope(Dispatchers.Default)),
                transport = transport,
            )
            val privateOwed = GroupInboxPublication(
                eventId = wrap.id,
                chatRoomId = "room-1",
                kind = wrap.kind,
                eventJson = wrap.toJson(),
                relays = "ws://evil-cleartext.example, http://insecure.example",
                signingSessionId = null,
                recipientPublicKey = "b".repeat(64),
            )
            assertFalse(publisher.publish(privateOwed))
            assertEquals(
                0,
                publishInvocations,
                "Empty filtered relay set must fail closed and never invoke transport.publishEvent (which broadcasts to all sockets)",
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `R10 - aggregate inbound byte budget enforces per-relay and global ceilings and releases on drain or cancel`() = runTest {
        // Each NOTICE payload below is 200 UTF-16 chars => 400 accounted bytes.
        val noticePayload = """["NOTICE","${"a".repeat(187)}"]"""
        assertEquals(200, noticePayload.length)
        val perMessageBytes = 400L

        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 800L, // fits 2 messages per relay
            maxGlobalBytes = 1200L,  // fits 3 messages across all relays combined
        )
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val relayA = NostrSocketClientImpl(
            wssUrl = "wss://relay-a.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = testDispatcher,
        )
        val relayB = NostrSocketClientImpl(
            wssUrl = "wss://relay-b.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = testDispatcher,
        )

        val releaseFirstA = CompletableDeferred<Unit>()
        val releaseFirstB = CompletableDeferred<Unit>()
        val receivedA = mutableListOf<NostrIncomingMessage>()
        val receivedB = mutableListOf<NostrIncomingMessage>()

        val collectorA = launch(UnconfinedTestDispatcher(testScheduler)) {
            relayA.incomingMessages.collect { msg ->
                receivedA += msg
                if (receivedA.size == 1) releaseFirstA.await()
            }
        }
        val collectorB = launch(UnconfinedTestDispatcher(testScheduler)) {
            relayB.incomingMessages.collect { msg ->
                receivedB += msg
                if (receivedB.size == 1) releaseFirstB.await()
            }
        }

        try {
            // 1. First message on Relay A is handed straight into the rendezvous collector (now paused on msg 1);
            //    messages 2 and 3 fill Relay A's 800 B inbound buffer (msg 2 mid-emit + msg 3 queued).
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(1, receivedA.size)
            assertEquals(0L, budget.currentRelayBytes(relayA.budgetRelayKey))
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(2 * perMessageBytes, budget.currentRelayBytes(relayA.budgetRelayKey))
            assertEquals(2 * perMessageBytes, budget.currentGlobalBytes())

            // 2. Fourth message on Relay A exceeds per-relay ceiling (1200 > 800) and suspends.
            val blockedA = launch(UnconfinedTestDispatcher(testScheduler)) {
                relayA.handleIncomingFrame(Frame.Text(noticePayload))
            }
            yield()
            assertFalse(blockedA.isCompleted, "Relay A must suspend once its per-relay byte ceiling is reached")
            assertEquals(800L, budget.currentRelayBytes(relayA.budgetRelayKey))

            // 3. Relay B is NOT starved by Relay A: msg 1 hands off to collectorB (now paused), and
            //    msg 2 fills the remaining global headroom (800 + 400 == 1200 B global ceiling).
            assertTrue(relayB.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(1, receivedB.size)
            assertTrue(relayB.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(perMessageBytes, budget.currentRelayBytes(relayB.budgetRelayKey))
            assertEquals(1200L, budget.currentGlobalBytes())

            // 4. Third message on Relay B fits per-relay (800 <= 800) but exceeds global ceiling (1600 > 1200) -> suspends.
            val blockedB = launch(UnconfinedTestDispatcher(testScheduler)) {
                relayB.handleIncomingFrame(Frame.Text(noticePayload))
            }
            yield()
            assertFalse(blockedB.isCompleted, "Relay B must suspend once global aggregate byte ceiling is reached")
            assertEquals(1200L, budget.currentGlobalBytes())

            // 5. Releasing Relay A's collector drains Relay A and unblocks both Relay A and Relay B.
            releaseFirstA.complete(Unit)
            blockedA.join()
            blockedB.join()
            assertEquals(4, receivedA.size)
            assertEquals(0L, budget.currentRelayBytes(relayA.budgetRelayKey))

            // 6. Cancelling Relay B's stuck collector immediately releases all remaining global bytes.
            collectorB.cancel()
            collectorB.join()
            assertEquals(0L, budget.currentRelayBytes(relayB.budgetRelayKey))
            assertEquals(0L, budget.currentGlobalBytes())

            // 7. A single message larger than maxPerRelayBytes is dropped cleanly without deadlocking.
            val oversizedForBudget = """["NOTICE","${"z".repeat(600)}"]"""
            assertTrue(relayA.handleIncomingFrame(Frame.Text(oversizedForBudget)))
            assertEquals(4, receivedA.size, "Single message exceeding per-relay budget must be dropped")
            assertEquals(0L, budget.currentGlobalBytes())
        } finally {
            collectorA.cancel()
            collectorB.cancel()
        }
    }

    @Test
    fun `R10 - NostrSocketClientImpl preserves native SharedFlow onSubscription and completes RelayPool publishEvent`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val realSocket = NostrSocketClientImpl(
            wssUrl = "wss://relay.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = RelayInboundByteBudget(),
            inboundDispatchContext = testDispatcher,
        )

        // 1. Direct SharedFlow.onSubscription check on real NostrSocketClientImpl.incomingMessages.
        val subscribed = CompletableDeferred<Unit>()
        val probeJob = launch(testDispatcher) {
            realSocket.incomingMessages
                .onSubscription { subscribed.complete(Unit) }
                .collect { }
        }
        try {
            withTimeout(1_000) { subscribed.await() }
        } finally {
            probeJob.cancel()
        }

        // 2. End-to-end RelayPool.publishEvent backed by real NostrSocketClientImpl.incomingMessages.
        val relayUrl = "wss://relay.example.com"
        val sentEventIds = mutableListOf<String>()
        val bridgedSocket = object : NostrSocketClient by realSocket {
            override suspend fun ensureSocketConnectionOrThrow() = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) {
                val id = signedEvent["id"]!!.jsonPrimitive.content
                sentEventIds += id
                realSocket.handleIncomingFrame(Frame.Text("""["OK","$id",true,""]"""))
            }
        }
        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = bridgedSocket
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(testDispatcher),
        )
        try {
            val eventId = "ab".repeat(32)
            val nostrEvent = NostrEvent(
                id = eventId,
                pubKey = "cd".repeat(32),
                kind = 1,
                tags = emptyArray(),
                content = "publish-through-real-socket",
                sig = "ef".repeat(64),
            )
            val result = withTimeout(2_000) {
                pool.publishEvent(
                    nostrEvent = nostrEvent,
                    relays = setOf(RelayDTO(url = relayUrl, read = true, write = true)),
                ).first()
            }
            assertEquals(listOf(eventId), sentEventIds, "RelayPool.publishEvent must invoke sendEVENT after onSubscription fires")
            assertEquals(null, result.error)
            val ok = result.result as? NostrIncomingMessage.OkMessage
            assertTrue(ok != null && ok.success && ok.eventId == eventId)
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `R10 - cancellation after budget acquire and concurrent close never leak global inbound bytes`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val noticePayload = """["NOTICE","${"a".repeat(187)}"]"""
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 800L,
            maxGlobalBytes = 800L,
        )
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay-cancel.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = testDispatcher,
        )

        val releaseCollector = CompletableDeferred<Unit>()
        val collector = launch(testDispatcher) {
            socket.incomingMessages.collect {
                releaseCollector.await()
            }
        }
        try {
            // 1. Deterministic cancellation right after acquire() and before queuing must release the lease.
            socket.afterBudgetAcquireForTest = {
                throw CancellationException("simulated cancellation after acquire")
            }
            assertFailsWith<CancellationException> {
                socket.handleIncomingFrame(Frame.Text(noticePayload))
            }
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey), "Cancelled acquire must not leak per-relay bytes")
            assertEquals(0L, budget.currentGlobalBytes(), "Cancelled acquire must not leak global bytes")

            // 2. Concurrent close() while msg 1 is paused in collector, msg 2 is mid-emit, and msg 3 is queued must release all leases.
            socket.afterBudgetAcquireForTest = null
            assertTrue(socket.handleIncomingFrame(Frame.Text(noticePayload)))
            assertTrue(socket.handleIncomingFrame(Frame.Text(noticePayload)))
            assertTrue(socket.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(800L, budget.currentGlobalBytes())

            socket.close()
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey), "close() must release all queued and in-flight per-relay bytes")
            assertEquals(0L, budget.currentGlobalBytes(), "close() must release all global bytes")
        } finally {
            releaseCollector.complete(Unit)
            collector.cancel()
        }
    }

    @Test
    fun `R10 - gated close and immediate reopen fences stale dispatcher cleanup from draining replacement queue`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 4096L,
            maxGlobalBytes = 4096L,
        )
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay-reopen.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = testDispatcher,
        )

        val pauseFirstMessage = CompletableDeferred<Unit>()
        val pauseReopenedMessage = CompletableDeferred<Unit>()
        val staleFinallyEntered = CompletableDeferred<Unit>()
        val allowStaleFinally = CompletableDeferred<Unit>()
        val received = mutableListOf<String>()

        socket.beforeDispatcherFinallyCleanupForTest = { _ ->
            if (!staleFinallyEntered.isCompleted) {
                staleFinallyEntered.complete(Unit)
                allowStaleFinally.await()
            }
        }

        val collector = launch(testDispatcher) {
            socket.incomingMessages.collect { msg ->
                val text = (msg as NostrIncomingMessage.NoticeMessage).message.orEmpty()
                received.add(text)
                when (text) {
                    "gen1-first" -> pauseFirstMessage.await()
                    "gen2-first" -> pauseReopenedMessage.await()
                }
            }
        }
        try {
            // 1. Start generation 1 with one message paused in collector and one mid-emit in dispatcher.
            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","gen1-first"]""")))
            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","gen1-mid-emit"]""")))

            // 2. Start close() concurrently: it cancels gen 1's dispatcher, which suspends inside its finally hook.
            val closeJob = launch(testDispatcher) { socket.close() }
            withTimeout(1_000) { staleFinallyEntered.await() }
            assertFalse(closeJob.isCompleted, "close() must join the cancelled dispatcher via cancelAndJoin()")

            // 3. Reopen immediately while gen 1's stale finally is still pending, and queue replacement frames.
            socket.reopenForTest()
            pauseFirstMessage.complete(Unit)
            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","gen2-first"]""")))
            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","gen2-second"]""")))
            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","gen2-third"]""")))

            // 4. Release gen 1's stale finally cleanup: generation fence must NOT drain gen 2's pending queue.
            allowStaleFinally.complete(Unit)
            closeJob.join()

            // 5. Unblock gen 2's collector and verify every replacement frame is delivered in order with 0 leaked bytes.
            pauseReopenedMessage.complete(Unit)
            assertEquals(
                listOf("gen1-first", "gen2-first", "gen2-second", "gen2-third"),
                received,
                "Stale cancelled dispatcher cleanup must not drain or break replacement generation",
            )
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey))
            assertEquals(0L, budget.currentGlobalBytes())
        } finally {
            pauseFirstMessage.complete(Unit)
            pauseReopenedMessage.complete(Unit)
            allowStaleFinally.complete(Unit)
            collector.cancel()
        }
    }

    @Test
    fun `R10 - LAZY dispatcher registration closes unregistered window and connectionEpoch drops stale pre-close frames`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 4096L,
            maxGlobalBytes = 4096L,
        )
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay-epoch.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = testDispatcher,
        )

        val received = mutableListOf<String>()
        val collector = launch(testDispatcher) {
            socket.incomingMessages.collect { msg ->
                received.add((msg as NostrIncomingMessage.NoticeMessage).message.orEmpty())
            }
        }
        try {
            // 1. Registration-gated close/reopen: pause AFTER LAZY dispatcher is registered under queueMutex
            //    and BEFORE job.start(); close() must still cancel it and release the queued lease.
            val beforeStartReached = CompletableDeferred<Unit>()
            val allowStart = CompletableDeferred<Unit>()
            socket.beforeDispatcherStartForTest = { _ ->
                if (!beforeStartReached.isCompleted) {
                    beforeStartReached.complete(Unit)
                    allowStart.await()
                }
            }

            val gatedFrameJob = launch(testDispatcher) {
                socket.handleIncomingFrame(Frame.Text("""["NOTICE","pre-close-lazy"]"""))
            }
            withTimeout(1_000) { beforeStartReached.await() }
            assertTrue(budget.currentGlobalBytes() > 0L, "Lease should be held while queued before start()")

            socket.close()
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey), "close() must drain and release queued pre-start lease")
            assertEquals(0L, budget.currentGlobalBytes())

            // Reopen and unblock the old pre-start hook: old cancelled LAZY job.start() must be a no-op.
            socket.beforeDispatcherStartForTest = null
            socket.reopenForTest()
            allowStart.complete(Unit)
            gatedFrameJob.join()
            assertTrue(received.isEmpty(), "Cancelled LAZY dispatcher must not deliver pre-close frame")

            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","post-reopen-ok"]""")))
            assertEquals(listOf("post-reopen-ok"), received)
            assertEquals(0L, budget.currentGlobalBytes())

            // 2. Stale-receiver epoch fence: an old receiver past acquire() when close() + reopen run
            //    must drop its pre-close frame and release its lease rather than enqueueing onto the new epoch.
            val staleEpoch = socket.currentConnectionEpochForTest()
            val staleAcquired = CompletableDeferred<Unit>()
            val releaseStale = CompletableDeferred<Unit>()
            socket.afterBudgetAcquireForTest = {
                if (!staleAcquired.isCompleted) {
                    staleAcquired.complete(Unit)
                    releaseStale.await()
                }
            }

            val staleReceiverJob = launch(testDispatcher) {
                socket.handleIncomingFrame(Frame.Text("""["NOTICE","stale-epoch-frame"]"""), frameEpoch = staleEpoch)
            }
            withTimeout(1_000) { staleAcquired.await() }

            // Close and immediately reopen while the stale receiver is still holding its acquired lease.
            socket.close()
            socket.afterBudgetAcquireForTest = null
            socket.reopenForTest()

            releaseStale.complete(Unit)
            staleReceiverJob.join()
            assertEquals(listOf("post-reopen-ok"), received, "Stale-epoch frame must never enqueue onto reopened socket")
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey), "Dropped stale-epoch lease must be released")
            assertEquals(0L, budget.currentGlobalBytes())

            assertTrue(socket.handleIncomingFrame(Frame.Text("""["NOTICE","new-epoch-frame"]""")))
            assertEquals(listOf("post-reopen-ok", "new-epoch-frame"), received)
            assertEquals(0L, budget.currentGlobalBytes())
        } finally {
            collector.cancel()
        }
    }
}
