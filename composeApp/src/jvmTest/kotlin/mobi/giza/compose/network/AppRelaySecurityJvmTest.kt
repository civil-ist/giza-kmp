package mobi.giza.compose.network

import io.ktor.client.HttpClient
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.exceptions.NetworkException
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClientImpl
import mobi.giza.compose.nostr.RelayUrlSecurity
import mobi.giza.compose.nostr.Relays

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
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay.example.com",
            httpClient = HttpClient(),
            incomingCompressionEnabled = false,
        )
        val received = mutableListOf<NostrIncomingMessage>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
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
        val socket = NostrSocketClientImpl(
            wssUrl = "wss://relay.example.com",
            httpClient = HttpClient(),
            incomingCompressionEnabled = true,
        )
        val received = mutableListOf<NostrIncomingMessage>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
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

        // Explicit loopback-only dev mode: loopback ws:// allowed, remote ws:// and http:// still rejected.
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://127.0.0.1:7777", allowLoopbackCleartext = true))
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://localhost:7777", allowLoopbackCleartext = true))
        assertNotNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://[::1]:7777", allowLoopbackCleartext = true))
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("ws://relay.example.com", allowLoopbackCleartext = true))
        assertNull(RelayUrlSecurity.normalizeAllowedRelayUrlOrNull("http://127.0.0.1:7777", allowLoopbackCleartext = true))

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
}
