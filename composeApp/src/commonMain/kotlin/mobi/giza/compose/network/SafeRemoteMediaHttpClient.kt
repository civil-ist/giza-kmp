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
 * - Strict Content-Type allowlist (rejecting missing/blank or non-image types)
 * - Both `Content-Length` header check AND streaming byte ceiling ([RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES])
 *   so chunked or length-less responses cannot exhaust memory or disk cache
 */
internal object SafeRemoteMediaHttpClient {

    private const val STREAM_BUFFER_BYTES = 8 * 1024

    fun create(
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
        maxResponseBytes: Long = RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES,
        hasDisallowedSystemProxy: (String) -> Boolean = ::hasDisallowedSystemProxyForUrl,
        refreshNat64Prefixes: suspend () -> Unit = { refreshPlatformNat64PrefixesIfStale() },
    ): HttpClient {
        val client = createPlatformSafeRemoteMediaClient(resolvePublicIps)
        installGuards(
            client = client,
            resolvePublicIps = resolvePublicIps,
            preConnectResolveCheck = !platformClientPinsValidatedDns(),
            maxResponseBytes = maxResponseBytes,
            hasDisallowedSystemProxy = hasDisallowedSystemProxy,
            refreshNat64Prefixes = refreshNat64Prefixes,
        )
        return client
    }

    internal fun createWithEngine(
        engine: HttpClientEngine,
        resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
        maxResponseBytes: Long = RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES,
        hasDisallowedSystemProxy: (String) -> Boolean = ::hasDisallowedSystemProxyForUrl,
        refreshNat64Prefixes: suspend () -> Unit = { refreshPlatformNat64PrefixesIfStale() },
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
                    totalBytes += read
                    if (totalBytes > maxResponseBytes) {
                        val err = IllegalArgumentException(
                            "Remote media response exceeded $maxResponseBytes byte streaming limit",
                        )
                        upstream.cancel(err)
                        throw err
                    }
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
            if (contentLength != null && (contentLength < 0L || contentLength > maxResponseBytes)) {
                cancelCall(response.call, "Oversized Content-Length header")
                throw IllegalArgumentException(
                    "Remote media response exceeds $maxResponseBytes byte limit",
                )
            }
            val contentType = response.headers[HttpHeaders.ContentType]
            if (!RemoteMediaPolicy.isAllowedMediaContentType(contentType)) {
                cancelCall(response.call, "Blocked remote media Content-Type")
                throw IllegalArgumentException("Blocked non-image remote media Content-Type")
            }
            proceedWith(wrapWithStreamingLimit(response.call, maxResponseBytes).response)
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
                        ips.any {
                            RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(it) ||
                                RemoteMediaPolicy.isUnverifiedNat64RiskHost(it)
                        }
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
                    val nextRequest = HttpRequestBuilder().takeFrom(currentRequest)
                    nextRequest.url.takeFrom(nextUrl)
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
