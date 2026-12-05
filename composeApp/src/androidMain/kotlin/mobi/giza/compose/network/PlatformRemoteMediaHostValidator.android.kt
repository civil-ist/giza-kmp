package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

internal actual fun resolvePublicRemoteMediaIps(host: String): List<String> {
    if (RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(host)) return emptyList()
    val addresses = try {
        InetAddress.getAllByName(host)
    } catch (_: Exception) {
        return emptyList()
    }
    if (addresses.isEmpty()) return emptyList()
    val validated = ArrayList<String>(addresses.size)
    for (addr in addresses) {
        val rawIp = addr.hostAddress?.substringBefore('%') ?: return emptyList()
        if (
            addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress ||
            RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(rawIp)
        ) {
            return emptyList()
        }
        validated += rawIp
    }
    return validated
}

internal actual fun createPlatformSafeRemoteMediaClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
        requestTimeoutMillis = RemoteMediaPolicy.REQUEST_TIMEOUT_MS
        socketTimeoutMillis = RemoteMediaPolicy.SOCKET_TIMEOUT_MS
    }
    engine {
        proxy = null
        dnsResolver = { host ->
            if (RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(host)) {
                throw IllegalArgumentException("Blocked remote media host: disallowed local or private address")
            }
            val ips = resolvePublicIps(host)
            if (ips.isEmpty() || ips.any { RemoteMediaPolicy.isDisallowedLocalOrPrivateHost(it) }) {
                throw IllegalArgumentException("Blocked remote media host resolving to private or local address")
            }
            ips
        }
    }
}

internal actual fun platformClientPinsValidatedDns(): Boolean = true

internal actual fun hasDisallowedSystemProxyForUrl(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (_: Exception) {
        return true
    }
    val selector = ProxySelector.getDefault() ?: return false
    val proxies = try {
        selector.select(uri)
    } catch (_: Exception) {
        return true
    }
    if (proxies.isNullOrEmpty()) return false
    // Mirror Ktor CIO's Proxy_jvmKt.lookupGlobalProxy: CIO stays direct (and invokes dnsResolver)
    // only when ProxySelector returns empty or a single DIRECT proxy. Any non-DIRECT or multi-entry
    // proxy selection fails closed.
    return !(proxies.size == 1 && proxies[0].type() == Proxy.Type.DIRECT)
}
