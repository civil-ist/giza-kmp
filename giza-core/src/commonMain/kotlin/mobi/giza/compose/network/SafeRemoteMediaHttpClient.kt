package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.observer.wrapWithContent
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.takeFrom
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield

/**
 * Builds a hardened Ktor [HttpClient] for Coil remote media fetches.
 *
 * Enforces:
 * - HTTPS-only public destinations (via [RemoteMediaPolicy.validateRemoteMediaUrlOrNull])
 * - DNS-pinned public-IP connection on JVM/Android (via CIO `dnsResolver`, eliminating DNS
 *   rebinding TOCTOU while preserving TLS SNI/certificate hostname verification); fail-closed on
 *   platforms without DNS-pinned TLS support
 * - No automatic engine redirects; up to [RemoteMediaPolicy.MAX_REDIRECTS] manually validated
 *   redirects with immediate cancellation of intermediate redirect responses
 * - Strict connect/socket/request timeouts
 * - Strict Content-Type allowlist (rejecting missing/blank or non-image types by default; the
 *   link-preview page client of [createPageClient] admits HTML instead)
 * - Both `Content-Length` header check AND streaming byte ceiling ([RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES])
 *   so chunked or length-less responses cannot exhaust memory or disk cache
 */
object SafeRemoteMediaHttpClient {

    private const val STREAM_BUFFER_BYTES = 8 * 1024

    fun create(
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
        maxResponseBytes: Long = RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES,
        hasDisallowedSystemProxy: (String) -> Boolean = ::hasDisallowedSystemProxyForUrl,
        refreshNat64Prefixes: suspend () -> Unit = { refreshPlatformNat64PrefixesIfStale() },
        isAllowedContentType: (String?) -> Boolean = RemoteMediaPolicy::isAllowedMediaContentType,
        truncateAtLimit: Boolean = false,
    ): HttpClient {
        val client = createPlatformSafeRemoteMediaClient(resolvePublicIps)
        installGuards(
            client = client,
            resolvePublicIps = resolvePublicIps,
            preConnectResolveCheck = !platformClientPinsValidatedDns(),
            maxResponseBytes = maxResponseBytes,
            hasDisallowedSystemProxy = hasDisallowedSystemProxy,
            refreshNat64Prefixes = refreshNat64Prefixes,
            isAllowedContentType = isAllowedContentType,
            truncateAtLimit = truncateAtLimit,
        )
        return client
    }

    /**
     * The client a link preview reads a page with: every guard above, but HTML in place of
     * images and a smaller ceiling, since only the page's `<head>` is wanted.
     * docs/link-previews.md, D6.
     */
    fun createPageClient(
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
    ): HttpClient = create(
        resolvePublicIps = resolvePublicIps,
        maxResponseBytes = RemoteMediaPolicy.MAX_PAGE_RESPONSE_BYTES,
        isAllowedContentType = RemoteMediaPolicy::isAllowedPageContentType,
        truncateAtLimit = true,
    )

    /**
     * The client a file's Blossom copy is fetched, uploaded and deleted with
     * (docs/p2p-media-webtorrent.md, D5): every guard above, with any content type, since a server
     * names a blob as its uploader did and the bytes are ciphertext checked by hash anyway, and
     * at most the size Giza fetches without asking (D10). A transfer sets a longer request
     * timeout of its own.
     */
    fun createBlossomClient(
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
    ): HttpClient = create(
        resolvePublicIps = resolvePublicIps,
        // Ciphertext, so the plaintext limit plus the cipher's tag: a file at the limit still comes.
        maxResponseBytes = mobi.giza.compose.nostr.media.MediaLifetimes.AUTO_FETCH_MAX_CIPHERTEXT_BYTES,
        isAllowedContentType = { true },
    )

    /** The client a link preview fetches its image with: images only, and at most 2 MiB. D6. */
    fun createPreviewImageClient(
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
    ): HttpClient = create(
        resolvePublicIps = resolvePublicIps,
        maxResponseBytes = RemoteMediaPolicy.MAX_PREVIEW_IMAGE_RESPONSE_BYTES,
    )

