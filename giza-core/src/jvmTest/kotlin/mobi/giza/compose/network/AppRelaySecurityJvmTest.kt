package mobi.giza.compose.network

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.CloseCmd
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip77Negentropy.NegCloseCmd
import com.vitorpamplona.quartz.utils.TimeUtils
import io.ktor.client.HttpClient
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.isActive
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
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.exceptions.NetworkException
import mobi.giza.compose.identity.remote.KtorWebsocketBuilder
import mobi.giza.compose.managers.GroupInboxPublisher
import mobi.giza.compose.managers.LiveSubscriptionManager
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.LiveSubscriptionTransport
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
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository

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
    fun `resolveDefaultDmRelays always includes ephemeral unless strictly loopback-only`() {
        assertEquals(
            listOf("wss://ephemeral.mantra.press/"),
            Relays.resolveDefaultDmRelays(emptyList()).map { it.url },
        )

        val publicOverride = Relays.parseDmRelayOverrides("wss://relay.twentyone.ist", allowLoopbackCleartext = false)
        assertEquals(
            listOf("wss://relay.twentyone.ist/", "wss://ephemeral.mantra.press/"),
            Relays.resolveDefaultDmRelays(publicOverride).map { it.url },
        )

        val alreadyIncluded = Relays.parseDmRelayOverrides(
            "wss://ephemeral.mantra.press, wss://relay.twentyone.ist",
            allowLoopbackCleartext = false,
        )
        assertEquals(
            listOf("wss://ephemeral.mantra.press/", "wss://relay.twentyone.ist/"),
            Relays.resolveDefaultDmRelays(alreadyIncluded).map { it.url },
        )

        val mixedPublicAndLoopback = Relays.parseDmRelayOverrides(
            "wss://relay.twentyone.ist, ws://127.0.0.1:7777",
            allowLoopbackCleartext = true,
        )
        assertEquals(
            listOf("wss://relay.twentyone.ist/", "ws://127.0.0.1:7777/", "wss://ephemeral.mantra.press/"),
            Relays.resolveDefaultDmRelays(mixedPublicAndLoopback).map { it.url },
        )

        val loopbackOnly = Relays.parseDmRelayOverrides("ws://127.0.0.1:7777", allowLoopbackCleartext = true)
        assertEquals(
            listOf("ws://127.0.0.1:7777/"),
            Relays.resolveDefaultDmRelays(loopbackOnly).map { it.url },
        )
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

    private class FakeWebSocketSession : WebSocketSession {
        private val job = Job()
        override val coroutineContext: CoroutineContext = job + Dispatchers.Unconfined
        val incomingChannel = Channel<Frame>(Channel.UNLIMITED)
        override val incoming: ReceiveChannel<Frame> = incomingChannel
        val outgoingChannel = Channel<Frame>(Channel.UNLIMITED)
        override val outgoing: SendChannel<Frame> = outgoingChannel
        override val extensions: List<WebSocketExtension<*>> = emptyList()
        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE

        @Volatile
        var closed: Boolean = false
            private set

        override suspend fun flush() {
            while (true) {
                val frame = outgoingChannel.tryReceive().getOrNull() ?: break
                if (frame is Frame.Close) {
                    closed = true
                    job.cancel()
                    incomingChannel.close()
                }
            }
        }

        @Deprecated(
            "Use cancel() instead.",
            ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
            level = DeprecationLevel.ERROR,
        )
        override fun terminate() {
            closed = true
            job.cancel()
            incomingChannel.close()
            outgoingChannel.close()
        }
    }

    @Test
    fun `R10 - gated close during receiver join blocks already-entered reconnect from installing a leaked replacement session`(): Unit = runBlocking {
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 4096L,
            maxGlobalBytes = 4096L,
        )
        val openedSessions = mutableListOf<FakeWebSocketSession>()
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay-reconnect-race.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = Dispatchers.Default,
        ).apply {
            autoReconnect = true
            reconnectDelayOverrideForTest = Duration.ZERO
            sessionOpenerForTest = {
                FakeWebSocketSession().also { openedSessions += it }
            }
        }

        val received = mutableListOf<String>()
        val collectorSubscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.Default) {
            socket.incomingMessages
                .onSubscription { collectorSubscribed.complete(Unit) }
                .collect { msg ->
                    synchronized(received) {
                        received.add((msg as NostrIncomingMessage.NoticeMessage).message.orEmpty())
                    }
                }
        }
        val allowReceiverExit = CompletableDeferred<Unit>()
        val allowReconnectLoopProceed = CompletableDeferred<Unit>()
        try {
            withTimeout(5_000) { collectorSubscribed.await() }

            // 1. Open session 1 and pause its real receiver inside NonCancellable beforeDispatcherStartForTest.
            socket.ensureSocketConnectionOrThrow()
            assertEquals(1, openedSessions.size)
            val session1 = openedSessions[0]

            val receiverPaused = CompletableDeferred<Unit>()
            socket.beforeDispatcherStartForTest = { _ ->
                if (!receiverPaused.isCompleted) {
                    receiverPaused.complete(Unit)
                    allowReceiverExit.await()
                }
            }
            val closeAtReceiverJoin = CompletableDeferred<Unit>()
            socket.beforeReceiverJoinForTest = {
                if (!closeAtReceiverJoin.isCompleted) {
                    closeAtReceiverJoin.complete(Unit)
                }
            }

            session1.incomingChannel.send(Frame.Text("""["NOTICE","pre-close-session1"]"""))
            withTimeout(5_000) { receiverPaused.await() }

            // 2. Start close(): it atomically clears session 1 + queue and suspends at receiverJob.join().
            val closeJob = launch(Dispatchers.Default) { socket.close() }
            withTimeout(5_000) { closeAtReceiverJoin.await() }
            assertFalse(closeJob.isCompleted, "close() must wait for old receiver to exit")
            assertFalse(socket.isSessionActiveForTest())
            assertTrue(socket.isClosedByClientForTest())

            // 3. While close() is suspended joining session 1's receiver, an already-entered reconnect
            //    attempt (past the pre-lock check) tries to connect. It must serialize behind close()
            //    and abort without clearing closedByClient or opening a replacement session.
            val reconnectAttempt = async(Dispatchers.Default) { socket.attemptReconnectForTest() }
            delay(50)
            assertFalse(reconnectAttempt.isCompleted, "Reconnect must block behind close() lifecycle fence")
            assertEquals(1, openedSessions.size, "Reconnect must not open a replacement session during receiver join")

            allowReceiverExit.complete(Unit)
            withTimeout(5_000) { closeJob.join() }
            val reconnectConnected = withTimeout(5_000) { reconnectAttempt.await() }

            assertFalse(reconnectConnected, "Already-entered reconnect must abort after close() completes")
            assertEquals(1, openedSessions.size, "close() must not return with a replacement session connected")
            assertTrue(session1.closed, "Original session must be closed")
            assertFalse(socket.isSessionActiveForTest(), "Socket must remain disconnected after close()")
            assertTrue(socket.isClosedByClientForTest(), "closedByClient must remain true after aborted reconnect")
            assertTrue(synchronized(received) { received.isEmpty() }, "Pre-close frame must not be delivered")
            assertEquals(0L, budget.currentGlobalBytes())

            // 4. Also verify a real scheduleReconnect() coroutine paused past its pre-lock check cannot
            //    reopen the socket after close().
            socket.beforeDispatcherStartForTest = null
            socket.beforeReceiverJoinForTest = null
            val reconnectPaused = CompletableDeferred<Unit>()
            socket.beforeReconnectAttemptForTest = {
                if (!reconnectPaused.isCompleted) {
                    reconnectPaused.complete(Unit)
                    allowReconnectLoopProceed.await()
                }
            }
            socket.ensureSocketConnectionOrThrow()
            assertEquals(2, openedSessions.size)
            val session2 = openedSessions[1]
            // Drop session 2 from the relay side to trigger onSessionLost -> scheduleReconnect().
            session2.incomingChannel.close()
            withTimeout(5_000) { reconnectPaused.await() }

            // Close while the real reconnect coroutine is paused past `if (!autoReconnect || closedByClient)`.
            socket.close()
            allowReconnectLoopProceed.complete(Unit)
            delay(50)

            assertEquals(2, openedSessions.size, "Cancelled/fenced scheduleReconnect() must not open session 3")
            assertFalse(socket.isSessionActiveForTest())
            assertTrue(socket.isClosedByClientForTest())
            assertEquals(0L, budget.currentGlobalBytes())
        } finally {
            allowReceiverExit.complete(Unit)
            allowReconnectLoopProceed.complete(Unit)
            socket.beforeDispatcherStartForTest = null
            socket.beforeReceiverJoinForTest = null
            socket.beforeReconnectAttemptForTest = null
            socket.close()
            collector.cancel()
        }
    }

    @Test
    fun `R10 - gated close during receiver join serializes concurrent reopen so replacement frames are not drained or dropped`(): Unit = runBlocking {
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 4096L,
            maxGlobalBytes = 4096L,
        )
        val openedSessions = mutableListOf<FakeWebSocketSession>()
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay-reopen-race.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = Dispatchers.Default,
        ).apply {
            sessionOpenerForTest = {
                FakeWebSocketSession().also { openedSessions += it }
            }
        }

        val received = mutableListOf<String>()
        val allReplacementFramesDelivered = CompletableDeferred<Unit>()
        val collectorSubscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.Default) {
            socket.incomingMessages
                .onSubscription { collectorSubscribed.complete(Unit) }
                .collect { msg ->
                    val text = (msg as NostrIncomingMessage.NoticeMessage).message.orEmpty()
                    val count = synchronized(received) {
                        received.add(text)
                        received.size
                    }
                    if (count == 3) {
                        allReplacementFramesDelivered.complete(Unit)
                    }
                }
        }
        val allowReceiverExit = CompletableDeferred<Unit>()
        try {
            withTimeout(5_000) { collectorSubscribed.await() }

            // 1. Open session 1 and pause its real receiver inside NonCancellable beforeDispatcherStartForTest.
            socket.ensureSocketConnectionOrThrow()
            assertEquals(1, openedSessions.size)
            val session1 = openedSessions[0]

            val receiverPaused = CompletableDeferred<Unit>()
            socket.beforeDispatcherStartForTest = { _ ->
                if (!receiverPaused.isCompleted) {
                    receiverPaused.complete(Unit)
                    allowReceiverExit.await()
                }
            }
            val closeAtReceiverJoin = CompletableDeferred<Unit>()
            socket.beforeReceiverJoinForTest = {
                if (!closeAtReceiverJoin.isCompleted) {
                    closeAtReceiverJoin.complete(Unit)
                }
            }

            session1.incomingChannel.send(Frame.Text("""["NOTICE","session1-pre-close"]"""))
            withTimeout(5_000) { receiverPaused.await() }

            // 2. Start close() and wait until it reaches receiverJob.join() after draining session 1's queue.
            val closeJob = launch(Dispatchers.Default) { socket.close() }
            withTimeout(5_000) { closeAtReceiverJoin.await() }
            assertEquals(0L, budget.currentGlobalBytes(), "close() must atomically drain pre-close queue before joining receiver")
            assertFalse(closeJob.isCompleted)

            // 3. Concurrently reopen while close() is joining session 1's receiver.
            //    Reopen must serialize behind close()'s full fence so close() cannot drain session 2's
            //    frames or cancel session 2's dispatcher.
            val reopenJob = launch(Dispatchers.Default) { socket.ensureSocketConnectionOrThrow() }
            delay(50)
            assertFalse(reopenJob.isCompleted, "Reopen must serialize behind close() teardown")
            assertEquals(1, openedSessions.size, "Replacement session must not open before close() finishes joining")

            // 4. Release session 1's receiver: close() finishes completely, then reopen opens session 2.
            socket.beforeDispatcherStartForTest = null
            socket.beforeReceiverJoinForTest = null
            allowReceiverExit.complete(Unit)

            withTimeout(5_000) { closeJob.join() }
            withTimeout(5_000) { reopenJob.join() }

            assertEquals(2, openedSessions.size, "Reopen must install session 2 after close() finishes")
            val session2 = openedSessions[1]
            assertTrue(session1.closed, "Session 1 must be closed")
            assertFalse(session2.closed, "Session 2 must remain open")
            assertTrue(socket.isSessionActiveForTest())
            assertFalse(socket.isClosedByClientForTest())

            // 5. Push ordered relay input onto session 2: every frame must be delivered in wire order.
            session2.incomingChannel.send(Frame.Text("""["NOTICE","session2-first"]"""))
            session2.incomingChannel.send(Frame.Text("""["NOTICE","session2-second"]"""))
            session2.incomingChannel.send(Frame.Text("""["NOTICE","session2-third"]"""))
            withTimeout(5_000) { allReplacementFramesDelivered.await() }

            assertEquals(
                listOf("session2-first", "session2-second", "session2-third"),
                synchronized(received) { received.toList() },
                "Replacement session frames must all arrive in order without being drained or cancelled by close()",
            )
            assertEquals(0L, budget.currentRelayBytes(socket.budgetRelayKey))
            assertEquals(0L, budget.currentGlobalBytes())
        } finally {
            allowReceiverExit.complete(Unit)
            socket.beforeDispatcherStartForTest = null
            socket.beforeReceiverJoinForTest = null
            socket.close()
            collector.cancel()
        }
    }

    @Test
    fun `M3 - inbound budget timeout prevents stalled relay from wedging other socket readers and cleans up waiters`() = runBlocking {
        val noticePayload = """["NOTICE","${"a".repeat(187)}"]"""
        val budget = RelayInboundByteBudget(
            maxPerRelayBytes = 800L,
            maxGlobalBytes = 800L,
        )
        val relayA = NostrSocketClientImpl(
            wssUrl = "wss://stalled-a.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = Dispatchers.Default,
            inboundBudgetAcquireTimeout = 50.milliseconds,
        )
        val relayB = NostrSocketClientImpl(
            wssUrl = "wss://healthy-b.example.com",
            httpClient = HttpClient(),
            inboundByteBudget = budget,
            inboundDispatchContext = Dispatchers.Default,
            inboundBudgetAcquireTimeout = 50.milliseconds,
        )

        val releaseA = CompletableDeferred<Unit>()
        val receivedA = mutableListOf<NostrIncomingMessage>()
        val receivedB = mutableListOf<NostrIncomingMessage>()
        val collectorA = launch(Dispatchers.Default) {
            relayA.incomingMessages.collect {
                synchronized(receivedA) { receivedA += it }
                releaseA.await()
            }
        }
        val collectorB = launch(Dispatchers.Default) {
            relayB.incomingMessages.collect {
                synchronized(receivedB) { receivedB += it }
            }
        }
        try {
            // Wait until both collectors are subscribed.
            delay(30)
            // Saturate global budget via relay A (msg 1 paused in collector, msg 2+3 consume 800/800 B).
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertTrue(relayA.handleIncomingFrame(Frame.Text(noticePayload)))
            assertEquals(800L, budget.currentGlobalBytes())

            // Relay B's reader MUST return promptly after its 50ms budget acquire timeout and return
            // `false` (signaling session teardown + reconnect/subscription replay instead of silently
            // dropping ordered events), without leaking any bytes (M3 / P1 #1).
            val keepReading = withTimeout(1_000) {
                relayB.handleIncomingFrame(Frame.Text(noticePayload))
            }
            assertFalse(keepReading, "Budget timeout must return false to recycle session and replay subscriptions")
            assertEquals(800L, budget.currentGlobalBytes())
            assertEquals(0L, budget.currentRelayBytes(relayB.budgetRelayKey))
            assertTrue(synchronized(receivedB) { receivedB.isEmpty() })

            // Verify Ktor incoming queue bound is tightened (<= 2 frames).
            assertTrue(MAX_WEBSOCKET_INCOMING_QUEUE <= 2, "Expected bounded Ktor incoming queue <= 2, got $MAX_WEBSOCKET_INCOMING_QUEUE")
        } finally {
            releaseA.complete(Unit)
            relayA.close()
            relayB.close()
            collectorA.cancel()
            collectorB.cancel()
        }
    }

    @Test
    fun `M3 - RelayPool enforces maxSocketClients via LRU idle eviction, protects pinned subscriptions, and skips closeQuery allocation`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val createdSockets = mutableListOf<String>()
        val closedSockets = mutableListOf<String>()

        class FakeBoundedSocket(override val socketUrl: String) : NostrSocketClient {
            override var autoReconnect: Boolean = false
            private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 16)
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
            override suspend fun ensureSocketConnectionOrThrow() = Unit
            override suspend fun close() { closedSockets += socketUrl }
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "count-1"
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        }

        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                createdSockets += wssUrl
                return FakeBoundedSocket(wssUrl)
            }
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(testDispatcher),
            maxSocketClients = 2,
        )
        try {
            // 1. closeQuery / closeNegentropySync on unknown relays must NOT allocate sockets.
            pool.closeQuery(CloseCmd(subId = "sub-x"), "wss://unknown-1.example.com")
            pool.closeNegentropySync(NegCloseCmd(subId = "neg-x"), "wss://unknown-2.example.com")
            assertTrue(createdSockets.isEmpty(), "closeQuery/closeNegentropySync must not create sockets for absent relays")

            // 2. Pin r1 with a retained live subscription, add idle r2, then add r3:
            //    r2 (idle LRU) must be evicted and closed; r1 (pinned) must survive.
            pool.openLiveSubscription(
                ReqCmd(subId = "live-1", filters = listOf(Filter(kinds = listOf(1)))),
                "wss://r1.example.com",
            )
            pool.addRelaysIfMissing(setOf(RelayDTO(url = "wss://r2.example.com", read = true, write = true)))
            assertEquals(2, pool.socketClients.size)

            pool.addRelaysIfMissing(setOf(RelayDTO(url = "wss://r3.example.com", read = true, write = true)))
            assertEquals(2, pool.socketClients.size)
            assertEquals(
                setOf("wss://r1.example.com", "wss://r3.example.com"),
                pool.socketClients.map { it.socketUrl }.toSet(),
            )
            assertTrue("wss://r2.example.com" in closedSockets, "Evicted LRU socket must be closed")

            // 3. Pin r3 as well so all 2 slots are pinned; adding r4 must refuse growth and
            //    publishEvent to r4 must emit an error result promptly instead of hanging.
            pool.openLiveSubscription(
                ReqCmd(subId = "live-3", filters = listOf(Filter(kinds = listOf(1)))),
                "wss://r3.example.com",
            )
            val event = NostrEvent(
                id = "11".repeat(32),
                pubKey = "22".repeat(32),
                kind = 1,
                tags = emptyArray(),
                content = "capacity-check",
                sig = "33".repeat(64),
            )
            val publishResult = pool.publishEvent(
                nostrEvent = event,
                relays = setOf(RelayDTO(url = "wss://r4.example.com", read = false, write = true)),
            ).first()
            assertEquals(2, pool.socketClients.size)
            assertTrue(publishResult.error is NetworkException)
            assertEquals("wss://r4.example.com", publishResult.relayUrl)
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `M3 - cold publishEvent resolves and pins sockets at collection time without reopening evicted clients`() = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        var nextId = 0
        val connectedInstanceIds = mutableListOf<Int>()
        val closedInstanceIds = mutableListOf<Int>()

        class TrackedSocket(
            val instanceId: Int,
            override val socketUrl: String,
        ) : NostrSocketClient {
            override var autoReconnect: Boolean = false
            private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 16)
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
            override suspend fun ensureSocketConnectionOrThrow() {
                connectedInstanceIds += instanceId
            }
            override suspend fun close() {
                closedInstanceIds += instanceId
            }
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "c"
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) {
                val id = signedEvent["id"]!!.jsonPrimitive.content
                _incoming.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
            }
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        }

        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = TrackedSocket(++nextId, wssUrl)
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(testDispatcher),
            maxSocketClients = 2,
        )
        try {
            val event = NostrEvent(
                id = "77".repeat(32),
                pubKey = "88".repeat(32),
                kind = 1,
                tags = emptyArray(),
                content = "atomic-pin-check",
                sig = "99".repeat(64),
            )
            // Pre-add r1 (instance 1) and obtain cold publish Flow BEFORE collecting.
            pool.addRelaysIfMissing(setOf(RelayDTO(url = "wss://r1.example.com", read = false, write = true)))
            val coldPublishFlow = pool.publishEvent(
                nostrEvent = event,
                relays = setOf(RelayDTO(url = "wss://r1.example.com", read = false, write = true)),
            )

            // Evict r1 (instance 1) before coldPublishFlow is collected by adding r2 and r3.
            pool.addRelaysIfMissing(
                setOf(
                    RelayDTO(url = "wss://r2.example.com", read = false, write = true),
                    RelayDTO(url = "wss://r3.example.com", read = false, write = true),
                )
            )
            assertTrue(1 in closedInstanceIds, "Instance 1 (r1) should have been evicted and closed")

            // Collecting coldPublishFlow MUST admit a fresh in-pool instance (not reopen closed instance 1)
            // while staying within maxSocketClients == 2.
            val result = coldPublishFlow.first()
            assertNull(result.error)
            assertFalse(1 in connectedInstanceIds, "Evicted zombie socket instance 1 must NEVER be reopened")
            assertEquals(2, pool.socketClients.size)
            assertTrue(pool.socketClients.any { it.socketUrl == "wss://r1.example.com" })
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `M12 - cancelling or timing out publishEvent collection immediately cancels underlying socket connect and OK wait`() = runBlocking {
        val connectEntered = CompletableDeferred<Unit>()
        val connectCancelled = CompletableDeferred<Unit>()
        var sendEventCalled = false

        val blockingConnectSocket = object : NostrSocketClient {
            override val socketUrl: String = "wss://slow-connect.example.com"
            override var autoReconnect: Boolean = false
            private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 4)
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
            override suspend fun ensureSocketConnectionOrThrow() {
                connectEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    connectCancelled.complete(Unit)
                    throw e
                }
            }
            override suspend fun close() = Unit
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "c"
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) { sendEventCalled = true }
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        }

        val okWaitEntered = CompletableDeferred<Unit>()
        val okSocketIncoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 4)
        val blockingOkSocket = object : NostrSocketClient {
            override val socketUrl: String = "wss://slow-ok.example.com"
            override var autoReconnect: Boolean = false
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = okSocketIncoming.asSharedFlow()
            override suspend fun ensureSocketConnectionOrThrow() = Unit
            override suspend fun close() = Unit
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "c"
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) {
                okWaitEntered.complete(Unit)
            }
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        }

        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = when {
                wssUrl.contains("slow-connect") -> blockingConnectSocket
                else -> blockingOkSocket
            }
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(Dispatchers.Default),
        )
        try {
            val event = NostrEvent(
                id = "44".repeat(32),
                pubKey = "55".repeat(32),
                kind = 1,
                tags = emptyArray(),
                content = "timeout-cancel-check",
                sig = "66".repeat(64),
            )

            // 1. Caller timeout during ensureSocketConnectionOrThrow() must cancel the connect coroutine immediately.
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(80) {
                    pool.publishEvent(
                        nostrEvent = event,
                        relays = setOf(RelayDTO(url = "wss://slow-connect.example.com", read = false, write = true)),
                    ).take(1).collect {}
                }
            }
            withTimeout(1_000) { connectEntered.await() }
            withTimeout(1_000) { connectCancelled.await() }
            assertFalse(sendEventCalled, "Cancelled publish attempt must never proceed to sendEVENT")

            // 2. Caller timeout while awaiting OK must immediately unsubscribe the OK waiter from incomingMessages.
            // Pre-add the relay so RelayPool's persistent NIP-42 AUTH collector is already counted in baseline.
            pool.addRelaysIfMissing(setOf(RelayDTO(url = "wss://slow-ok.example.com", read = false, write = true)))
            val baselineSubscribers = withTimeout(1_000) {
                okSocketIncoming.subscriptionCount.first { it >= 1 }
            }
            var peakSubscribers = baselineSubscribers
            val peakObserver = launch(Dispatchers.Default) {
                okSocketIncoming.subscriptionCount.collect { count ->
                    if (count > peakSubscribers) peakSubscribers = count
                }
            }
            try {
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(80) {
                        pool.publishEvent(
                            nostrEvent = event,
                            relays = setOf(RelayDTO(url = "wss://slow-ok.example.com", read = false, write = true)),
                        ).take(1).collect {}
                    }
                }
                withTimeout(1_000) { okWaitEntered.await() }
                // Wait briefly for okDeferred cancellation to unwind its SharedFlow subscription.
                withTimeout(1_000) {
                    okSocketIncoming.subscriptionCount.first { it == baselineSubscribers }
                }
                assertTrue(peakSubscribers > baselineSubscribers, "OK waiter should have subscribed during publish")
                assertEquals(
                    baselineSubscribers,
                    okSocketIncoming.subscriptionCount.value,
                    "Cancelled publish attempt must not leak an incomingMessages OK subscriber",
                )
            } finally {
                peakObserver.cancel()
            }
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `M3 - closeQuery and closeNegentropySync send with ensureSessionBeforeSend=false and retired clients cannot reopen`(): Unit = runBlocking {
        val sendEnsureFlags = mutableListOf<Boolean>()
        val retiredFlags = mutableListOf<Boolean>()
        val createdSockets = mutableListOf<NostrSocketClient>()

        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                val real = NostrSocketClientImpl(
                    wssUrl = wssUrl,
                    httpClient = HttpClient { install(WebSockets) },
                    incomingCompressionEnabled = false,
                )
                val wrapper = object : NostrSocketClient by real {
                    override fun markRetired() {
                        retiredFlags += true
                        real.markRetired()
                    }
                    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
                        sendEnsureFlags += ensureSessionBeforeSend
                        real.sendMESSAGE(text, ensureSessionBeforeSend)
                    }
                }
                createdSockets += wrapper
                return wrapper
            }
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(Dispatchers.Default),
        )
        try {
            val relayUrl = "wss://close-fence.example.com"
            pool.addRelaysIfMissing(setOf(RelayDTO(url = relayUrl, read = true, write = true)))
            val client = createdSockets.single()

            // P1 #2: closeQuery and closeNegentropySync must pass ensureSessionBeforeSend=false.
            pool.closeQuery(CloseCmd(subId = "sub-1"), relayUrl)
            pool.closeNegentropySync(NegCloseCmd(subId = "neg-1"), relayUrl)
            assertEquals(listOf(false, false), sendEnsureFlags)

            // P1 #3: removing the relay marks the client permanently retired so subsequent
            // ensureSocketConnectionOrThrow() or sendEVENT() calls fail closed and never reopen it.
            pool.removeRelays(setOf(RelayDTO(url = relayUrl, read = true, write = true)))
            assertEquals(1, retiredFlags.size)
            assertFailsWith<mobi.giza.compose.exceptions.NetworkException> {
                client.ensureSocketConnectionOrThrow()
            }
            assertFailsWith<mobi.giza.compose.exceptions.NetworkException> {
                client.sendMESSAGE("""["EVENT",{}]""", ensureSessionBeforeSend = true)
            }
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `M3 - concurrent openLiveSubscription and closeQuery keep autoReconnect enabled while any subscription remains`(): Unit = runBlocking {
        val relayUrl = "wss://atomic-reconnect.example.com"
        val socket = object : NostrSocketClient {
            override val socketUrl: String = relayUrl
            override var autoReconnect: Boolean = false
            private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 4)
            override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
            override suspend fun ensureSocketConnectionOrThrow() = Unit
            override suspend fun close() = Unit
            override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
            override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
            override suspend fun sendCOUNT(data: JsonObject): String = "c"
            override suspend fun sendCLOSE(subscriptionId: String) = Unit
            override suspend fun sendEVENT(signedEvent: JsonObject) = Unit
            override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
        }
        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient = socket
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            scope = CoroutineScope(Dispatchers.Default),
        )
        try {
            repeat(50) { idx ->
                val subA = "sub-a-$idx"
                val subB = "sub-b-$idx"
                pool.openLiveSubscription(
                    ReqCmd(subId = subA, filters = emptyList()),
                    relayUrl,
                )
                // Race releasing subA against retaining subB concurrently.
                val j1 = launch(Dispatchers.Default) {
                    pool.closeQuery(CloseCmd(subId = subA), relayUrl)
                }
                val j2 = launch(Dispatchers.Default) {
                    pool.openLiveSubscription(
                        ReqCmd(subId = subB, filters = emptyList()),
                        relayUrl,
                    )
                }
                j1.join()
                j2.join()
                assertTrue(
                    socket.autoReconnect,
                    "subB is still retained at iteration $idx; racing release of subA must never leave autoReconnect=false",
                )
                pool.closeQuery(CloseCmd(subId = subB), relayUrl)
                assertFalse(socket.autoReconnect, "After all subscriptions close, autoReconnect must become false")
            }
        } finally {
            pool.closePool()
        }
    }

    @Test
    fun `M3 - retirement during suspending session opener never installs session or fires onOpened and closes outgoing synchronously`(): Unit = runBlocking {
        // 1. Retirement while opener is suspended must close the returned session, never install it,
        //    and never fire onSocketConnectionOpened.
        var openedCallbacks = 0
        val openerEntered = CompletableDeferred<Unit>()
        val releaseOpener = CompletableDeferred<Unit>()
        val fakeSession1 = FakeWebSocketSession()

        val client1 = NostrSocketClientImpl(
            wssUrl = "wss://retire-during-open.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
            onSocketConnectionOpened = { openedCallbacks += 1 },
        ).apply {
            sessionOpenerForTest = {
                openerEntered.complete(Unit)
                // Simulate an opener that finishes returning a session just as markRetired() fires.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    releaseOpener.await()
                }
                fakeSession1
            }
        }

        val connectDeferred = async(Dispatchers.Default) {
            runCatching { client1.ensureSocketConnectionOrThrow() }
        }
        withTimeout(1_000) { openerEntered.await() }
        client1.markRetired()
        releaseOpener.complete(Unit)

        val connectResult = withTimeout(1_000) { connectDeferred.await() }
        assertTrue(connectResult.isFailure, "Retired socket must fail ensureSocketConnectionOrThrow")
        assertTrue(connectResult.exceptionOrNull() is mobi.giza.compose.exceptions.NetworkException)
        assertEquals(0, openedCallbacks, "onSocketConnectionOpened must NEVER fire for a retired socket")
        assertFalse(client1.isSessionActiveForTest(), "Retired socket must never install an active session")
        assertTrue(fakeSession1.closed, "Session returned after retirement must be closed immediately")

        // 2. Retirement of an already-open socket synchronously closes outgoing so sendMESSAGE
        //    throws NetworkException and never enqueues a frame even before async close() runs.
        val fakeSession2 = FakeWebSocketSession()
        val client2 = NostrSocketClientImpl(
            wssUrl = "wss://retire-before-send.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = { fakeSession2 }
        }
        client2.ensureSocketConnectionOrThrow()
        assertTrue(client2.isSessionActiveForTest())

        client2.markRetired()
        assertFailsWith<mobi.giza.compose.exceptions.NetworkException> {
            client2.sendMESSAGE("""["EVENT",{"id":"dead"}]""", ensureSessionBeforeSend = true)
        }
        assertNull(
            fakeSession2.outgoingChannel.tryReceive().getOrNull(),
            "No EVENT frame may be enqueued after markRetired()",
        )
        client2.close()
    }

    @Test
    fun `M3 - ordinary close unblocks a sendMESSAGE genuinely suspended on a full SUSPEND-bounded outgoing channel`(): Unit = runBlocking {
        // Bounded outgoing channel with capacity = 0 (rendezvous / SUSPEND) so sendMESSAGE
        // genuinely suspends inside sendMutex waiting for the relay writer to drain.
        val blockedOutgoing = Channel<Frame>(capacity = Channel.RENDEZVOUS)
        val incomingCh = Channel<Frame>(Channel.UNLIMITED)
        val job = Job()
        val saturatedSession = object : WebSocketSession {
            override val coroutineContext: CoroutineContext = job + Dispatchers.Unconfined
            override val incoming: ReceiveChannel<Frame> = incomingCh
            override val outgoing: SendChannel<Frame> = blockedOutgoing
            override val extensions: List<WebSocketExtension<*>> = emptyList()
            override var masking: Boolean = false
            override var maxFrameSize: Long = Long.MAX_VALUE
            override suspend fun flush() = Unit

            @Deprecated(
                "Use cancel() instead.",
                ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
                level = DeprecationLevel.ERROR,
            )
            override fun terminate() {
                job.cancel()
                incomingCh.close()
                blockedOutgoing.close()
            }
        }

        val client = NostrSocketClientImpl(
            wssUrl = "wss://saturated-close.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = { saturatedSession }
        }

        client.ensureSocketConnectionOrThrow()
        val sendStarted = CompletableDeferred<Unit>()
        val wedgedSend = async(Dispatchers.Default) {
            sendStarted.complete(Unit)
            runCatching {
                client.sendMESSAGE("""["EVENT",{"id":"stuck"}]""", ensureSessionBeforeSend = false)
            }
        }
        withTimeout(1_000) { sendStarted.await() }
        // Give sendMESSAGE time to acquire sendMutex and park on blockedOutgoing.send(...).
        delay(50)
        assertFalse(wedgedSend.isCompleted, "sendMESSAGE should be genuinely suspended on full outgoing channel")

        // Ordinary close() (as called by RelayPool.reconnectAll()) MUST NOT wedge behind sendMutex:
        // after CLOSE_SEND_BARRIER_TIMEOUT_MS it force-cancels the saturated session, unblocking both
        // wedgedSend and close() promptly.
        withTimeout(3_000) {
            client.close()
        }
        val sendOutcome = withTimeout(1_000) { wedgedSend.await() }
        assertTrue(sendOutcome.isFailure, "Suspended sendMESSAGE must abort when close() force-cancels the saturated session")
        assertFalse(client.isSessionActiveForTest())
    }

    @Test
    fun `M3 - send failure isolates sibling coroutines, graceful-close timeout force-cancels, close unblocks stalled open, and onSessionLost is bounded`(): Unit = runBlocking {
        // 1. P1 #1: Non-cancellation send failure must NOT cancel caller's parent scope or sibling publishes.
        val throwingOutgoing = object : SendChannel<Frame> by Channel<Frame>(Channel.UNLIMITED) {
            override suspend fun send(element: Frame) {
                throw IllegalStateException("simulated broken relay transport")
            }
        }
        val failingJob = Job()
        val failingSession = object : WebSocketSession {
            override val coroutineContext: CoroutineContext = failingJob + Dispatchers.Unconfined
            override val incoming: ReceiveChannel<Frame> = Channel(Channel.UNLIMITED)
            override val outgoing: SendChannel<Frame> = throwingOutgoing
            override val extensions: List<WebSocketExtension<*>> = emptyList()
            override var masking: Boolean = false
            override var maxFrameSize: Long = Long.MAX_VALUE
            override suspend fun flush() = Unit
            @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"), level = DeprecationLevel.ERROR)
            override fun terminate() { failingJob.cancel() }
        }
        val failingClient = NostrSocketClientImpl(
            wssUrl = "wss://send-fail-isolate.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply { sessionOpenerForTest = { failingSession } }
        failingClient.ensureSocketConnectionOrThrow()

        var siblingCompleted = false
        kotlinx.coroutines.coroutineScope {
            val sibling = launch(Dispatchers.Default) {
                delay(40)
                siblingCompleted = true
            }
            val failed = launch(Dispatchers.Default) {
                val res = runCatching {
                    failingClient.sendMESSAGE("""["EVENT",{"id":"boom"}]""", ensureSessionBeforeSend = false)
                }
                assertTrue(res.exceptionOrNull() is IllegalStateException)
            }
            failed.join()
            sibling.join()
        }
        assertTrue(siblingCompleted, "Non-cancellation send failure must NOT cancel sibling coroutine")
        failingClient.close()

        // 2. P1 #2 + P1 #4: Graceful close timeout on saturated outgoing force-cancels session
        //    in BOTH ordinary close() AND onSessionLost() (awaited via receiverJob.join()).
        fun makeSaturatedSession(): Pair<WebSocketSession, Channel<Frame>> {
            val incomingCh = Channel<Frame>(Channel.UNLIMITED)
            val blockedOut = Channel<Frame>(capacity = Channel.RENDEZVOUS)
            val sJob = Job()
            val s = object : WebSocketSession {
                override val coroutineContext: CoroutineContext = sJob + Dispatchers.Unconfined
                override val incoming: ReceiveChannel<Frame> = incomingCh
                override val outgoing: SendChannel<Frame> = blockedOut
                override val extensions: List<WebSocketExtension<*>> = emptyList()
                override var masking: Boolean = false
                override var maxFrameSize: Long = Long.MAX_VALUE
                override suspend fun flush() = Unit
                @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"), level = DeprecationLevel.ERROR)
                override fun terminate() { sJob.cancel(); incomingCh.close(); blockedOut.close() }
            }
            return s to incomingCh
        }

        val (satSession1, _) = makeSaturatedSession()
        val satClient1 = NostrSocketClientImpl(
            wssUrl = "wss://graceful-close-timeout.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply { sessionOpenerForTest = { satSession1 } }
        satClient1.ensureSocketConnectionOrThrow()
        withTimeout(3_000) { satClient1.close() }
        assertFalse(satSession1.isActive, "Graceful close timeout must force-cancel the saturated session instead of leaking it")

        val (satSession2, satIncoming2) = makeSaturatedSession()
        val satClient2 = NostrSocketClientImpl(
            wssUrl = "wss://on-session-lost-bounded.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply { sessionOpenerForTest = { satSession2 } }
        satClient2.ensureSocketConnectionOrThrow()
        satIncoming2.send(Frame.Close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.NORMAL, "bye")))
        delay(30)
        withTimeout(3_000) { satClient2.close() }
        assertFalse(satSession2.isActive, "onSessionLost must use bounded close so receiverJob.join() in close() never wedges")

        // 3. P1 #3: close() immediately cancels a stalled caller-driven open holding lifecycleMutex.
        val openStarted = CompletableDeferred<Unit>()
        val stalledOpenClient = NostrSocketClientImpl(
            wssUrl = "wss://stalled-open-close.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = {
                openStarted.complete(Unit)
                awaitCancellation()
            }
        }
        val openDeferred = async(Dispatchers.Default) {
            runCatching { stalledOpenClient.ensureSocketConnectionOrThrow() }
        }
        withTimeout(1_000) { openStarted.await() }
        withTimeout(3_000) { stalledOpenClient.close() }
        val openOutcome = withTimeout(1_000) { openDeferred.await() }
        assertTrue(openOutcome.exceptionOrNull() is mobi.giza.compose.exceptions.NetworkException)
        assertFalse(stalledOpenClient.isSessionActiveForTest())

        // 4. Round 6/7 Dekker fence: close() arrives while connectInternal(isReconnect = false) holds
        //    lifecycleMutex BEFORE clearing closedByClient / publishing activeConnectJob.
        //    close() deterministically observes activeConnectJob == null and parks on lifecycleMutex;
        //    connectInternal then clears closedByClient = false, publishes activeConnectJob, and MUST
        //    observe pendingCloseCount > 0 so it aborts before entering a stalled openSession().
        val enteredConnectLock = CompletableDeferred<Unit>()
        val releaseConnectLock = CompletableDeferred<Unit>()
        val closeObservedNullConnectJob = CompletableDeferred<Boolean>()
        var dekkerOpenerCalled = false
        val dekkerClient = NostrSocketClientImpl(
            wssUrl = "wss://dekker-close-race.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            beforeConnectLockedWorkForTest = {
                enteredConnectLock.complete(Unit)
                releaseConnectLock.await()
            }
            afterCancelConnectInCloseForTest = { observedNull ->
                closeObservedNullConnectJob.complete(observedNull)
            }
            sessionOpenerForTest = {
                dekkerOpenerCalled = true
                awaitCancellation()
            }
        }
        val dekkerConnect = async(Dispatchers.Default) {
            runCatching { dekkerClient.ensureSocketConnectionOrThrow() }
        }
        withTimeout(1_000) { enteredConnectLock.await() }
        val dekkerClose = async(Dispatchers.Default) {
            dekkerClient.close()
        }
        // Deterministically wait until close() has incremented pendingCloseCount, set
        // closedByClient = true, and read activeConnectJob == null right before lifecycleMutex.
        assertTrue(
            withTimeout(1_000) { closeObservedNullConnectJob.await() },
            "Test must deterministically observe activeConnectJob == null on close() side",
        )
        assertFalse(dekkerClose.isCompleted, "close() should be waiting on lifecycleMutex held by connectInternal")
        releaseConnectLock.complete(Unit)

        withTimeout(3_000) { dekkerClose.await() }
        val dekkerConnectOutcome = withTimeout(1_000) { dekkerConnect.await() }
        assertTrue(dekkerConnectOutcome.exceptionOrNull() is mobi.giza.compose.exceptions.NetworkException)
        assertFalse(dekkerOpenerCalled, "Dekker fence must abort before entering stalled openSession()")
        assertFalse(dekkerClient.isSessionActiveForTest())
    }

    @Test
    fun `Low-relay-memory - tightened 32-relay frame and queue bounds cap worst-case memory and gate parsing behind byte budget`(): Unit = runBlocking {
        // 1. Verify tightened constants keep 32-relay worst-case queue + budget bounds within Tens of MiB.
        assertEquals(1, mobi.giza.compose.network.sockets.MAX_WEBSOCKET_INCOMING_QUEUE)
        assertEquals(16, mobi.giza.compose.network.sockets.MAX_WEBSOCKET_OUTGOING_QUEUE)
        assertEquals(512L * 1024L, mobi.giza.compose.network.sockets.NostrSocketClientImpl.MAX_FRAME_BYTES)
        assertEquals(1024L * 1024L, mobi.giza.compose.network.sockets.NostrSocketClientImpl.MAX_DECOMPRESSED_BYTES)
        assertEquals(2L * 1024L * 1024L, RelayInboundByteBudget.DEFAULT_MAX_PER_RELAY_BYTES)
        assertEquals(16L * 1024L * 1024L, RelayInboundByteBudget.DEFAULT_MAX_GLOBAL_BYTES)
        assertEquals(32, RelayInboundByteBudget.DEFAULT_MAX_PER_RELAY_MESSAGES)

        // 2. Outbound sendMESSAGE rejects oversized frames (> MAX_FRAME_BYTES) before enqueueing onto Ktor's outgoing queue.
        val fakeSession = FakeWebSocketSession()
        val socket = mobi.giza.compose.network.sockets.NostrSocketClientImpl(
            wssUrl = "wss://relay-memory-bounds.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = { fakeSession }
        }
        try {
            socket.ensureSocketConnectionOrThrow()
            val oversizedMessage = "x".repeat(
                mobi.giza.compose.network.sockets.NostrSocketClientImpl.MAX_FRAME_BYTES.toInt() + 1,
            )
            assertFailsWith<mobi.giza.compose.exceptions.NetworkException> {
                socket.sendMESSAGE(oversizedMessage)
            }
            assertNull(fakeSession.outgoingChannel.tryReceive().getOrNull(), "Oversized outbound frame must not be queued")

            // 3. Pre-parse inbound byte budget gate: a frame larger than maxPerRelayBytes is dropped
            //    by raw UTF-8 byte length BEFORE decoding/parsing into incomingMessageQueue, without
            //    tearing down the receiver loop for subsequent within-budget frames.
            val tinyBudget = RelayInboundByteBudget(
                maxPerRelayBytes = 128L,
                maxGlobalBytes = 256L,
            )
            val budgetedSocket = NostrSocketClientImpl(
                wssUrl = "wss://relay-preparse-budget.example.com",
                httpClient = HttpClient { install(WebSockets) },
                inboundByteBudget = tinyBudget,
                incomingCompressionEnabled = false,
            )
            val received = mutableListOf<String>()
            val subscribed = CompletableDeferred<Unit>()
            val firstDelivered = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.Default) {
                budgetedSocket.incomingMessages
                    .onSubscription { subscribed.complete(Unit) }
                    .collect { msg ->
                        synchronized(received) {
                            received += (msg as mobi.giza.compose.network.sockets.NostrIncomingMessage.NoticeMessage).message.orEmpty()
                        }
                        firstDelivered.complete(Unit)
                    }
            }
            try {
                withTimeout(1_000) { subscribed.await() }
                val overBudgetJson = """["NOTICE","${"a".repeat(200)}"]"""
                assertTrue(
                    budgetedSocket.handleIncomingFrame(Frame.Text(overBudgetJson)),
                    "Oversized single frame must be dropped via sentinel lease without crashing receiver loop",
                )
                assertTrue(
                    budgetedSocket.handleIncomingFrame(Frame.Text("""["NOTICE","within-budget"]""")),
                )
                withTimeout(1_000) { firstDelivered.await() }
                // The dispatcher releases a lease only after emit() has handed its message to the
                // collector, so the collector can see "within-budget" while its bytes are still
                // reserved. The dispatcher exits once its queue is empty, after the release.
                withTimeout(1_000) { budgetedSocket.joinInboundDispatcherForTest() }
                assertEquals(
                    listOf("within-budget"),
                    synchronized(received) { received.toList() },
                    "Frame exceeding per-relay byte budget must be dropped before UTF-16/JSON AST allocation",
                )
                assertEquals(0L, tinyBudget.currentGlobalBytes())
            } finally {
                collector.cancel()
                budgetedSocket.close()
            }
        } finally {
            socket.close()
        }
    }

    @OptIn(FlowPreview::class)
    @Test
    fun `sendMESSAGE and ensureSocketConnectionOrThrow inside Flow debounce do not cancel FlowCoroutine`(): Unit = runBlocking {
        val fakeSession = FakeWebSocketSession()
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://flow-debounce-send.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = { fakeSession }
        }
        val triggers = MutableStateFlow(0)
        val processed = CompletableDeferred<Unit>()
        val collected = mutableListOf<Int>()
        val collectorJob = launch(Dispatchers.Default) {
            triggers
                .debounce(10.milliseconds)
                .collect { value ->
                    if (value == 0) return@collect
                    socket.ensureSocketConnectionOrThrow()
                    socket.sendMESSAGE("""["REQ","sub-$value",{}]""")
                    synchronized(collected) {
                        collected += value
                        if (collected.size >= 3) processed.complete(Unit)
                    }
                }
        }
        try {
            // Wait past initial debounced value=0 before emitting 1, 2, 3 cleanly.
            delay(40)
            for (v in 1..3) {
                triggers.value = v
                withTimeout(1_000) {
                    while (synchronized(collected) { v !in collected }) {
                        delay(10)
                    }
                }
            }
            withTimeout(1_000) { processed.await() }
            assertTrue(collectorJob.isActive, "Flow.debounce collector must remain active after connect & send")
            assertEquals(listOf(1, 2, 3), synchronized(collected) { collected.toList() })
            val sentFrames = buildList {
                while (true) {
                    val frame = fakeSession.outgoingChannel.tryReceive().getOrNull() ?: break
                    add((frame as Frame.Text).readText())
                }
            }
            assertEquals(
                listOf(
                    """["REQ","sub-1",{}]""",
                    """["REQ","sub-2",{}]""",
                    """["REQ","sub-3",{}]""",
                ),
                sentFrames,
            )
        } finally {
            collectorJob.cancel()
            socket.close()
        }
    }

    @OptIn(FlowPreview::class)
    @Test
    fun `close during suspended sendMESSAGE inside Flow debounce throws NetworkException without cancelling FlowCoroutine`(): Unit = runBlocking {
        val sendEntered = CompletableDeferred<Unit>()
        val blockingSession = object : WebSocketSession {
            private val job = Job()
            override val coroutineContext: CoroutineContext = job + Dispatchers.Unconfined
            val incomingChannel = Channel<Frame>(Channel.UNLIMITED)
            override val incoming: ReceiveChannel<Frame> = incomingChannel
            val rendezvousOutgoing = Channel<Frame>(Channel.RENDEZVOUS)
            override val outgoing: SendChannel<Frame> = object : SendChannel<Frame> by rendezvousOutgoing {
                override suspend fun send(element: Frame) {
                    if (element is Frame.Text) {
                        sendEntered.complete(Unit)
                    }
                    rendezvousOutgoing.send(element)
                }
            }
            override val extensions: List<WebSocketExtension<*>> = emptyList()
            override var masking: Boolean = false
            override var maxFrameSize: Long = Long.MAX_VALUE
            override suspend fun flush() = Unit

            @Deprecated(
                "Use cancel() instead.",
                ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
                level = DeprecationLevel.ERROR,
            )
            override fun terminate() {
                job.cancel()
                incomingChannel.close()
                rendezvousOutgoing.close()
            }
        }
        val readySession = FakeWebSocketSession()
        var openerCount = 0
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://flow-debounce-close-send.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = {
                openerCount += 1
                if (openerCount == 1) blockingSession else readySession
            }
        }
        val triggers = MutableStateFlow(0)
        val firstOutcome = CompletableDeferred<Result<Unit>>()
        val secondReached = CompletableDeferred<Int>()
        val collectorJob = launch(Dispatchers.Default) {
            triggers
                .debounce(10.milliseconds)
                .collect { value ->
                    if (value == 0) return@collect
                    if (value == 1) {
                        val res = runCatching { socket.sendMESSAGE("""["REQ","blocked",{}]""") }
                        firstOutcome.complete(res)
                    } else {
                        secondReached.complete(value)
                    }
                }
        }
        try {
            socket.ensureSocketConnectionOrThrow()
            delay(40)
            triggers.value = 1
            withTimeout(1_000) { sendEntered.await() }
            socket.close()
            val caught = withTimeout(3_000) { firstOutcome.await() }.exceptionOrNull()
            assertTrue(
                caught is NetworkException,
                "Expected NetworkException from aborted sendMESSAGE, got $caught",
            )
            assertTrue(collectorJob.isActive, "FlowCoroutine must survive sendMESSAGE abort triggered by close()")
            triggers.value = 2
            assertEquals(2, withTimeout(1_000) { secondReached.await() })
        } finally {
            collectorJob.cancel()
            socket.close()
        }
    }

    @Test
    fun `LiveSubscriptionManager widening live-groups-0 through real RelayPool and NostrSocketClientImpl stays alive and never sends CLOSE`(): Unit = runBlocking {
        val dmRelayUrl = Relays.DefaultDMRelayList.first().url
        val fakeSession = FakeWebSocketSession()
        val socket = NostrSocketClientImpl(
            wssUrl = dmRelayUrl,
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
        ).apply {
            sessionOpenerForTest = { fakeSession }
        }
        val factory = object : NostrSocketClientFactory {
            override fun create(
                wssUrl: String,
                incomingCompressionEnabled: Boolean,
                onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                onSocketConnectionClosed: SocketConnectionClosedCallback?,
                onSocketConnectionReopened: SocketConnectionReopenedCallback?,
            ): NostrSocketClient {
                return if (wssUrl.trimEnd('/') == dmRelayUrl.trimEnd('/')) {
                    socket
                } else {
                    NostrSocketClientImpl(
                        wssUrl = wssUrl,
                        httpClient = HttpClient { install(WebSockets) },
                        incomingCompressionEnabled = false,
                    ).apply { sessionOpenerForTest = { FakeWebSocketSession() } }
                }
            }
        }
        val pool = RelayPool(
            nostrSocketClientFactory = factory,
            cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
        )
        val transport = object : LiveSubscriptionTransport {
            override suspend fun openLiveSubscription(reqCommand: ReqCmd, relayUrl: String): Flow<NostrIncomingMessage> =
                pool.openLiveSubscription(reqCommand, relayUrl)

            override suspend fun updateLiveSubscription(reqCommand: ReqCmd, relayUrl: String) =
                pool.updateLiveSubscription(reqCommand, relayUrl)

            override suspend fun closeLiveSubscription(subId: String, relayUrl: String) =
                pool.closeLiveSubscription(subId, relayUrl)

            override suspend fun reconnectAll() = pool.reconnectAll()
        }
        val kp = KeyPair()
        val me = kp.pubKey.toHexString()
        fun mkRoom(id: String) = LocalChatRoom(
            chatRoom = ChatRoom(
                id = id,
                userPublicKey = me,
                subject = null,
                description = null,
                mlsGroupState = "state",
            )
        )
        val g1 = "1".repeat(64)
        val g2 = "2".repeat(64)
        val g3 = "3".repeat(64)
        val roomsFlow = MutableStateFlow(listOf(mkRoom(g1)))
        val chatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = observeChatRoomListByPublicKey(publicKey)

            override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = roomsFlow
            override suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> = getChatRoomListByPublicKey(publicKey)

            override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> = roomsFlow.value
        }
        val sentFrames = mutableListOf<String>()
        val drainJob = launch(Dispatchers.Default) {
            for (frame in fakeSession.outgoingChannel) {
                if (frame is Frame.Text) {
                    val text = frame.readText()
                    synchronized(sentFrames) { sentFrames += text }
                }
            }
        }
        val nostrRepo = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun saveNostrEvent(
                nostrEvent: NostrEvent,
                relayURL: String,
                synchronizationRelayURLs: List<String>,
                level: Int,
                activeKeyPair: KeyPair,
            ) = Unit

            override suspend fun queueNegentropySynchronizeRequest(
                negentropySynchronizeRequests: List<mobi.giza.compose.database.model.NegentropySynchronizeRequest>,
            ) = Unit
        }
        val manager = LiveSubscriptionManager(
            relaysSocketManager = transport,
            nostrRepository = nostrRepo,
            chatRepository = chatRepo,
            holdConnections = MutableStateFlow(true),
        )
        val observeJob = launch(Dispatchers.Default) {
            manager.observe(kp)
        }
        try {
            suspend fun awaitLiveGroupsReq(expectedGroup: String) {
                withTimeout(5_000) {
                    while (true) {
                        val match = synchronized(sentFrames) {
                            sentFrames.any {
                                it.startsWith("""["REQ","live-groups-0"""") && it.contains(expectedGroup)
                            }
                        }
                        if (match) break
                        delay(20)
                    }
                }
            }

            awaitLiveGroupsReq(g1)

            roomsFlow.value = listOf(mkRoom(g1), mkRoom(g2))
            awaitLiveGroupsReq(g2)

            roomsFlow.value = listOf(mkRoom(g1), mkRoom(g2), mkRoom(g3))
            awaitLiveGroupsReq(g3)

            // Wait briefly after the final widening update to be certain no stray CLOSE was emitted.
            delay(100)

            val allFrames = synchronized(sentFrames) { sentFrames.toList() }
            val closes = allFrames.filter { it.startsWith("""["CLOSE","live-groups-0"""") }
            assertTrue(closes.isEmpty(), "Widening live-groups-0 must never emit CLOSE, saw: $closes")
            val lastReq = allFrames.last { it.startsWith("""["REQ","live-groups-0"""") }
            assertTrue(lastReq.contains(g1) && lastReq.contains(g2) && lastReq.contains(g3), "Expected all 3 groups in $lastReq")
        } finally {
            observeJob.cancel()
            drainJob.cancel()
            pool.closePool()
        }
    }

    @Test
    fun `NostrSocketClientImpl connect timeout aborts hung opener cleanly and triggers reconnect`(): Unit = runBlocking {
        var attempts = 0
        var closedErrors = 0
        val reopened = CompletableDeferred<Unit>()
        val okJob = Job()
        val okSession = object : WebSocketSession {
            override val coroutineContext: CoroutineContext = okJob + Dispatchers.Unconfined
            override val incoming: ReceiveChannel<Frame> = Channel(Channel.UNLIMITED)
            override val outgoing: SendChannel<Frame> = Channel(Channel.UNLIMITED)
            override val extensions: List<WebSocketExtension<*>> = emptyList()
            override var masking: Boolean = false
            override var maxFrameSize: Long = Long.MAX_VALUE
            override suspend fun flush() = Unit
            @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"), level = DeprecationLevel.ERROR)
            override fun terminate() { okJob.cancel() }
        }
        val client = NostrSocketClientImpl(
            wssUrl = "wss://hung-connect.example.com",
            httpClient = HttpClient { install(WebSockets) },
            incomingCompressionEnabled = false,
            onSocketConnectionOpened = {
                if (attempts >= 2) reopened.complete(Unit)
            },
            onSocketConnectionClosed = { _, err ->
                if (err != null) closedErrors++
            },
            connectTimeout = 80.milliseconds,
        ).apply {
            autoReconnect = true
            reconnectDelayOverrideForTest = 10.milliseconds
            sessionOpenerForTest = {
                attempts++
                if (attempts == 1) {
                    awaitCancellation()
                } else {
                    okSession
                }
            }
        }

        try {
            assertFailsWith<mobi.giza.compose.exceptions.NetworkException> {
                withTimeout(2_000) {
                    client.ensureSocketConnectionOrThrow()
                }
            }
            assertEquals(1, closedErrors, "connect timeout should invoke onSocketConnectionClosed with NetworkException")
            withTimeout(2_000) { reopened.await() }
            assertTrue(attempts >= 2 && client.isSessionActiveForTest(), "scheduled reconnect should recover once opener responds")
        } finally {
            client.close()
        }
    }
}
