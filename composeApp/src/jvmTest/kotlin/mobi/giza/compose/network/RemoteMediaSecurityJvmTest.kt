package mobi.giza.compose.network

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.writeFully
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.ui.composable.widgets.content.ContentParser
import mobi.giza.compose.ui.composable.widgets.content.ContentSegment
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteMediaSecurityJvmTest {

    @OptIn(InternalAPI::class)
    private class ScriptedHttpEngine(
        private val responder: suspend (HttpRequestData) -> Triple<HttpStatusCode, Headers, ByteReadChannel>,
    ) : HttpClientEngineBase("scripted-remote-media-test") {
        override val config: HttpClientEngineConfig = HttpClientEngineConfig()
        override val dispatcher: CoroutineDispatcher = Dispatchers.IO
        override val supportedCapabilities: Set<HttpClientEngineCapability<*>> = setOf(HttpTimeoutCapability)

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val (status, headers, body) = responder(data)
            return HttpResponseData(
                statusCode = status,
                requestTime = GMTDate(),
                headers = headers,
                version = HttpProtocolVersion.HTTP_1_1,
                body = body,
                callContext = callContext(),
            )
        }
    }

    @Test
    fun `remote media preferences default to tap-to-load with avatars disabled`() {
        RemoteMediaPolicy.resetPreferences()
        val prefs = RemoteMediaPolicy.preferences.value
        assertFalse(prefs.autoLoadPostMedia)
        assertFalse(prefs.autoLoadProfileAvatars)
    }

    @Test
    fun `remote media URL validation allows public https and blocks insecure or local destinations`() {
        assertEquals(
            "https://cdn.example.com/media/photo.png",
            RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://cdn.example.com/media/photo.png"),
        )
        assertEquals(
            "https://8.8.8.8/image.jpg",
            RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://8.8.8.8/image.jpg"),
        )
        assertEquals(
            "https://[64:ff9b::8.8.8.8]/image.jpg",
            RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[64:ff9b::8.8.8.8]/image.jpg"),
        )

        val blocked = listOf(
            "http://cdn.example.com/photo.png",
            "file:///etc/passwd",
            "data:image/png;base64,AAAA",
            "wss://relay.example.com/pic.png",
            "https://user:pass@cdn.example.com/photo.png",
            "https://localhost/img.png",
            "https://sub.localhost/img.png",
            "https://router.local/img.png",
            "https://service.internal/img.png",
            "https://intranet/img.png",
            "https://127.0.0.1/img.png",
            "https://127.1/img.png",
            "https://2130706433/img.png",
            "https://0x7f000001/img.png",
            "https://0177.0.0.1/img.png",
            "https://10.0.0.1/img.png",
            "https://172.16.0.5/img.png",
            "https://192.168.1.1/img.png",
            "https://169.254.169.254/latest/meta-data",
            "https://100.64.0.1/img.png",
            "https://0.0.0.0/img.png",
            "https://[::1]/img.png",
            "https://[fe80::1]/img.png",
            "https://[fc00::1]/img.png",
            "https://[::ffff:127.0.0.1]/img.png",
            "https://[::ffff:169.254.169.254]/img.png",
            "https://[::ffff:0:127.0.0.1]/img.png",
            "https://[64:ff9b::127.0.0.1]/img.png",
            "https://[64:ff9b::169.254.169.254]/img.png",
            "https://[64:ff9b:1::127.0.0.1]/img.png",
            "https://[64:ff9b:1::169.254.169.254]/latest/meta-data",
            "https://[64:ff9b:1::10.0.0.1]/img.png",
            "https://[64:ff9b:1::8.8.8.8]/img.png",
            "https://[64:ff9b:1:abcd::1]/img.png",
            "https://[100::1]/img.png",
            // R11: ISATAP (RFC 5214) and Teredo (RFC 4380) IPv4-embedded IPv6 bypasses
            "https://[2001:4860::5efe:127.0.0.1]/img.png",
            "https://[2001:4860::200:5efe:169.254.169.254]/latest/meta-data",
            "https://[2001:4860::5efe:10.0.0.1]/img.png",
            "https://[2001:4860::5efe:8.8.8.8]/img.png",
            "https://[2001::1]/img.png",
            "https://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/img.png",
        )
        for (url in blocked) {
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull(url),
                "Expected URL to be blocked: $url",
            )
        }
    }

    @Test
    fun `content parser refuses to classify http or local image URLs as media segments`() {
        val segments = ContentParser.parse(
            content = "http://127.0.0.1/leak.png\nhttps://192.168.1.2/lan.jpg\nhttps://cdn.example.com/safe.webp",
        )
        val images = segments.filterIsInstance<ContentSegment.ImageSegment>()
        assertEquals(1, images.size)
        assertEquals("https://cdn.example.com/safe.webp", images.single().meta.url)
    }

    @Test
    fun `safe remote media client validates redirects, content type, content length, and blocks local fetches`(): Unit = runBlocking {
        // Redirect validation
        assertEquals(
            "https://cdn2.example.com/pic.png",
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://cdn2.example.com/pic.png",
            ),
        )
        assertEquals(
            "https://cdn1.example.com/v2/pic.png",
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/v1/pic.png",
                "/v2/pic.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "http://cdn2.example.com/pic.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://127.0.0.1:8080/internal.png",
            ),
        )
        assertNull(
            SafeRemoteMediaHttpClient.resolveValidatedRedirectUrlOrNull(
                "https://cdn1.example.com/pic.png",
                "https://169.254.169.254/latest/meta-data",
            ),
        )

        // Response header limits
        assertTrue(RemoteMediaPolicy.isResponseContentLengthWithinLimit(RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES))
        assertFalse(RemoteMediaPolicy.isResponseContentLengthWithinLimit(RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES + 1L))
        assertFalse(RemoteMediaPolicy.isResponseContentLengthWithinLimit(-1L))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("image/png"))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("image/webp; charset=binary"))
        assertTrue(RemoteMediaPolicy.isAllowedMediaContentType("application/octet-stream"))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType("text/html; charset=utf-8"))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType("application/json"))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType(null))
        assertFalse(RemoteMediaPolicy.isAllowedMediaContentType("   "))

        // SafeRemoteMediaHttpClient uses CIO dnsResolver pinning (single lookup, rejects private/rebound IPs).
        val dnsCalls = AtomicInteger(0)
        val client = SafeRemoteMediaHttpClient.create(
            resolvePublicIps = { host ->
                dnsCalls.incrementAndGet()
                when (host) {
                    "empty.example.com" -> emptyList()
                    "rebind-loopback.example.com" -> listOf("127.0.0.1")
                    "rebind-metadata.example.com" -> listOf("169.254.169.254")
                    "rebind-ipv6.example.com" -> listOf("::1")
                    "rebind-nat64-local.example.com" -> listOf("64:ff9b:1::8.8.8.8")
                    "rebind-nat64-local-loopback.example.com" -> listOf("64:ff9b:1::127.0.0.1")
                    "rebind-nat64-local-sub.example.com" -> listOf("64:ff9b:1:ffff::1")
                    else -> listOf("93.184.216.34")
                }
            },
        )
        try {
            assertFailsWith<IllegalArgumentException> {
                client.get("http://127.0.0.1/secret.png")
            }
            assertEquals(0, dnsCalls.get(), "Syntactically blocked URL must fail before DNS resolution")

            assertFailsWith<IllegalArgumentException> {
                client.get("https://empty.example.com/photo.png")
            }
            assertEquals(1, dnsCalls.get(), "CIO dnsResolver must resolve exactly once per connect (no double-lookup TOCTOU)")

            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-loopback.example.com/photo.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-metadata.example.com/photo.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-ipv6.example.com/photo.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-nat64-local.example.com/photo.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-nat64-local-loopback.example.com/photo.png")
            }
            assertFailsWith<IllegalArgumentException> {
                client.get("https://rebind-nat64-local-sub.example.com/photo.png")
            }
            assertNotNull(client)
        } finally {
            client.close()
        }
    }

    @Test
    fun `streaming byte ceiling aborts chunked and absent-length responses and cancels redirects`(): Unit = runBlocking {
        val limit = 4 * 1024L
        val chunksWrittenBeforeAbort = AtomicInteger(0)
        val redirectChannel = AtomicReference<ByteChannel?>(null)
        val expectedOkPayload = ByteArray(limit.toInt()) { (it % 251).toByte() }

        val engine = ScriptedHttpEngine { req ->
            when (req.url.encodedPath) {
                "/chunked-ok.png" -> {
                    // Absent Content-Length (chunked-style stream) exactly at limit -> must succeed.
                    val ch = ByteChannel(autoFlush = true)
                    launch(Dispatchers.IO) {
                        try {
                            ch.writeFully(expectedOkPayload, 0, expectedOkPayload.size)
                            ch.flushAndClose()
                        } catch (_: Throwable) {
                            ch.flushAndClose()
                        }
                    }
                    Triple(
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "image/png"),
                        ch,
                    )
                }

                "/chunked-oversize.png" -> {
                    // Absent Content-Length streaming paced 2 KiB chunks (total 256 KiB vs 4 KiB limit) -> must abort early.
                    val ch = ByteChannel(autoFlush = true)
                    val chunk = ByteArray(2 * 1024) { 0x42 }
                    launch(Dispatchers.IO) {
                        try {
                            for (i in 0 until 128) {
                                if (ch.isClosedForWrite || ch.isClosedForRead) break
                                ch.writeFully(chunk, 0, chunk.size)
                                ch.flush()
                                chunksWrittenBeforeAbort.incrementAndGet()
                                delay(5L)
                            }
                            ch.flushAndClose()
                        } catch (_: Throwable) {
                            // Upstream writer aborted when bounded reader cancelled the stream.
                        }
                    }
                    Triple(
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "image/png"),
                        ch,
                    )
                }

                "/lied-length.png" -> {
                    // Server claims Content-Length: 16 but streams limit + 512 bytes -> must abort.
                    val payload = ByteArray(limit.toInt() + 512) { 0x11 }
                    Triple(
                        HttpStatusCode.OK,
                        headersOf(
                            HttpHeaders.ContentType to listOf("image/webp"),
                            HttpHeaders.ContentLength to listOf("16"),
                        ),
                        ByteReadChannel(payload),
                    )
                }

                "/missing-ctype.png" -> {
                    Triple(
                        HttpStatusCode.OK,
                        headersOf(),
                        ByteReadChannel(ByteArray(32)),
                    )
                }

                "/redirect-1" -> {
                    val ch = ByteChannel(autoFlush = true)
                    redirectChannel.set(ch)
                    Triple(
                        HttpStatusCode.Found,
                        headersOf(HttpHeaders.Location, "https://cdn.example.com/chunked-ok.png"),
                        ch,
                    )
                }

                else -> Triple(HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/plain"), ByteReadChannel.Empty)
            }
        }

        val client = SafeRemoteMediaHttpClient.createWithEngine(
            engine = engine,
            resolvePublicIps = { listOf("93.184.216.34") },
            maxResponseBytes = limit,
        )
        try {
            // 1. Chunked / absent Content-Length within limit delivers exact bytes.
            val okBytes = client.get("https://cdn.example.com/chunked-ok.png").readRawBytes()
            assertContentEquals(expectedOkPayload, okBytes)

            fun hasStreamingLimitCause(err: Throwable): Boolean =
                generateSequence<Throwable>(err) { it.cause }.any { cause ->
                    cause is IllegalArgumentException && cause.message.orEmpty().contains("streaming limit")
                }

            // 2. Chunked / absent Content-Length exceeding limit aborts mid-stream without reading full 1 MiB.
            val oversizeErr = assertFailsWith<Throwable> {
                client.get("https://cdn.example.com/chunked-oversize.png").readRawBytes()
            }
            assertTrue(hasStreamingLimitCause(oversizeErr), "Expected streaming limit IllegalArgumentException cause, got: $oversizeErr")
            assertTrue(
                chunksWrittenBeforeAbort.get() < 32,
                "Oversized chunked stream must abort early (wrote ${chunksWrittenBeforeAbort.get()} x 2 KiB of 128)",
            )

            // 2b. Streaming prepareGet().execute { } (Coil's fetch path) also aborts early.
            chunksWrittenBeforeAbort.set(0)
            val streamingOversizeErr = assertFailsWith<Throwable> {
                client.prepareGet("https://cdn.example.com/chunked-oversize.png").execute { response ->
                    response.readRawBytes()
                }
            }
            assertTrue(
                hasStreamingLimitCause(streamingOversizeErr),
                "Expected streaming limit IllegalArgumentException cause on prepareGet, got: $streamingOversizeErr",
            )
            assertTrue(
                chunksWrittenBeforeAbort.get() < 32,
                "Oversized streaming prepareGet must abort early (wrote ${chunksWrittenBeforeAbort.get()} x 2 KiB of 128)",
            )

            // 3. Lied Content-Length header still fails closed at the streaming ceiling.
            val liedErr = assertFailsWith<Throwable> {
                client.get("https://cdn.example.com/lied-length.png").readRawBytes()
            }
            assertTrue(hasStreamingLimitCause(liedErr), "Expected streaming limit IllegalArgumentException cause, got: $liedErr")

            // 4. Missing Content-Type fails closed.
            assertFailsWith<IllegalArgumentException> {
                client.get("https://cdn.example.com/missing-ctype.png").readRawBytes()
            }

            // 5. Redirect succeeds and cancels the intermediate redirect response body.
            val redirectedBytes = client.get("https://cdn.example.com/redirect-1").readRawBytes()
            assertContentEquals(expectedOkPayload, redirectedBytes)
            val closedRedirect = assertNotNull(redirectChannel.get())
            assertTrue(
                closedRedirect.isClosedForRead && closedRedirect.isClosedForWrite,
                "Intermediate redirect response body must be cancelled",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `safe remote media client fails closed when default ProxySelector returns non-DIRECT proxy`(): Unit = runBlocking {
        val originalSelector = ProxySelector.getDefault()
        val trapProxyConnections = AtomicInteger(0)
        val dnsCalls = AtomicInteger(0)
        val trapServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val trapProxyAddr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), trapServer.localPort)
        val trapJob = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val sock = trapServer.accept()
                    trapProxyConnections.incrementAndGet()
                    sock.close()
                }
            } catch (_: IOException) {
                // Server closed in finally.
            }
        }
        val selectedProxies = AtomicReference<List<Proxy>>(listOf(Proxy.NO_PROXY))
        val testSelector = object : ProxySelector() {
            override fun select(uri: URI?): MutableList<Proxy> = selectedProxies.get().toMutableList()
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        ProxySelector.setDefault(testSelector)
        val client = SafeRemoteMediaHttpClient.create(
            resolvePublicIps = { host ->
                dnsCalls.incrementAndGet()
                if (host == "empty.example.com") emptyList() else listOf("93.184.216.34")
            },
        )
        try {
            // 1. Single HTTP system proxy -> must fail closed before DNS or socket connect (never contact proxy).
            selectedProxies.set(listOf(Proxy(Proxy.Type.HTTP, trapProxyAddr)))
            val httpProxyErr = assertFailsWith<IllegalArgumentException> {
                client.get("https://cdn.example.com/photo.png")
            }
            assertTrue(httpProxyErr.message.orEmpty().contains("proxy", ignoreCase = true))
            assertEquals(0, dnsCalls.get(), "Blocked system proxy must fail before DNS lookup")
            assertEquals(0, trapProxyConnections.get(), "Client must never connect to system proxy")

            // 2. Multi-entry list [DIRECT, HTTP] (which Ktor CIO lookupGlobalProxy treats as non-null) -> must fail closed.
            selectedProxies.set(listOf(Proxy.NO_PROXY, Proxy(Proxy.Type.HTTP, trapProxyAddr)))
            assertFailsWith<IllegalArgumentException> {
                client.get("https://cdn.example.com/photo.png")
            }
            assertEquals(0, dnsCalls.get())
            assertEquals(0, trapProxyConnections.get())

            // 3. Single SOCKS proxy -> must fail closed.
            selectedProxies.set(listOf(Proxy(Proxy.Type.SOCKS, trapProxyAddr)))
            assertFailsWith<IllegalArgumentException> {
                client.get("https://cdn.example.com/photo.png")
            }
            assertEquals(0, dnsCalls.get())
            assertEquals(0, trapProxyConnections.get())

            // 4. Single DIRECT proxy -> passes proxy check and invokes pinned CIO dnsResolver.
            selectedProxies.set(listOf(Proxy.NO_PROXY))
            assertFailsWith<IllegalArgumentException> {
                client.get("https://empty.example.com/photo.png")
            }
            assertEquals(1, dnsCalls.get(), "DIRECT proxy must reach pinned CIO dnsResolver")
            assertEquals(0, trapProxyConnections.get())
        } finally {
            client.close()
            ProxySelector.setDefault(originalSelector)
            trapJob.cancel()
            runCatching { trapServer.close() }
        }
    }

    @Test
    fun `R11 - configured RFC 6052 network-specific NAT64 prefixes and ISATAP DNS answers are blocked`(): Unit = runBlocking {
        try {
            // Configure multiple RFC 6052 prefix lengths (/96, /64, /48, /32).
            RemoteMediaPolicy.setNat64Prefixes(
                listOf(
                    "2001:67c:2b0:db32::/96",
                    "2001:67c:2b0:db33::/64",
                    "2001:67c:2b1::/48",
                    "2001:67d::/32",
                )
            )

            // Embedded private/loopback/metadata IPv4 under each configured NSP must be blocked.
            val blockedNat64Urls = listOf(
                // /96: 127.0.0.1 (7f00:0001) and 169.254.169.254 (a9fe:a9fe)
                "https://[2001:67c:2b0:db32::127.0.0.1]/img.png",
                "https://[2001:67c:2b0:db32::169.254.169.254]/latest/meta-data",
                // /64: byte 8 = 0x00 (u), bytes 9..12 = 10.0.0.1 (0a 00 00 01) -> :000a:0000:0100:0000
                "https://[2001:67c:2b0:db33:000a:0000:0100:0000]/img.png",
                // /48: bytes 6..7 = 192.168 (c0a8), byte 8 = 0x00, bytes 9..10 = 1.1 (01 01) -> :c0a8:0001:0100::
                "https://[2001:67c:2b1:c0a8:0001:0100::]/img.png",
                // /32: bytes 4..7 = 127.0.0.1 (7f00:0001)
                "https://[2001:67d:7f00:0001::]/img.png",
            )
            for (url in blockedNat64Urls) {
                assertNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull(url), "Expected NSP NAT64 URL to be blocked: $url")
            }

            // Public IPv4 (8.8.8.8 = 0808:0808) embedded under the same configured prefixes remains allowed.
            assertEquals(
                "https://[2001:67c:2b0:db32::8.8.8.8]/img.png",
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::8.8.8.8]/img.png"),
            )
            assertEquals(
                "https://[2001:67c:2b0:db33:0008:0808:0800:0000]/img.png",
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db33:0008:0808:0800:0000]/img.png"),
            )

            // RFC 7050 prefix detection from ipv4only.arpa (192.0.0.170 = c000:00aa).
            val detected = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(
                listOf(
                    "2001:67c:2b0:db32::192.0.0.170",
                    "2001:67c:2b0:db33:00c0:0000:aa00:0000",
                )
            )
            assertEquals(2, detected.size)
            assertEquals(96, detected[0].prefixLengthBits)
            assertEquals(64, detected[1].prefixLengthBits)

            // Resolved DNS AAAA records returning ISATAP or configured NSP private IPv4 fail closed.
            val client = SafeRemoteMediaHttpClient.create(
                resolvePublicIps = { host ->
                    when (host) {
                        "isatap-rebind.example.com" -> listOf("2001:4860::200:5efe:127.0.0.1")
                        "nsp-nat64-rebind.example.com" -> listOf("2001:67c:2b0:db32::169.254.169.254")
                        else -> listOf("93.184.216.34")
                    }
                },
            )
            try {
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://isatap-rebind.example.com/photo.png")
                }
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://nsp-nat64-rebind.example.com/photo.png")
                }
            } finally {
                client.close()
            }
        } finally {
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `M4 - production SafeRemoteMediaHttpClient auto-detects RFC 7050 NAT64 prefixes and retains them across transient DNS errors`(): Unit = runBlocking {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            resetNat64RefreshStateForTest()

            // Simulate an IPv6-only network whose ipv4only.arpa resolves under a /96 NSP.
            var arpaAnswer: List<String>? = listOf("2001:67c:2b0:db32::192.0.0.170")
            resolveIpv4OnlyArpaForTest = { arpaAnswer }

            // No manual setNat64Prefixes call: SafeRemoteMediaHttpClient must auto-detect on request.
            val client = SafeRemoteMediaHttpClient.create(
                resolvePublicIps = { host ->
                    when (host) {
                        "auto-nsp-rebind.example.com" -> listOf("2001:67c:2b0:db32::169.254.169.254")
                        else -> listOf("93.184.216.34")
                    }
                },
            )
            try {
                // 1. Literal IPv6 URL under auto-detected NSP embedding loopback IPv4 is blocked.
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://[2001:67c:2b0:db32::127.0.0.1]/img.png")
                }
                assertEquals(1, RemoteMediaPolicy.currentNat64Prefixes().size)
                assertEquals(96, RemoteMediaPolicy.currentNat64Prefixes().single().prefixLengthBits)

                // 2. DNS-resolved AAAA under the same auto-detected NSP embedding metadata IPv4 is blocked.
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://auto-nsp-rebind.example.com/img.png")
                }

                // 3. Transient DNS failure (null) MUST preserve previously detected prefixes.
                arpaAnswer = null
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertEquals(1, RemoteMediaPolicy.currentNat64Prefixes().size)
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"),
                    "Transient DNS error must not clear active NAT64 protection",
                )

                // 4. Definitive non-NAT64 answer (empty IPv6 list) clears stale auto-detected prefixes
                //    while leaving any manually configured prefixes untouched.
                RemoteMediaPolicy.setNat64Prefixes(listOf("2001:67c:2b0:db33::/64"))
                arpaAnswer = emptyList()
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertEquals(1, RemoteMediaPolicy.currentNat64Prefixes().size)
                assertEquals(64, RemoteMediaPolicy.currentNat64Prefixes().single().prefixLengthBits)
            } finally {
                client.close()
            }
        } finally {
            resetNat64RefreshStateForTest()
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `M4 - RFC 7050 duplicate-WKA retains all matching candidates including dual-prefix coexistence`() {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()

            // 1. Dual-prefix coexistence (P1 #4): a /96 prefix confirmed by BOTH WKAs (170 & 171)
            //    paired with a /32 prefix sharing WKA octets in a single address MUST retain BOTH
            //    the /96 and /32 prefixes so /32-embedded loopback cannot bypass SSRF validation.
            val dualPrefix = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(
                listOf(
                    "2001:67d:c000:aa:0:0:c000:aa",
                    "2001:67d:c000:aa:0:0:c000:ab",
                )
            )
            assertEquals(
                setOf(32, 96),
                dualPrefix.map { it.prefixLengthBits }.toSet(),
                "Dual-prefix network must retain both /96 and /32 candidate prefixes",
            )
            RemoteMediaPolicy.setDetectedNat64Prefixes(dualPrefix)
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67d:7f00:0001::]/img.png"),
                "Loopback IPv4 embedded under /32 NAT64 prefix must be blocked even when /96 has both WKAs",
            )

            // 2. Single ambiguous address with NO companion WKA: must fail safe by blocking all
            //    matching candidate prefix lengths (/32 AND /96).
            val failSafe = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(
                listOf("2001:67d:c000:aa:0:0:c000:aa")
            )
            assertEquals(setOf(32, 96), failSafe.map { it.prefixLengthBits }.toSet())
            RemoteMediaPolicy.setDetectedNat64Prefixes(failSafe)
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67d:7f00:0001::]/img.png"),
                "Fail-safe duplicate-WKA detection must still block loopback under /32",
            )
        } finally {
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `M4 - concurrent JVM NAT64 refreshes never let an older generation overwrite newer prefixes`(): Unit = runBlocking {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            resetNat64RefreshStateForTest()

            val olderStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseOlder = kotlinx.coroutines.CompletableDeferred<Unit>()
            val callCount = AtomicInteger(0)

            resolveIpv4OnlyArpaForTest = {
                if (callCount.incrementAndGet() == 1) {
                    olderStarted.complete(Unit)
                    releaseOlder.await()
                    // Stale network A (/96 prefix 2001:67c:2b0:aaaa::/96)
                    listOf("2001:67c:2b0:aaaa::192.0.0.170")
                } else {
                    // Newer network B (/96 prefix 2001:67c:2b0:bbbb::/96)
                    listOf("2001:67c:2b0:bbbb::192.0.0.170")
                }
            }

            val olderJob = launch(Dispatchers.Default) {
                refreshPlatformNat64PrefixesIfStale(force = true)
            }
            olderStarted.await()

            // Newer refresh starts and finishes while older refresh is suspended on DNS.
            refreshPlatformNat64PrefixesIfStale(force = true)
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:bbbb::127.0.0.1]/img.png"),
                "Newer network B prefix must be active immediately",
            )

            // Now let the slower older refresh return: generation fence must discard it.
            releaseOlder.complete(Unit)
            olderJob.join()

            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:bbbb::127.0.0.1]/img.png"),
                "Stale older refresh must NOT overwrite newer network B prefix",
            )
            assertNotNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:aaaa::127.0.0.1]/img.png"),
                "Discarded older network A prefix must NOT replace newer network B prefix",
            )
        } finally {
            resetNat64RefreshStateForTest()
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }
}
