package mobi.giza.compose.network

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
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
import mobi.giza.compose.text.content.ContentParser
import mobi.giza.compose.text.content.ContentSegment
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
    fun `remote media preferences keep post media tap-to-load and enable profile avatars by default`() {
        RemoteMediaPolicy.resetPreferences()
        try {
            val prefs = RemoteMediaPolicy.preferences.value
            assertFalse(prefs.autoLoadPostMedia)
            assertTrue(prefs.autoLoadProfileAvatars)

            RemoteMediaPolicy.setAutoLoadProfileAvatars(false)
            assertFalse(RemoteMediaPolicy.preferences.value.autoLoadProfileAvatars)
        } finally {
            RemoteMediaPolicy.resetPreferences()
        }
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

                // 4. Empty AAAA answer for ipv4only.arpa MUST preserve active auto-detected NAT64
                //    prefixes (failing safe rather than clearing DNS64 protection on NODATA).
                RemoteMediaPolicy.setNat64Prefixes(listOf("2001:67c:2b0:db33::/64"))
                arpaAnswer = emptyList()
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertEquals(
                    setOf(64, 96),
                    RemoteMediaPolicy.currentNat64Prefixes().map { it.prefixLengthBits }.toSet(),
                    "Empty AAAA answer must NOT clear previously detected DNS64 prefixes",
                )
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"),
                    "Detected /96 NAT64 prefix must remain enforced across empty AAAA answers",
                )

                // 5. Authoritative IPv4-only RFC 7050 WKA answer (192.0.0.170 / 192.0.0.171 with zero
                //    synthesized AAAA records) proves non-DNS64 resolution and clears stale auto-detected
                //    prefixes while preserving manually configured prefixes.
                arpaAnswer = listOf("192.0.0.170", "192.0.0.171")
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
    fun `M4 - RFC 6052 zero-suffix validation avoids bogus shorter-prefix over-blocking while preserving dual-prefix coexistence`() {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()

            // 1. A /96 NAT64 prefix whose upper 32..64 bits happen to contain c000:00aa MUST detect
            //    ONLY /96 (NOT bogus /32), because bytes 8..15 are non-zero in the /96 answers
            //    (RFC 6052 §2.2 requires trailing suffix bits after embedded IPv4 to be zero).
            val slash96Only = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(
                listOf(
                    "2001:67d:c000:aa:0:0:c000:aa",
                    "2001:67d:c000:aa:0:0:c000:ab",
                )
            )
            assertEquals(
                setOf(96),
                slash96Only.map { it.prefixLengthBits }.toSet(),
                "RFC 6052 zero-suffix validation must reject bogus shorter /32 match on /96 synthesized AAAA",
            )
            RemoteMediaPolicy.setDetectedNat64Prefixes(slash96Only)
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67d:c000:aa::127.0.0.1]/img.png"),
                "Loopback under actual /96 prefix must be blocked",
            )
            assertNotNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67d:7f00:0001::1]/img.png"),
                "Unrelated /32 IPv6 host with non-zero suffix must not be over-blocked by /96 prefix",
            )

            // 2. True dual-prefix network returning valid RFC 6052 /96 AND zero-suffixed /32 AAAA
            //    records retains BOTH /96 and /32 prefixes and blocks loopback under both.
            val trueDualPrefix = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(
                listOf(
                    "2001:67d:c000:aa:0:0:c000:aa",
                    "2001:67d:c000:aa:0:0:c000:ab",
                    "2001:67d:c000:aa::",
                    "2001:67d:c000:ab::",
                )
            )
            assertEquals(
                setOf(32, 96),
                trueDualPrefix.map { it.prefixLengthBits }.toSet(),
                "True dual-prefix network with RFC 6052 zero-suffixed /32 AAAA must retain both /32 and /96",
            )
            RemoteMediaPolicy.setDetectedNat64Prefixes(trueDualPrefix)
            assertNull(
                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67d:7f00:0001::]/img.png"),
                "Loopback IPv4 embedded under valid /32 NAT64 prefix must be blocked",
            )
        } finally {
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `M4 residual - unverified NAT64 state fails closed on non-WKP IPv6 literals and AAAA answers when ipv4only arpa fails`(): Unit = runBlocking {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            resetNat64RefreshStateForTest()
            var arpaAnswer: List<String>? = null
            resolveIpv4OnlyArpaForTest = { arpaAnswer }

            val client = SafeRemoteMediaHttpClient.create(
                resolvePublicIps = { host ->
                    when (host) {
                        "unverified-v6.example.com" -> listOf("2001:67c:2b0:db32::a9fe:a9fe")
                        "wkp-loopback.example.com" -> listOf("64:ff9b::127.0.0.1")
                        else -> listOf("93.184.216.34")
                    }
                },
            )
            try {
                // 1. ipv4only.arpa lookup fails (null) and OS/manual prefix is absent -> unverified state!
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())

                // Unconfigured NSP IPv6 literal and DNS AAAA fail closed instead of bypassing SSRF filtering!
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"),
                    "NSP IPv6 literal must fail closed when NAT64 prefix state is unverified",
                )
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2606:4700:4700::1111]/img.png"),
                    "Non-WKP IPv6 literal must fail closed when NAT64 prefix state is unverified",
                )
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://unverified-v6.example.com/img.png")
                }

                // Public IPv4 literal and well-known 64:ff9b::/96 with public IPv4 remain valid, while 64:ff9b::loopback is blocked.
                assertNotNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://93.184.216.34/img.png"))
                assertNotNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[64:ff9b::8.8.8.8]/img.png"))
                assertNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[64:ff9b::127.0.0.1]/img.png"))
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://wkp-loopback.example.com/img.png")
                }

                // 2. Empty AAAA answer without authoritative IPv4 WKA ALSO remains unverified and fails closed.
                arpaAnswer = emptyList()
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://unverified-v6.example.com/img.png")
                }

                // 3. Authoritative IPv4-only WKA (192.0.0.170 / 192.0.0.171 with zero AAAA) proves ONLY
                //    absence of DNS64 synthesis — NOT absence of a routed stateful NAT64 NSP (Kimi-P1 #4).
                //    With no manual/OS/DNS64 prefix configured, isNat64ProtectionVerified() MUST remain
                //    false so literal NSP IPv6 URLs and attacker-supplied AAAA records still fail closed,
                //    while public IPv4 and validated 64:ff9b::/96 continue working.
                arpaAnswer = listOf("192.0.0.170", "192.0.0.171")
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"),
                    "Stateful NAT64 NSP literal must stay blocked after A-only WKA answer when no prefix is known",
                )
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2606:4700:4700::1111]/img.png"),
                    "Non-WKP IPv6 literal must stay blocked when no NAT64 prefix is known",
                )
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://unverified-v6.example.com/img.png")
                }
                assertNotNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://93.184.216.34/img.png"))
                assertNotNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[64:ff9b::8.8.8.8]/img.png"))

                // 4. Once an explicit NAT64 prefix IS detected (via DNS64 AAAA or manual/OS prefix),
                //    isNat64ProtectionVerified() becomes true: non-NAT64 public IPv6 is allowed while
                //    private IPv4 embedded under the detected NAT64 prefix is blocked!
                arpaAnswer = listOf(
                    "2001:67c:2b0:db32::192.0.0.170",
                    "2001:67c:2b0:db32::192.0.0.171",
                )
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(RemoteMediaPolicy.isNat64ProtectionVerified())
                assertNotNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2606:4700:4700::1111]/img.png"))
                assertNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"))
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://unverified-v6.example.com/img.png")
                }

                // 5. Kimi-P1 #5: Roaming from DNS64-verified network A (2001:67c:2b0:db32::/96) to an
                //    unknown network where ipv4only.arpa returns empty AAAA OR fails/times out (null):
                //    previously detected prefix A MUST stay in the blocklist (currentNat64Prefixes()),
                //    AND isNat64ProtectionVerified() MUST become false so an attacker-controlled AAAA
                //    under a new unknown NSP (2001:67c:2b0:9999::127.0.0.1) FAILS CLOSED!
                arpaAnswer = emptyList()
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertEquals(1, RemoteMediaPolicy.currentNat64Prefixes().size)
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:db32::127.0.0.1]/img.png"),
                    "Stale DNS64 prefix must stay in blocklist on empty AAAA",
                )
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:9999::127.0.0.1]/img.png"),
                    "New unknown NSP IPv6 literal must fail closed when discovery did not verify current network",
                )
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://unverified-v6.example.com/img.png")
                }

                // Re-verify DNS64 prefix A, then simulate DNS timeout (`null`): again prefix A stays in
                // blocklist while isNat64ProtectionVerified() resets to false.
                arpaAnswer = listOf("2001:67c:2b0:db32::192.0.0.170")
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(RemoteMediaPolicy.isNat64ProtectionVerified())
                arpaAnswer = null
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertEquals(1, RemoteMediaPolicy.currentNat64Prefixes().size)
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
                assertNull(
                    RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:9999::127.0.0.1]/img.png"),
                    "New unknown NSP IPv6 literal must fail closed after DNS timeout",
                )

                // 6. Moving back to an IPv4-only network (A-only 192.0.0.170 / 192.0.0.171) clears the
                //    stale DNS64 prefix AND keeps isNat64ProtectionVerified() false.
                arpaAnswer = listOf("192.0.0.170", "192.0.0.171")
                refreshPlatformNat64PrefixesIfStale(force = true)
                assertTrue(RemoteMediaPolicy.currentNat64Prefixes().isEmpty())
                assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
            } finally {
                client.close()
            }
        } finally {
            resetNat64RefreshStateForTest()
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

    @Test
    fun `Kimi-P1 5 - JVM client reproves ipv4only arpa per fetch on sub-TTL network roam and fails closed`(): Unit = runBlocking {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            resetNat64RefreshStateForTest()

            var arpaAnswer: List<String>? = listOf("2001:67c:2b0:db32::192.0.0.170")
            resolveIpv4OnlyArpaForTest = { arpaAnswer }

            val client = SafeRemoteMediaHttpClient.create(
                resolvePublicIps = { host ->
                    when (host) {
                        "roam-unknown-nsp.example.com" -> listOf("2001:67c:2b0:9999::127.0.0.1")
                        else -> listOf("2001:67c:2b0:9999::127.0.0.1")
                    }
                },
            )
            try {
                // 1. Initial fetch on verified DNS64 network A proves network A (but blocks embedded loopback under prefix A).
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://[2001:67c:2b0:db32::127.0.0.1]/img.png")
                }
                assertTrue(RemoteMediaPolicy.isNat64ProtectionVerified())

                // 2. Immediately (< 1s, well inside 60s TTL, WITHOUT calling force=true) roam to a
                //    different network where ipv4only.arpa fails/returns empty AAAA.
                //    Because JVM has no OS roam monitor, SafeRemoteMediaHttpClient must NOT trust a
                //    60s cached affirmative state: the next fetch reproves ipv4only.arpa, invalidates
                //    current-network verification, and fails closed on unknown NSP AAAA!
                arpaAnswer = emptyList()
                assertFailsWith<IllegalArgumentException> {
                    client.get("https://roam-unknown-nsp.example.com/img.png")
                }
                assertTrue(
                    !RemoteMediaPolicy.isNat64ProtectionVerified(),
                    "Sub-TTL roam on JVM must clear NAT64 verification when ipv4only.arpa stops proving the network",
                )
            } finally {
                client.close()
            }
        } finally {
            resetNat64RefreshStateForTest()
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `Low-2 - concurrent NAT64 snapshot transitions never expose torn prefix vs verified state`(): Unit = runBlocking {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            resetNat64RefreshStateForTest()

            val prefixA = assertNotNull(RemoteMediaPolicy.parseNat64PrefixOrNull("2001:67c:2b0:aaaa::/96"))
            val embeddedLoopbackA = "2001:67c:2b0:aaaa::127.0.0.1"
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>(null)

            val writer = launch(Dispatchers.IO) {
                try {
                    repeat(5_000) {
                        RemoteMediaPolicy.setDetectedNat64Prefixes(listOf(prefixA), verifiedForCurrentNetwork = true)
                        RemoteMediaPolicy.invalidateDetectedNat64Verification()
                        RemoteMediaPolicy.clearNat64Prefixes()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.set(true)
                }
            }

            val readers = List(4) {
                launch(Dispatchers.Default) {
                    try {
                        while (!done.get()) {
                            // Under single-snapshot publication, whether prefixA is verified or cleared/invalidated,
                            // an IPv6 literal with embedded loopback under prefixA must ALWAYS fail closed.
                            assertTrue(
                                RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(embeddedLoopbackA),
                                "Torn (prefixes, verified) state allowed NAT64-embedded loopback IPv6 literal",
                            )
                            assertNull(
                                RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[$embeddedLoopbackA]/img.png"),
                                "validateRemoteMediaUrlOrNull allowed NAT64-embedded loopback during transition",
                            )
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            }

            writer.join()
            readers.forEach { it.join() }
            failure.get()?.let { throw it }
        } finally {
            resetNat64RefreshStateForTest()
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    @Test
    fun `NAT64 snapshot defensively copies prefixBytes on publish and read`() {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()

            // 1. Mutating caller-supplied prefixBytes after setDetectedNat64Prefixes must not affect snapshot.
            val detectedSource = assertNotNull(RemoteMediaPolicy.parseNat64PrefixOrNull("2001:67c:2b0:aaaa::/96"))
            val expectedDetectedBytes = detectedSource.prefixBytes.copyOf()
            RemoteMediaPolicy.setDetectedNat64Prefixes(listOf(detectedSource), verifiedForCurrentNetwork = true)
            detectedSource.prefixBytes.fill(0)

            assertTrue(RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost("2001:67c:2b0:aaaa::127.0.0.1"))
            assertNull(RemoteMediaPolicy.validateRemoteMediaUrlOrNull("https://[2001:67c:2b0:aaaa::127.0.0.1]/img.png"))

            // 2. Mutating caller-supplied prefixBytes after setNat64Prefixes(List) must not affect manual list.
            val manualSource = assertNotNull(RemoteMediaPolicy.parseNat64PrefixOrNull("2001:db8:1::/96"))
            val expectedManualBytes = manualSource.prefixBytes.copyOf()
            RemoteMediaPolicy.setNat64Prefixes(listOf(manualSource))
            manualSource.prefixBytes.fill(0x55)

            assertTrue(RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost("2001:db8:1::127.0.0.1"))

            // 3. Mutating ByteArray elements returned by currentNat64Prefixes() must not alter internal state.
            val readFirst = RemoteMediaPolicy.currentNat64Prefixes()
            assertEquals(2, readFirst.size)
            readFirst.forEach { it.prefixBytes.fill(0x7f.toByte()) }

            val readSecond = RemoteMediaPolicy.currentNat64Prefixes()
            assertEquals(2, readSecond.size)
            assertContentEquals(expectedManualBytes, readSecond[0].prefixBytes)
            assertContentEquals(expectedDetectedBytes, readSecond[1].prefixBytes)
            assertTrue(RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost("2001:67c:2b0:aaaa::127.0.0.1"))
            assertTrue(RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost("2001:db8:1::127.0.0.1"))
        } finally {
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }

    /** Found in review of the files branch: a Blossom upload is an authorized PUT with a body. */
    @Test
    fun `a redirect to another origin carries no credentials - and no upload`(): Unit = runBlocking {
        val seen = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String?>>()
        val engine = ScriptedHttpEngine { req ->
            seen += (req.url.host + req.url.encodedPath) to req.headers[HttpHeaders.Authorization]
            when (req.url.encodedPath) {
                "/upload", "/elsewhere" -> Triple(
                    HttpStatusCode.TemporaryRedirect,
                    headersOf(HttpHeaders.Location, "https://other.example.net/took-it"),
                    ByteReadChannel.Empty,
                )
                "/same" -> Triple(
                    HttpStatusCode.TemporaryRedirect,
                    headersOf(HttpHeaders.Location, "https://blossom.example.com/landed"),
                    ByteReadChannel.Empty,
                )
                else -> Triple(HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"), ByteReadChannel(ByteArray(4)))
            }
        }
        val client = SafeRemoteMediaHttpClient.createWithEngine(engine = engine, resolvePublicIps = { listOf("93.184.216.34") })
        try {
            assertFailsWith<IllegalArgumentException> {
                client.put("https://blossom.example.com/upload") {
                    header(HttpHeaders.Authorization, "Nostr secret")
                    setBody(ByteArray(8))
                }
            }
            assertTrue(seen.none { it.first.startsWith("other.example.net") }, "the upload followed a redirect to another origin")

            seen.clear()
            client.get("https://blossom.example.com/elsewhere") { header(HttpHeaders.Authorization, "Nostr secret") }
            assertEquals(listOf("blossom.example.com/elsewhere" to "Nostr secret", "other.example.net/took-it" to null), seen.toList())

            seen.clear()
            client.put("https://blossom.example.com/same") {
                header(HttpHeaders.Authorization, "Nostr secret")
                setBody(ByteArray(8))
            }
            assertEquals("Nostr secret", seen.last().second, "a redirect within one origin keeps the authorization")
        } finally {
            client.close()
        }
    }

    @Test
    fun `filterValidatedRemoteMediaIps allows dual-stack IPv4 fallback while failing closed on private and IPv6-only hosts`() {
        try {
            RemoteMediaPolicy.clearNat64Prefixes()
            assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())

            // Dual-stack CDN host on unverified (normal IPv4) network drops unverified IPv6, keeps public IPv4.
            assertEquals(
                listOf("104.21.10.20"),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "2606:4700:3030::6815:a14"),
                ),
            )
            // IPv6-only host still fails closed when NAT64 prefix verification is unavailable.
            assertEquals(
                emptyList(),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("2606:4700:3030::6815:a14"),
                ),
            )
            // Dual-record SSRF rejects the entire host.
            assertEquals(
                emptyList(),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "127.0.0.1"),
                ),
            )
            assertEquals(
                emptyList(),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "::1"),
                ),
            )
            assertEquals(
                emptyList(),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "64:ff9b::127.0.0.1"),
                ),
            )

            // Stale/known NAT64 prefix while unverified still rejects the entire host for embedded private IPv4.
            val nat64Prefix = assertNotNull(RemoteMediaPolicy.parseNat64PrefixOrNull("2001:67c:2b0:db32::/96"))
            RemoteMediaPolicy.setDetectedNat64Prefixes(listOf(nat64Prefix), verifiedForCurrentNetwork = false)
            assertTrue(!RemoteMediaPolicy.isNat64ProtectionVerified())
            assertEquals(
                emptyList(),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "2001:67c:2b0:db32::127.0.0.1"),
                ),
            )

            // Verified NAT64 network allows both public IPv4 and public IPv6.
            RemoteMediaPolicy.setDetectedNat64Prefixes(listOf(nat64Prefix), verifiedForCurrentNetwork = true)
            assertTrue(RemoteMediaPolicy.isNat64ProtectionVerified())
            assertEquals(
                listOf("104.21.10.20", "2606:4700:3030::6815:a14"),
                RemoteMediaPolicy.filterValidatedRemoteMediaIps(
                    listOf("104.21.10.20", "2606:4700:3030::6815:a14"),
                ),
            )
        } finally {
            RemoteMediaPolicy.clearNat64Prefixes()
        }
    }
}