    internal fun createWithEngine(
        engine: HttpClientEngine,
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
        maxResponseBytes: Long = RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES,
        hasDisallowedSystemProxy: (String) -> Boolean = ::hasDisallowedSystemProxyForUrl,
        refreshNat64Prefixes: suspend () -> Unit = { refreshPlatformNat64PrefixesIfStale() },
        isAllowedContentType: (String?) -> Boolean = RemoteMediaPolicy::isAllowedMediaContentType,
        truncateAtLimit: Boolean = false,
    ): HttpClient {
        val client = HttpClient(engine) {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = RemoteMediaPolicy.REQUEST_TIMEOUT_MS
                socketTimeoutMillis = RemoteMediaPolicy.SOCKET_TIMEOUT_MS
            }
        }
        installGuards(
            client = client,
            resolvePublicIps = resolvePublicIps,
            preConnectResolveCheck = true,
            maxResponseBytes = maxResponseBytes,
            hasDisallowedSystemProxy = hasDisallowedSystemProxy,
            refreshNat64Prefixes = refreshNat64Prefixes,
            isAllowedContentType = isAllowedContentType,
            truncateAtLimit = truncateAtLimit,
        )
        return client
    }

    internal fun resolveValidatedRedirectUrlOrNull(
        currentUrl: String,
        rawLocation: String,
    ): String? {
        val location = rawLocation.trim()
        if (location.isEmpty()) return null
        val resolved = try {
            when {
                location.startsWith("https://", ignoreCase = true) ||
                    location.startsWith("http://", ignoreCase = true) ||
                    location.contains("://") -> location
                location.startsWith("//") -> "https:$location"
                else -> {
                    val base = Url(currentUrl)
                    val builder = URLBuilder(base)
                    builder.takeFrom(location)
                    builder.buildString()
                }
            }
        } catch (_: Exception) {
            return null
        }
        return RemoteMediaPolicy.validateRemoteMediaUrlOrNull(resolved)
    }

    @OptIn(InternalAPI::class)
    private fun cancelCall(call: HttpClientCall, reason: String) {
        val cause = CancellationException(reason)
        runCatching { call.response.rawContent.cancel(cause) }
        runCatching { call.cancel(cause) }
    }

    @OptIn(InternalAPI::class)
    private fun wrapWithStreamingLimit(
        call: HttpClientCall,
        maxResponseBytes: Long,
        truncateAtLimit: Boolean,
    ): HttpClientCall {
        val upstream: ByteReadChannel = call.response.rawContent
        val boundedChannel: ByteReadChannel = CoroutineScope(call.coroutineContext).writer(autoFlush = true) {
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var totalBytes = 0L
            try {
                while (!upstream.isClosedForRead) {
                    val read = upstream.readAvailable(buffer, 0, buffer.size)
                    if (read < 0) break
                    if (read == 0) {
                        yield()
                        continue
                    }
                    if (totalBytes + read > maxResponseBytes) {
                        if (truncateAtLimit) {
                            val remaining = (maxResponseBytes - totalBytes).toInt()
                            if (remaining > 0) {
                                channel.writeFully(buffer, 0, remaining)
                                channel.flush()
                            }
                            upstream.cancel(
                                CancellationException("Remote media response reached $maxResponseBytes byte limit"),
                            )
                            break
                        }
                        val err = IllegalArgumentException(
                            "Remote media response exceeded $maxResponseBytes byte streaming limit",
                        )
                        upstream.cancel(err)
                        throw err
                    }
                    totalBytes += read
                    channel.writeFully(buffer, 0, read)
                    channel.flush()
                }
            } catch (err: Throwable) {
                upstream.cancel(err)
                throw err
            }
        }.channel
        return call.wrapWithContent(boundedChannel)
    }

    private fun sameOrigin(a: Url, b: Url): Boolean =
        a.protocol == b.protocol && a.host.equals(b.host, ignoreCase = true) && a.port == b.port

    /** Headers that speak for the caller, which a redirect to another origin does not carry. */
    private val CREDENTIAL_HEADERS = listOf(HttpHeaders.Authorization, HttpHeaders.Cookie, HttpHeaders.ProxyAuthorization)

    private fun isRedirectStatus(statusCode: Int): Boolean =
        statusCode == 301 || statusCode == 302 || statusCode == 303 || statusCode == 307 || statusCode == 308

    @OptIn(InternalAPI::class)
    private fun installGuards(
        client: HttpClient,
        resolvePublicIps: suspend (String) -> List<String>,
        preConnectResolveCheck: Boolean,
        maxResponseBytes: Long,
        hasDisallowedSystemProxy: (String) -> Boolean,
        refreshNat64Prefixes: suspend () -> Unit,
        isAllowedContentType: (String?) -> Boolean,
        truncateAtLimit: Boolean,
    ) {
        // Intercept BEFORE HttpReceivePipeline.Before so Ktor's default SaveBody plugin can never
        // eagerly buffer a redirect, disallowed Content-Type, or unbounded chunked response body
        // into memory before our guards inspect, cancel, or wrap it with a streaming byte ceiling.
        val guardPhase = PipelinePhase("RemoteMediaStreamingGuard")
        client.receivePipeline.insertPhaseBefore(HttpReceivePipeline.Before, guardPhase)
        client.receivePipeline.intercept(guardPhase) { response ->
            if (isRedirectStatus(response.status.value)) {
                val cause = CancellationException("Discarding intermediate redirect response")
                runCatching { response.rawContent.cancel(cause) }
                proceedWith(response.call.wrapWithContent(ByteReadChannel.Empty).response)
                return@intercept
            }

            val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (contentLength != null && (contentLength < 0L || (!truncateAtLimit && contentLength > maxResponseBytes))) {
                cancelCall(response.call, "Oversized Content-Length header")
                throw IllegalArgumentException(
                    "Remote media response exceeds $maxResponseBytes byte limit",
                )
            }
            val contentType = response.headers[HttpHeaders.ContentType]
            if (!isAllowedContentType(contentType)) {
                cancelCall(response.call, "Blocked remote media Content-Type")
                throw IllegalArgumentException("Blocked remote media Content-Type: ${contentType ?: "none"}")
            }
            proceedWith(wrapWithStreamingLimit(response.call, maxResponseBytes, truncateAtLimit).response)
        }

        client.plugin(HttpSend).intercept { request ->
            refreshNat64Prefixes()
            var currentRequest = request
            for (redirectCount in 0..RemoteMediaPolicy.MAX_REDIRECTS) {
                val rawUrl = currentRequest.url.buildString()
                val validatedUrl = RemoteMediaPolicy.validateRemoteMediaUrlOrNull(rawUrl)
                    ?: throw IllegalArgumentException("Blocked unsafe remote media URL")
                val validatedHost = Url(validatedUrl).host
                if (RemoteMediaPolicy.isUnverifiedNat64RiskHost(validatedHost)) {
                    throw IllegalArgumentException(
                        "Blocked IPv6 remote media destination while NAT64 prefix discovery is unverified",
                    )
                }
                if (hasDisallowedSystemProxy(validatedUrl)) {
                    throw IllegalArgumentException(
                        "Blocked remote media fetch while a non-DIRECT system proxy is configured",
                    )
                }
                if (preConnectResolveCheck) {
                    val ips = resolvePublicIps(validatedHost)
                    if (
                        ips.isEmpty() ||
                        ips.any { RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(it) }
                    ) {
                        throw IllegalArgumentException("Blocked remote media host resolving to private or local address")
                    }
                }

                val call = execute(currentRequest)
                val statusCode = call.response.status.value
                if (isRedirectStatus(statusCode)) {
                    val location = call.response.headers[HttpHeaders.Location]
                    cancelCall(call, "Discarding intermediate redirect response")
                    if (location == null) {
                        throw IllegalArgumentException("Remote media redirect missing Location header")
                    }
                    if (redirectCount >= RemoteMediaPolicy.MAX_REDIRECTS) {
                        throw IllegalArgumentException(
                            "Remote media exceeded max redirects (${RemoteMediaPolicy.MAX_REDIRECTS})",
                        )
                    }
                    val nextUrl = resolveValidatedRedirectUrlOrNull(validatedUrl, location)
                        ?: throw IllegalArgumentException("Blocked unsafe remote media redirect target")
                    // With its execution context: the caller's timeout and cancellation hold across the hop.
                    val nextRequest = HttpRequestBuilder().takeFromWithExecutionContext(currentRequest)
                    nextRequest.url.takeFrom(nextUrl)
                    // Another origin gets no credentials, and no request that writes or deletes:
                    // an authorized upload's body and Authorization header would go with it.
                    if (!sameOrigin(Url(validatedUrl), Url(nextUrl))) {
                        if (currentRequest.method != HttpMethod.Get && currentRequest.method != HttpMethod.Head) {
                            throw IllegalArgumentException(
                                "Blocked cross-origin redirect of a ${currentRequest.method.value} request",
                            )
                        }
                        CREDENTIAL_HEADERS.forEach(nextRequest.headers::remove)
                    }
                    currentRequest = nextRequest
                    continue
                }
                return@intercept call
            }
            throw IllegalArgumentException(
                "Remote media exceeded max redirects (${RemoteMediaPolicy.MAX_REDIRECTS})",
            )
        }
    }
}
