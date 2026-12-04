package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.takeFrom
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom

/**
 * Builds a hardened Ktor [HttpClient] for Coil remote media fetches.
 *
 * Enforces:
 * - HTTPS-only public destinations (via [RemoteMediaPolicy.validateRemoteMediaUrlOrNull])
 * - DNS-resolved IP validation before connecting (rejecting private/loopback/link-local targets)
 * - No automatic engine redirects; up to [RemoteMediaPolicy.MAX_REDIRECTS] manually validated redirects
 * - Strict connect/socket/request timeouts
 * - Content-Type allowlist and [RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES] response size limit
 */
internal object SafeRemoteMediaHttpClient {

    fun create(
        engineFactory: HttpClientEngineFactory<*> = platformHttpClientEngineFactory(),
        resolveHostCheck: (String) -> Boolean = ::isRemoteMediaHostResolvablePublic,
    ): HttpClient {
        val client = HttpClient(engineFactory) {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = RemoteMediaPolicy.REQUEST_TIMEOUT_MS
                socketTimeoutMillis = RemoteMediaPolicy.SOCKET_TIMEOUT_MS
            }
        }
        installGuards(client, resolveHostCheck)
        return client
    }

    internal fun createWithEngine(
        engine: HttpClientEngine,
        resolveHostCheck: (String) -> Boolean = ::isRemoteMediaHostResolvablePublic,
    ): HttpClient {
        val client = HttpClient(engine) {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = RemoteMediaPolicy.REQUEST_TIMEOUT_MS
                socketTimeoutMillis = RemoteMediaPolicy.SOCKET_TIMEOUT_MS
            }
        }
        installGuards(client, resolveHostCheck)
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

    private fun installGuards(
        client: HttpClient,
        resolveHostCheck: (String) -> Boolean,
    ) {
        client.plugin(HttpSend).intercept { request ->
            var currentRequest = request
            for (redirectCount in 0..RemoteMediaPolicy.MAX_REDIRECTS) {
                val rawUrl = currentRequest.url.buildString()
                val validatedUrl = RemoteMediaPolicy.validateRemoteMediaUrlOrNull(rawUrl)
                    ?: throw IllegalArgumentException("Blocked unsafe remote media URL")
                val host = Url(validatedUrl).host
                if (!resolveHostCheck(host)) {
                    throw IllegalArgumentException("Blocked remote media host resolving to private or local address")
                }

                val call = execute(currentRequest)
                val statusCode = call.response.status.value
                if (statusCode == 301 || statusCode == 302 || statusCode == 303 || statusCode == 307 || statusCode == 308) {
                    val location = call.response.headers[HttpHeaders.Location]
                        ?: throw IllegalArgumentException("Remote media redirect missing Location header")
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

                val contentLength = call.response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (!RemoteMediaPolicy.isResponseContentLengthWithinLimit(contentLength)) {
                    throw IllegalArgumentException(
                        "Remote media response exceeds ${RemoteMediaPolicy.MAX_IMAGE_RESPONSE_BYTES} byte limit",
                    )
                }
                val contentType = call.response.headers[HttpHeaders.ContentType]
                if (!RemoteMediaPolicy.isAllowedMediaContentType(contentType)) {
                    throw IllegalArgumentException("Blocked non-image remote media Content-Type")
                }
                return@intercept call
            }
            throw IllegalArgumentException(
                "Remote media exceeded max redirects (${RemoteMediaPolicy.MAX_REDIRECTS})",
            )
        }
    }
}
