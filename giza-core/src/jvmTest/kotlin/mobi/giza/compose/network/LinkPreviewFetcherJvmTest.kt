package mobi.giza.compose.network

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.measureTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.ImageHeaders
import mobi.giza.compose.nostr.LinkPreviews
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/** docs/link-previews.md, Phase 2: the fetcher behind the real hardened clients. */
class LinkPreviewFetcherJvmTest {

    @OptIn(InternalAPI::class)
    private class ScriptedHttpEngine(
        private val responder: suspend (HttpRequestData) -> Triple<HttpStatusCode, Headers, ByteReadChannel>,
    ) : HttpClientEngineBase("scripted-link-preview-test") {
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

    private class Site {
        val requests = ConcurrentLinkedQueue<HttpRequestData>()
        val routes = HashMap<String, () -> Triple<HttpStatusCode, Headers, ByteReadChannel>>()

        fun html(path: String, body: String, contentType: String = "text/html; charset=utf-8") {
            routes[path] = { Triple(HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType), ByteReadChannel(body.encodeToByteArray())) }
        }

        fun bytes(path: String, body: ByteArray, contentType: String) {
            routes[path] = { Triple(HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType), ByteReadChannel(body)) }
        }

        val engine = ScriptedHttpEngine { request ->
            requests += request
            val key = request.url.encodedPathAndQuery
            routes[key]?.invoke()
                ?: Triple(HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/html"), ByteReadChannel.Empty)
        }
    }

    private var clock = Instant.fromEpochSeconds(1_766_361_600L)

    private fun fetcher(site: Site, thumbnails: ThumbnailEncoder = platformThumbnailEncoder()) = LinkPreviewFetcher(
        pageClient = SafeRemoteMediaHttpClient.createWithEngine(
            engine = site.engine,
            resolvePublicIps = { listOf("93.184.216.34") },
            maxResponseBytes = RemoteMediaPolicy.MAX_PAGE_RESPONSE_BYTES,
            hasDisallowedSystemProxy = { false },
            refreshNat64Prefixes = {},
            isAllowedContentType = RemoteMediaPolicy::isAllowedPageContentType,
            truncateAtLimit = true,
        ),
        imageClient = SafeRemoteMediaHttpClient.createWithEngine(
            engine = site.engine,
            resolvePublicIps = { listOf("93.184.216.34") },
            maxResponseBytes = RemoteMediaPolicy.MAX_PREVIEW_IMAGE_RESPONSE_BYTES,
            hasDisallowedSystemProxy = { false },
            refreshNat64Prefixes = {},
        ),
        thumbnails = thumbnails,
        now = { clock },
    )

