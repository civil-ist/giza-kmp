package mobi.giza.compose.network

import androidx.collection.LruCache
import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.takeFrom
import io.ktor.utils.io.readAvailable
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.nostr.LinkPreviews.LinkPreview

/**
 * The sender's half of a link preview: reads a page's `<head>` and its image, and returns what
 * the composer shows and the send path carries. docs/link-previews.md, D6.
 *
 * It never throws to its caller. Anything that goes wrong, from a refused host to a page with no
 * title, is a `null`, and the message goes without a preview. Results, failures included, are
 * kept in memory for a short while so that editing a draft does not fetch the page again.
 */
class LinkPreviewFetcher(
    private val pageClient: HttpClient,
    private val imageClient: HttpClient,
    private val thumbnails: ThumbnailEncoder,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private class Entry(val preview: LinkPreview?, val at: Instant)

    private val cache = LruCache<String, Entry>(CACHE_ENTRIES)
    private val cacheMutex = Mutex()

    suspend fun fetch(url: String): LinkPreview? {
        if (!LinkPreviews.isPreviewable(url)) return null
        cacheMutex.withLock {
            cache.get(url)?.let { entry ->
                val ttl = if (entry.preview != null) SUCCESS_TTL else FAILURE_TTL
                if (now() - entry.at < ttl) return entry.preview
            }
        }
        val preview = try {
            withContext(Dispatchers.IO) { fetchUncached(url) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            log.d { "No preview for ${hostOf(url)}: ${t::class.simpleName}" }
            null
        }
        cacheMutex.withLock { cache.put(url, Entry(preview, now())) }
        return preview
    }

    private suspend fun fetchUncached(url: String): LinkPreview? {
        // Set as soon as the head is in hand. The client's streaming guard reads the body on
        // its own and can still fail the call after that -- the rest of a long page passing the
        // ceiling -- and a failure that arrives once the head is read is no reason to lose it.
        var page: Pair<String, String>? = null
        try {
            pageClient.prepareGet(url) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
            }.execute { response ->
                if (!response.status.isSuccess()) return@execute
                val channel = response.bodyAsChannel()
                val bytes = readHead(channel)
                // Nothing after the head is used: stop the rest of the page coming in.
                channel.cancel(CancellationException("The head has been read"))
                val html = decode(bytes, response.headers[HttpHeaders.ContentType]) ?: return@execute
                page = response.call.request.url.toString() to html
            }
        } catch (t: Throwable) {
            if (t is CancellationException && !currentCoroutineContext().isActive) throw t
            if (page == null) throw t
        }
        val (finalUrl, html) = page ?: return null

        val fields = PageHead.read(html)
        val title = fields.title?.let { LinkPreviews.sanitizeText(it, LinkPreviews.MAX_TITLE_CHARS) } ?: return null
        val description = fields.description?.let { LinkPreviews.sanitizeText(it, LinkPreviews.MAX_DESCRIPTION_CHARS) }
        val image = fields.image?.let { resolveImageUrl(finalUrl, it) }?.let { fetchImage(it) }

        return LinkPreview(
            url = url,
            title = title,
            description = description,
            publishedAt = fields.publishedTime?.let(::parsePublished),
            image = image,
        )
    }

    private suspend fun fetchImage(imageUrl: String): LinkPreviews.Image? = try {
        val response = imageClient.get(imageUrl) {
            header(HttpHeaders.UserAgent, USER_AGENT)
            header(HttpHeaders.Accept, "image/jpeg,image/png,image/webp,image/gif")
        }
        if (!response.status.isSuccess()) {
            null
        } else {
            val bytes = response.readRawBytes()
            withContext(Dispatchers.Default) { thumbnails.encode(bytes) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        // A preview without its image is still a preview.
        log.d { "No preview image from ${hostOf(imageUrl)}: ${t::class.simpleName}" }
        null
    }

    companion object {
        private val log = Logger.withTag("LinkPreviewFetcher")

        /** Names neither Giza nor the platform. D6. */
        const val USER_AGENT = "Mozilla/5.0 (compatible; link-preview)"

        const val CACHE_ENTRIES = 64
        val SUCCESS_TTL: Duration = 15.minutes
        val FAILURE_TTL: Duration = 2.minutes

        private const val READ_BUFFER_BYTES = 8 * 1024
        private val HEAD_END = "</head".encodeToByteArray()

        /** The one the composer uses, so its cache is shared across rooms. */
        val shared: LinkPreviewFetcher by lazy { create() }

        /** The hardened clients the app fetches with. iOS gets them too, and they refuse (D8). */
        fun create(): LinkPreviewFetcher = LinkPreviewFetcher(
            pageClient = SafeRemoteMediaHttpClient.createPageClient(),
            imageClient = SafeRemoteMediaHttpClient.createPreviewImageClient(),
            thumbnails = platformThumbnailEncoder(),
        )

        /**
         * Whether a preview can be made here at all: not on a platform that cannot pin the
         * address it connects to (iOS, until Phase 7), and not behind a system proxy, which the
         * hardened client refuses. The settings row reads this to say why it is unavailable.
         */
        fun availability(): Availability = when {
            !platformClientPinsValidatedDns() -> Availability.Unsupported
            hasDisallowedSystemProxyForUrl("https://example.com/") -> Availability.BehindProxy
            else -> Availability.Available
        }

        /**
         * The page up to and including `</head`, or as much as the client allows. Reading stops
         * there: nothing after the head is used, and most of a page's bytes come after it.
         */
        internal suspend fun readHead(
            channel: io.ktor.utils.io.ByteReadChannel,
            maxBytes: Int = RemoteMediaPolicy.MAX_PAGE_RESPONSE_BYTES.toInt(),
        ): ByteArray {
            val out = ArrayList<ByteArray>()
            var total = 0
            val buffer = ByteArray(READ_BUFFER_BYTES)
            var tail = ByteArray(0)
            while (total < maxBytes && !channel.isClosedForRead) {
                val toRead = minOf(buffer.size, maxBytes - total)
                val read = channel.readAvailable(buffer, 0, toRead)
                if (read < 0) break
                if (read == 0) {
                    yield()
                    continue
                }
                val chunk = buffer.copyOf(read)
                out += chunk
                total += read
                val window = tail + chunk
                if (indexOfIgnoreCase(window, HEAD_END) >= 0) break
                tail = window.copyOfRange(maxOf(0, window.size - HEAD_END.size), window.size)
            }
            val all = ByteArray(total)
            var at = 0
            for (chunk in out) {
                chunk.copyInto(all, at)
                at += chunk.size
            }
            return all
        }

        private fun indexOfIgnoreCase(haystack: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) {
                    val a = haystack[i + j].toInt().toChar().lowercaseChar()
                    if (a != needle[j].toInt().toChar()) continue@outer
                }
                return i
            }
            return -1
        }

        /**
         * [bytes] as text in the charset the response or the page declares, UTF-8 when neither
         * does. Only UTF-8 and the Latin-1 family are decoded, which is what every target can do;
         * a page in anything else gets no preview rather than a garbled one.
         */
        internal fun decode(bytes: ByteArray, contentType: String?): String? {
            val declared = charsetOf(contentType)
                ?: sniffMetaCharset(bytes)
            return when (declared?.lowercase()) {
                null, "utf-8", "utf8" -> bytes.decodeToString()
                "iso-8859-1", "latin1", "latin-1", "us-ascii", "ascii", "windows-1252", "cp1252" ->
                    CharArray(bytes.size) { (bytes[it].toInt() and 0xff).toChar() }.concatToString()
                else -> null
            }
        }

        private fun charsetOf(contentType: String?): String? = contentType
            ?.split(';')
            ?.drop(1)
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim('"', '\'', ' ')
            ?.takeIf { it.isNotEmpty() }

        private val META_CHARSET = Regex("""<meta[^>]{0,200}?charset\s*=\s*["']?([A-Za-z0-9_\-]{1,40})""", RegexOption.IGNORE_CASE)

        private fun sniffMetaCharset(bytes: ByteArray): String? {
            val prefix = CharArray(minOf(bytes.size, 2_048)) { (bytes[it].toInt() and 0xff).toChar() }.concatToString()
            return META_CHARSET.find(prefix)?.groupValues?.get(1)
        }

        /** [raw] resolved against the page's final URL, if the result is one the client would fetch. */
        internal fun resolveImageUrl(pageUrl: String, raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
            val resolved = runCatching { URLBuilder(pageUrl).takeFrom(trimmed).buildString() }.getOrNull()
            return RemoteMediaPolicy.validateRemoteMediaUrlOrNull(resolved)
        }

        /** `article:published_time` as unix seconds: a full ISO 8601 instant, or a bare date. */
        internal fun parsePublished(raw: String): Long? {
            val trimmed = raw.trim()
            val iso = if (trimmed.length == 10) "${trimmed}T00:00:00Z" else trimmed
            return runCatching { Instant.parse(iso).epochSeconds }.getOrNull()
        }

        private fun hostOf(url: String): String = mobi.giza.compose.nostr.ChatMarkdown.extractUrlHostOrNull(url) ?: "?"
    }

    enum class Availability { Available, BehindProxy, Unsupported }
}
