package mobi.giza.compose.bunker

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocketListener
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.ui.composable.ClipboardExpiry

class GroupBunkerSecurityJvmTest {
    private val now = 1_765_000_000L

    private fun validate(
        kind: Int = 30_023,
        tags: Array<Array<String>> = emptyArray(),
        content: String = "note",
    ) = GroupBunkerPolicy.validate(
        kind = kind,
        tags = tags,
        content = content,
        createdAt = now,
        nowEpochSeconds = now,
    )

    @Test
    fun `event kinds are restricted to the NIP-01 unsigned 16-bit range`() {
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(kind = 0, content = ""))
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(kind = 65_535))
        for (kind in listOf(-1, 65_536, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertIs<GroupBunkerPolicy.Decision.Refused>(validate(kind = kind), "kind $kind")
            assertTrue(GroupBunkerPolicy.isBlockedKind(kind), "kind $kind")
        }
    }

    @Test
    fun `tag element limits count UTF-8 bytes and accept the exact boundary`() {
        val asciiBoundary = "x".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES)
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(tags = arrayOf(arrayOf("name", asciiBoundary))))
        assertEquals(asciiBoundary, BunkerSanitizer.cleanBound(asciiBoundary, GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES))
        assertIs<GroupBunkerPolicy.Decision.Refused>(
            validate(tags = arrayOf(arrayOf("name", asciiBoundary + "x"))),
        )
        assertEquals(
            GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES,
            BunkerSanitizer.cleanBound(asciiBoundary + "x", GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES).length,
        )

        val multibyteBoundary = "é".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES / 2)
        assertTrue(multibyteBoundary.encodeToByteArray().size == GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES)
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(tags = arrayOf(arrayOf(multibyteBoundary))))
        assertIs<GroupBunkerPolicy.Decision.Refused>(
            validate(tags = arrayOf(arrayOf(multibyteBoundary + "x"))),
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `copied pairing secret expires without clearing newer clipboard content`() = runTest {
        val clipboard = RecordingClipboardManager()
        val uri = "bunker://transport?secret=live-pairing-secret"
        clipboard.setText(AnnotatedString(uri))
        ClipboardExpiry.clearLater(clipboard, uri, scope = backgroundScope)
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(uri, clipboard.copiedText)

        clipboard.setText(AnnotatedString("newer clipboard value"))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("newer clipboard value", clipboard.copiedText)

        clipboard.setText(AnnotatedString(uri))
        ClipboardExpiry.clearLater(clipboard, uri, scope = backgroundScope)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("", clipboard.copiedText)
    }

    @Test
    fun `aggregate tag limit accepts exact bytes and rejects the next byte across separate tags`() {
        val perTag = "x".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES)
        val exact = Array(GroupBunkerPolicy.MAX_TOTAL_TAG_BYTES / GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES) {
            arrayOf(perTag)
        }
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(tags = exact))
        assertIs<GroupBunkerPolicy.Decision.Refused>(validate(tags = exact + arrayOf("x")))

        val multibyteExact = Array(exact.size) {
            arrayOf("é".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES / 2))
        }
        assertIs<GroupBunkerPolicy.Decision.Allowed>(validate(tags = multibyteExact))
        assertIs<GroupBunkerPolicy.Decision.Refused>(validate(tags = multibyteExact + arrayOf("é")))
    }

    @Suppress("DEPRECATION")
    private class RecordingClipboardManager : ClipboardManager {
        var copiedText: String? = null

        override fun setText(annotatedString: AnnotatedString) {
            copiedText = annotatedString.text
        }

        override fun getText(): AnnotatedString? = copiedText?.let(::AnnotatedString)
    }

    @Test
    fun `GroupBunkerWebsocketBuilder pins resolved DNS and blocks DNS rebinding, private IPs, proxies, and unpinned hosts`() = runBlocking<Unit> {
        val dnsCalls = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        suspend fun awaitConnectError(builder: GroupBunkerWebsocketBuilder, url: String): Throwable {
            val failure = CompletableDeferred<Throwable>()
            val socket = builder.build(
                RelayUrlNormalizer.normalize(url),
                object : WebSocketListener {
                    override fun onOpen(pingMillis: Int, compression: Boolean) {
                        failure.completeExceptionally(AssertionError("Expected connection to fail closed"))
                    }
                    override suspend fun onMessage(text: String) = Unit
                    override fun onClosed(code: Int, reason: String) = Unit
                    override fun onFailure(t: Throwable, code: Int?, response: String?) {
                        failure.complete(t)
                    }
                },
            )
            socket.connect()
            val err = withTimeout(5.seconds) { failure.await() }
            socket.disconnect()
            return err
        }

        try {
            val pinnedBuilder = GroupBunkerWebsocketBuilder(
                scope = scope,
                resolvePublicIps = { host ->
                    dnsCalls.incrementAndGet()
                    when (host) {
                        "rebind-loopback.example.com" -> listOf("127.0.0.1")
                        "rebind-metadata.example.com" -> listOf("169.254.169.254")
                        "rebind-ipv6.example.com" -> listOf("::1")
                        "rebind-nat64.example.com" -> listOf("64:ff9b:1::127.0.0.1")
                        else -> emptyList()
                    }
                },
                hasDisallowedSystemProxy = { false },
                clientPinsValidatedDns = true,
                refreshNat64Prefixes = {},
            )

            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://rebind-loopback.example.com"))
            assertEquals(1, dnsCalls.get(), "CIO dnsResolver must resolve once per connect")
            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://rebind-metadata.example.com"))
            assertEquals(2, dnsCalls.get())
            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://rebind-ipv6.example.com"))
            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://rebind-nat64.example.com"))
            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://empty.example.com"))

            val beforeLiteral = dnsCalls.get()
            assertIs<IllegalArgumentException>(awaitConnectError(pinnedBuilder, "wss://127.0.0.1:7777"))
            assertEquals(beforeLiteral, dnsCalls.get(), "Disallowed literal host must fail before DNS lookup")

            val proxiedBuilder = GroupBunkerWebsocketBuilder(
                scope = scope,
                resolvePublicIps = { listOf("93.184.216.34") },
                hasDisallowedSystemProxy = { true },
                clientPinsValidatedDns = true,
                refreshNat64Prefixes = {},
            )
            assertIs<IllegalArgumentException>(awaitConnectError(proxiedBuilder, "wss://relay.example.com"))

            val unpinnedBuilder = GroupBunkerWebsocketBuilder(
                scope = scope,
                resolvePublicIps = { listOf("93.184.216.34") },
                hasDisallowedSystemProxy = { false },
                clientPinsValidatedDns = false,
                refreshNat64Prefixes = {},
            )
            assertIs<IllegalArgumentException>(awaitConnectError(unpinnedBuilder, "wss://attacker-rebind.example.com"))
        } finally {
            scope.cancel()
        }
    }
}