    /**
     * Flat blocks of colour, the way a cover image is mostly flat areas and edges. Busy enough
     * that the first quality does not fit; random noise at every pixel never would, and is not
     * what a page's image looks like.
     */
    private fun picture(width: Int, height: Int, format: EncodedImageFormat = EncodedImageFormat.PNG): ByteArray {
        val random = Random(7)
        return Surface.makeRasterN32Premul(width, height).use { surface ->
            val paint = Paint()
            for (y in 0 until height step 40) for (x in 0 until width step 40) {
                paint.color = random.nextInt() or (0xFF shl 24)
                surface.canvas.drawRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), 40f, 40f), paint)
            }
            surface.makeImageSnapshot().encodeToData(format, 95)!!.bytes
        }
    }

    private val articleHead = """
        <!doctype html>
        <html><head>
        <!-- <meta property="og:title" content="A commented-out title"> -->
        <script>var s = '<meta property="og:title" content="From a script">';</script>
        <title>Fallback &amp; title</title>
        <meta property="og:title" content="The &quot;real&quot; title &#8212; with &#x1F600;">
        <meta property="og:title" content="A second og:title that loses">
        <meta name=description content=unquoted>
        <meta property="og:description" content="What the article says.">
        <meta property="og:image" content="/images/cover.png">
        <meta property="article:published_time" content="2026-12-01T09:30:00+02:00">
        </head><body><meta property="og:title" content="In the body"></body></html>
    """.trimIndent()

    @Test
    fun `reads Open Graph from the head, resolves the image and makes a thumbnail inside the budget`() = runBlocking<Unit> {
        val site = Site().apply {
            html("/article", articleHead)
            bytes("/images/cover.png", picture(1200, 630), "image/png")
        }
        val preview = assertNotNull(fetcher(site).fetch("https://example.com/article"))

        assertEquals("https://example.com/article", preview.url)
        assertEquals("The \"real\" title — with 😀", preview.title)
        assertEquals("What the article says.", preview.description)
        assertEquals(Instant.parse("2026-12-01T07:30:00Z").epochSeconds, preview.publishedAt)

        val image = assertNotNull(preview.image)
        assertEquals(ImageHeaders.JPEG, image.mime)
        assertTrue(image.bytes.size <= LinkPreviews.MAX_IMAGE_BYTES, "${image.bytes.size} bytes")
        assertTrue(maxOf(image.width, image.height) <= LinkPreviews.SENDER_MAX_IMAGE_EDGE)
        assertEquals(ImageHeaders.Size(image.width, image.height), ImageHeaders.sizeOf(image.bytes, ImageHeaders.JPEG))
        assertTrue(image.width > image.height, "the aspect ratio is kept")

        // What the fetcher made is what a receiver accepts.
        val tag = LinkPreviews.assembleTag(preview)
        val parsed = assertNotNull(LinkPreviews.parseTag(arrayOf(tag)))
        assertNotNull(LinkPreviews.acceptForMessage(parsed, "read https://example.com/article", clock.epochSeconds))
    }

    @Test
    fun `falls back to Twitter tags and then to the title element`() = runBlocking<Unit> {
        val site = Site().apply {
            html("/t", """<head><meta name="twitter:title" content="Tweeted"><meta name="twitter:description" content="Short"></head>""")
            html("/plain", """<HTML><HEAD><TITLE>  Only   a title </TITLE></HEAD>""")
            html("/none", """<head><meta name="description" content="No title anywhere"></head>""")
        }
        val fetcher = fetcher(site)
        assertEquals("Tweeted", fetcher.fetch("https://example.com/t")?.title)
        assertEquals("Short", fetcher.fetch("https://example.com/t")?.description)
        assertEquals("Only a title", fetcher.fetch("https://example.com/plain")?.title)
        assertNull(fetcher.fetch("https://example.com/none"), "no title, no preview")
    }

    @Test
    fun `decodes Latin-1 pages and refuses charsets it cannot decode`() = runBlocking<Unit> {
        val latin1 = "<head><title>Café</title></head>".toByteArray(Charsets.ISO_8859_1)
        val site = Site().apply {
            bytes("/latin", latin1, "text/html; charset=ISO-8859-1")
            bytes("/sniffed", "<head><meta charset=\"windows-1252\"><title>Café</title></head>".toByteArray(Charsets.ISO_8859_1), "text/html")
            bytes("/sjis", "<head><title>x</title></head>".encodeToByteArray(), "text/html; charset=Shift_JIS")
        }
        val fetcher = fetcher(site)
        assertEquals("Café", fetcher.fetch("https://example.com/latin")?.title)
        assertEquals("Café", fetcher.fetch("https://example.com/sniffed")?.title)
        assertNull(fetcher.fetch("https://example.com/sjis"))
    }

    @Test
    fun `refuses what is not a page, and pages behind a redirect to a private host`() = runBlocking<Unit> {
        val site = Site().apply {
            bytes("/image", picture(10, 10), "image/png")
            routes["/to-private"] = {
                Triple(HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://127.0.0.1/admin"), ByteReadChannel.Empty)
            }
        }
        val fetcher = fetcher(site)
        assertNull(fetcher.fetch("https://example.com/image"), "an image is not a page")
        assertNull(fetcher.fetch("https://example.com/missing"), "404")
        assertNull(fetcher.fetch("https://example.com/to-private"))
        assertTrue(site.requests.none { it.url.host == "127.0.0.1" }, "the private host was never contacted")
        assertNull(fetcher.fetch("http://example.com/article"), "http is never previewed")
        assertNull(fetcher.fetch("https://192.168.1.1/"))
        assertTrue(site.requests.none { it.url.protocol.name == "http" || it.url.host == "192.168.1.1" })
    }

    @Test
    fun `an image the client would not fetch, or cannot decode, leaves a preview without one`() = runBlocking<Unit> {
        val hugeHeader = ByteArray(64).also {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x01, 0x86.toByte(), 0xA0.toByte(), 0x00, 0x01, 0x86.toByte(), 0xA0.toByte()).copyInto(it)
        }
        val site = Site().apply {
            html("/private", """<head><title>T</title><meta property="og:image" content="https://127.0.0.1/x.png"></head>""")
            html("/data", """<head><title>T</title><meta property="og:image" content="data:image/png;base64,AAAA"></head>""")
            html("/script", """<head><title>T</title><meta property="og:image" content="javascript:alert(1)"></head>""")
            html("/bomb", """<head><title>T</title><meta property="og:image" content="/bomb.png"></head>""")
            bytes("/bomb.png", hugeHeader, "image/png")
            html("/svg", """<head><title>T</title><meta property="og:image" content="/logo.svg"></head>""")
            bytes("/logo.svg", "<svg xmlns='http://www.w3.org/2000/svg'/>".encodeToByteArray(), "image/svg+xml")
        }
        val fetcher = fetcher(site)
        for (path in listOf("/private", "/data", "/script", "/bomb", "/svg")) {
            val preview = assertNotNull(fetcher.fetch("https://example.com$path"), path)
            assertNull(preview.image, path)
        }
        assertTrue(site.requests.none { it.url.host == "127.0.0.1" })
    }

    @Test
    fun `re-encoding strips EXIF, GPS included`() = runBlocking<Unit> {
        val jpeg = picture(800, 600, EncodedImageFormat.JPEG)
        val exif = "Exif\u0000\u0000MM\u0000*GPSLatitude=51.5".encodeToByteArray()
        val segment = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((exif.size + 2) shr 8).toByte(), (exif.size + 2).toByte()) + exif
        val tagged = jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)
        assertTrue(String(tagged, Charsets.ISO_8859_1).contains("GPSLatitude"))

        assertNotNull(platformThumbnailEncoder().encode(jpeg), "the untagged picture")
        val image = assertNotNull(platformThumbnailEncoder().encode(tagged), "the tagged picture")
        val out = String(image.bytes, Charsets.ISO_8859_1)
        assertFalse(out.contains("Exif"))
        assertFalse(out.contains("GPS"))
    }

    @Test
    fun `asks for the page without saying who is asking`() = runBlocking<Unit> {
        val site = Site().apply { html("/article", articleHead) }
        fetcher(site, thumbnails = { null }).fetch("https://example.com/article")
        val request = site.requests.first()
        assertEquals(LinkPreviewFetcher.USER_AGENT, request.headers[HttpHeaders.UserAgent])
        assertFalse(LinkPreviewFetcher.USER_AGENT.contains("Giza", ignoreCase = true))
        for (header in listOf(HttpHeaders.Cookie, HttpHeaders.Referrer, HttpHeaders.AcceptLanguage)) {
            assertNull(request.headers[header], header)
        }
    }

    @Test
    fun `stops reading at the end of the head`() = runBlocking<Unit> {
        // 1 MiB after </head>: past the page client's 512 KiB ceiling, so reading on would fail.
        val body = "<head><title>Long page</title></head><body>" + "x".repeat(1024 * 1024) + "</body>"
        val site = Site().apply { html("/long", body) }
        assertEquals("Long page", fetcher(site).fetch("https://example.com/long")?.title)
    }

    @Test
    fun `hostile heads cost one bounded pass`() = runBlocking<Unit> {
        val site = Site().apply {
            html("/metas", "<head><title>Many</title>" + "<meta name=\"x\" content=\"y\">".repeat(10_000) + "</head>")
            html("/unclosed", "<head><title>Never closes</title>" + "<meta a='b'>".repeat(60_000))
            html("/quote", "<head><title>T</title><meta content=\"" + "q".repeat(400_000))
        }
        val fetcher = fetcher(site)
        val elapsed = measureTime {
            assertEquals("Many", fetcher.fetch("https://example.com/metas")?.title)
            // Past the ceiling with no </head>: what was read within it still counts.
            assertEquals("Never closes", fetcher.fetch("https://example.com/unclosed")?.title)
            fetcher.fetch("https://example.com/quote")
        }
        assertTrue(elapsed.inWholeMilliseconds < 5_000L, "took ${elapsed.inWholeMilliseconds}ms")
    }

    @Test
    fun `results are cached for a while, failures for less`() = runBlocking<Unit> {
        val site = Site().apply { html("/article", articleHead) }
        val fetcher = fetcher(site, thumbnails = { null })
        fetcher.fetch("https://example.com/article")
        fetcher.fetch("https://example.com/article")
        fetcher.fetch("https://example.com/gone")
        fetcher.fetch("https://example.com/gone")
        assertEquals(1, site.requests.count { it.url.encodedPath == "/article" })
        assertEquals(1, site.requests.count { it.url.encodedPath == "/gone" })

        clock += 3.minutes
        fetcher.fetch("https://example.com/article")
        fetcher.fetch("https://example.com/gone")
        assertEquals(1, site.requests.count { it.url.encodedPath == "/article" }, "15 minutes for a preview")
        assertEquals(2, site.requests.count { it.url.encodedPath == "/gone" }, "2 for a failure")
    }

    @Test
    fun `page head scanner details`() {
        val fields = PageHead.read("""<head><meta property='og:title' content='a "quoted" > title'><meta content="c" property="og:description"></head>""")
        assertEquals("a \"quoted\" > title", fields.title)
        assertEquals("c", fields.description)
        assertEquals("&unknown; &lt;b&gt; ’", PageHead.decodeEntities("&unknown; &amp;lt;b&amp;gt; &rsquo;"), "decoded once, not twice")
        assertEquals("&#xD800;", PageHead.decodeEntities("&#xD800;"), "a lone surrogate stays as text")
        assertEquals(1_764_547_200L, LinkPreviewFetcher.parsePublished("2025-12-01"))
        assertNull(LinkPreviewFetcher.parsePublished("last Tuesday"))
        assertEquals("https://cdn.example.com/a.png", LinkPreviewFetcher.resolveImageUrl("https://example.com/x/y", "//cdn.example.com/a.png"))
        assertEquals("https://example.com/x/a.png", LinkPreviewFetcher.resolveImageUrl("https://example.com/x/y", "a.png"))
    }

    @Test
    fun `oversized HTML with explicit Content-Length or unclosed head truncates deterministically at page limit`() = runBlocking<Unit> {
        val declaredOversize = ("<head><title>With length</title>" + "<meta a='b'>".repeat(60_000)).encodeToByteArray()
        val site = Site().apply {
            html("/unclosed", "<head><title>Never closes</title>" + "<meta a='b'>".repeat(60_000))
            routes["/declared-oversize"] = {
                Triple(
                    HttpStatusCode.OK,
                    headersOf(
                        HttpHeaders.ContentType to listOf("text/html; charset=utf-8"),
                        HttpHeaders.ContentLength to listOf(declaredOversize.size.toString()),
                    ),
                    ByteReadChannel(declaredOversize),
                )
            }
        }
        repeat(5) { attempt ->
            val freshFetcher = fetcher(site, thumbnails = { null })
            assertEquals("Never closes", freshFetcher.fetch("https://example.com/unclosed")?.title, "unclosed attempt $attempt")
            assertEquals("With length", freshFetcher.fetch("https://example.com/declared-oversize")?.title, "content-length attempt $attempt")
        }

        val capped = LinkPreviewFetcher.readHead(
            channel = ByteReadChannel("<head><title>Exact</title>" + "x".repeat(512)),
            maxBytes = 64,
        )
        assertEquals(64, capped.size)
    }
}
