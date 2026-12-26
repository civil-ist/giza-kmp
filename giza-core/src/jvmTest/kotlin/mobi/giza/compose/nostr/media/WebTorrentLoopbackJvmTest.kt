package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

/**
 * Phase 0, check 3 of docs/p2p-media-webtorrent.md: two libtorrent sessions connect over WebRTC
 * through two loopback trackers that relay offers and answers to each other, in memory here and
 * over Nostr in the app, and one fetches the other's torrent with TCP and uTP listening off.
 */
class WebTorrentLoopbackJvmTest {

    private val directory: File = Files.createTempDirectory("giza-webtorrent").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    private companion object {
        /** libtorrent announces once per listen socket, so it needs one; on loopback it serves nobody else. */
        const val LOOPBACK_ONLY = "127.0.0.1:0"
    }

    /** Two trackers wired to each other: what one's libtorrent says, the other's hears. */
    private class Pair {
        lateinit var seeder: LoopbackTracker
        lateinit var fetcher: LoopbackTracker
        val offers = mutableListOf<PeerSignal>()
        val answers = mutableListOf<PeerSignal>()

        fun relayFor(from: () -> LoopbackTracker, to: () -> LoopbackTracker) = object : PeerSignalRelay {
            override suspend fun sendOffer(signal: PeerSignal): Boolean {
                offers += signal
                return to().deliver(signal)
            }

            override suspend fun sendAnswer(signal: PeerSignal, toPeerIdHex: String) {
                answers += signal
                to().deliver(signal)
            }
        }
    }

