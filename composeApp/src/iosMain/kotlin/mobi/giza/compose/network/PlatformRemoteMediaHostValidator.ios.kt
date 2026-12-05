package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout

/**
 * Darwin's `NSURLSession` does not expose a DNS-pinned TLS/SNI socket hook, so remote media
 * host resolution fails closed on iOS until a pinned-IP + SNI transport is wired.
 */
internal actual fun resolvePublicRemoteMediaIps(host: String): List<String> = emptyList()

internal actual fun createPlatformSafeRemoteMediaClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient = HttpClient(Darwin) {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
        requestTimeoutMillis = RemoteMediaPolicy.REQUEST_TIMEOUT_MS
        socketTimeoutMillis = RemoteMediaPolicy.SOCKET_TIMEOUT_MS
    }
}

internal actual fun platformClientPinsValidatedDns(): Boolean = false

internal actual fun hasDisallowedSystemProxyForUrl(url: String): Boolean = false