    @Test
    fun `a torrent crosses between two sessions over WebRTC through loopback trackers`(): Unit = runBlocking {
        val pair = Pair()
        pair.seeder = LoopbackTracker(pair.relayFor({ pair.seeder }, { pair.fetcher }), announceIntervalSeconds = 5)
        pair.fetcher = LoopbackTracker(pair.relayFor({ pair.fetcher }, { pair.seeder }), announceIntervalSeconds = 5)
        val seederUrl = pair.seeder.start()
        val fetcherUrl = pair.fetcher.start()

        val ciphertext = Random(7).nextBytes(300_000)
        val torrent = Torrents.build(ciphertext, sha256(ciphertext))
        val seederDir = File(directory, "seeder").apply { mkdirs() }
        val fetcherDir = File(directory, "fetcher").apply { mkdirs() }
        File(seederDir, torrent.name).writeBytes(ciphertext)

        val log = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val seeder = LibtorrentTransport(seederUrl, scope = scope, listenInterfaces = LOOPBACK_ONLY, onAlert = { log += "seeder: $it" })
        val fetcher = LibtorrentTransport(fetcherUrl, scope = scope, listenInterfaces = LOOPBACK_ONLY, onAlert = { log += "fetcher: $it" })
        try {
            val infoHash = seeder.seed(torrent.bytes, seederDir.absolutePath)
            assertTrue(infoHash == torrent.infoHashHex, "libtorrent read the torrent Kotlin built with the same infohash")

            try {
                withTimeout(90_000) { fetcher.fetch(infoHash, fetcherDir.absolutePath) }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                kotlin.test.fail(
                    "no transfer in 90 s: ${pair.offers.size} offers, ${pair.answers.size} answers relayed; " +
                        "seeder ${seeder.status()}, fetcher ${fetcher.status()}\n" + log.joinToString("\n"),
                )
            }

            assertContentEquals(ciphertext, File(fetcherDir, torrent.name).readBytes())
            assertTrue(pair.offers.isNotEmpty() && pair.answers.isNotEmpty(), "offers and answers went through the relay")
        } finally {
            seeder.close()
            fetcher.close()
            pair.seeder.stop()
            pair.fetcher.stop()
        }
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `a torrent larger than the fetcher takes is stopped once its metadata arrives`(): Unit = runBlocking {
        val pair = Pair()
        pair.seeder = LoopbackTracker(pair.relayFor({ pair.seeder }, { pair.fetcher }), announceIntervalSeconds = 5)
        pair.fetcher = LoopbackTracker(pair.relayFor({ pair.fetcher }, { pair.seeder }), announceIntervalSeconds = 5)
        val seederUrl = pair.seeder.start()
        val fetcherUrl = pair.fetcher.start()

        val ciphertext = Random(8).nextBytes(300_000)
        val torrent = Torrents.build(ciphertext, sha256(ciphertext))
        val seederDir = File(directory, "seeder").apply { mkdirs() }
        val fetcherDir = File(directory, "fetcher").apply { mkdirs() }
        File(seederDir, torrent.name).writeBytes(ciphertext)

        val seeder = LibtorrentTransport(seederUrl, scope = scope, listenInterfaces = LOOPBACK_ONLY)
        val fetcher = LibtorrentTransport(fetcherUrl, scope = scope, listenInterfaces = LOOPBACK_ONLY)
        try {
            seeder.seed(torrent.bytes, seederDir.absolutePath)
            val refused = kotlin.test.assertFailsWith<TorrentTooLargeException> {
                withTimeout(90_000) { fetcher.fetch(torrent.infoHashHex, fetcherDir.absolutePath, maxBytes = 100_000) }
            }
            assertTrue(refused.bytes == 300_000L)
            assertTrue(fetcher.status().none { it.infoHashHex == torrent.infoHashHex }, "the torrent stayed in the session")
        } finally {
            seeder.close()
            fetcher.close()
            pair.seeder.stop()
            pair.fetcher.stop()
        }
    }

    @Test
    fun `stopping a fetch ends it as stopped - not as a cancellation - and a second fetch adds nothing`(): Unit = runBlocking {
        val tracker = LoopbackTracker(object : PeerSignalRelay {
            override suspend fun sendOffer(signal: PeerSignal) = false
            override suspend fun sendAnswer(signal: PeerSignal, toPeerIdHex: String) = Unit
        })
        val transport = LibtorrentTransport(tracker.start(), scope = scope, listenInterfaces = LOOPBACK_ONLY)
        val infoHash = "ab".repeat(20)
        val dir = File(directory, "nowhere").apply { mkdirs() }
        try {
            val first = async { runCatching { transport.fetch(infoHash, dir.absolutePath) } }
            val second = async { runCatching { transport.fetch(infoHash, dir.absolutePath) } }
            delay(1_000)
            assertTrue(transport.status().count { it.infoHashHex == infoHash } == 1, "the torrent was added twice")
            transport.stop(infoHash, deleteFiles = true)

            listOf(first, second).forEach { fetch ->
                val failure = withTimeout(10_000) { fetch.await() }.exceptionOrNull()
                assertTrue(failure is TorrentStoppedException, "ended as $failure")
            }
        } finally {
            transport.close()
            tracker.stop()
        }
    }

    @Test
    fun `closing the session fails a fetch still waiting - and refuses calls after`(): Unit = runBlocking {
        val tracker = LoopbackTracker(object : PeerSignalRelay {
            override suspend fun sendOffer(signal: PeerSignal) = false
            override suspend fun sendAnswer(signal: PeerSignal, toPeerIdHex: String) = Unit
        })
        val transport = LibtorrentTransport(tracker.start(), scope = scope, listenInterfaces = LOOPBACK_ONLY)
        val dir = File(directory, "closing").apply { mkdirs() }
        try {
            val waiting = async { runCatching { transport.fetch("cd".repeat(20), dir.absolutePath) } }
            delay(1_000)
            val calls = List(20) { async { runCatching { transport.status() } } }
            transport.close()

            val failure = withTimeout(10_000) { waiting.await() }.exceptionOrNull()
            assertTrue(failure is TorrentStoppedException, "a fetch was left waiting on a closed session: $failure")
            calls.forEach { call -> withTimeout(10_000) { call.await() } }
            assertTrue(runCatching { transport.status() }.exceptionOrNull() is TorrentStoppedException)
            transport.close()
        } finally {
            tracker.stop()
        }
    }

    @Test
    fun `loopback tracker replies to announce without blocking on sendOffer and skips offers when seeding`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val offerCalled = CompletableDeferred<Unit>()
        var offersSent = 0
        val tracker = LoopbackTracker(object : PeerSignalRelay {
            override suspend fun sendOffer(signal: PeerSignal): Boolean {
                offersSent++
                offerCalled.complete(Unit)
                gate.await()
                return true
            }
            override suspend fun sendAnswer(signal: PeerSignal, toPeerIdHex: String) = Unit
        })
        val url = tracker.start()
        val client = HttpClient(ClientCIO) { install(WebSockets) }
        try {
            val infoHashLatin1 = LoopbackTracker.latin1("ab".repeat(20))
            val offerIdLatin1 = LoopbackTracker.latin1("cd".repeat(20))
            val peerIdLatin1 = LoopbackTracker.latin1("ef".repeat(20))
            val json = kotlinx.serialization.json.Json
            client.webSocket(url) {
                // 1. Fetcher announce (left=100): must receive reply immediately even though sendOffer suspends on `gate`.
                val fetchAnnounce = kotlinx.serialization.json.buildJsonObject {
                    put("action", kotlinx.serialization.json.JsonPrimitive("announce"))
                    put("info_hash", kotlinx.serialization.json.JsonPrimitive(infoHashLatin1))
                    put("peer_id", kotlinx.serialization.json.JsonPrimitive(peerIdLatin1))
                    put("left", kotlinx.serialization.json.JsonPrimitive(100))
                    put("offers", kotlinx.serialization.json.JsonArray(listOf(
                        kotlinx.serialization.json.buildJsonObject {
                            put("offer_id", kotlinx.serialization.json.JsonPrimitive(offerIdLatin1))
                            put("offer", kotlinx.serialization.json.buildJsonObject {
                                put("type", kotlinx.serialization.json.JsonPrimitive("offer"))
                                put("sdp", kotlinx.serialization.json.JsonPrimitive("v=0\r\n"))
                            })
                        },
                    )))
                }
                send(Frame.Text(fetchAnnounce.toString()))
                val replyFrame = withTimeout(5_000) { incoming.receive() as Frame.Text }
                assertTrue("\"action\":\"announce\"" in replyFrame.readText())
                withTimeout(5_000) { offerCalled.await() }
                assertEquals(1, offersSent)
                gate.complete(Unit)

                // 2. Seeder announce (left=0): must reply and NOT invoke relay.sendOffer at all.
                val seedAnnounce = kotlinx.serialization.json.buildJsonObject {
                    put("action", kotlinx.serialization.json.JsonPrimitive("announce"))
                    put("info_hash", kotlinx.serialization.json.JsonPrimitive(infoHashLatin1))
                    put("peer_id", kotlinx.serialization.json.JsonPrimitive(peerIdLatin1))
                    put("left", kotlinx.serialization.json.JsonPrimitive(0))
                    put("offers", kotlinx.serialization.json.JsonArray(listOf(
                        kotlinx.serialization.json.buildJsonObject {
                            put("offer_id", kotlinx.serialization.json.JsonPrimitive(offerIdLatin1))
                            put("offer", kotlinx.serialization.json.buildJsonObject {
                                put("type", kotlinx.serialization.json.JsonPrimitive("offer"))
                                put("sdp", kotlinx.serialization.json.JsonPrimitive("v=0\r\n"))
                            })
                        },
                    )))
                }
                send(Frame.Text(seedAnnounce.toString()))
                val seedReply = withTimeout(5_000) { incoming.receive() as Frame.Text }
                assertTrue("\"action\":\"announce\"" in seedReply.readText())
                delay(150)
                assertEquals(1, offersSent, "seeder announce (left=0) must not emit outbound offers")
            }
        } finally {
            client.close()
            tracker.stop()
        }
    }
}
