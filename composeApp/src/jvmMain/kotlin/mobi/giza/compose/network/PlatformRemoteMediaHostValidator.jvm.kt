package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.PlatformContext

private const val IPV4_ONLY_ARPA_HOST = "ipv4only.arpa"
private const val NAT64_REFRESH_TTL_MS = 60_000L
private const val NAT64_DNS_TIMEOUT_MS = 1_500L

private val nat64StateLock = Any()
private var lastNat64RefreshMs: Long = 0L
private var nat64Generation: Long = 0L
private val nat64MonitoringStarted = AtomicBoolean(false)
private val nat64MonitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Test hook overriding RFC 7050 `ipv4only.arpa` resolution on JVM.
 * Returning `null` simulates a transient DNS failure/timeout (preserving prior prefixes);
 * returning a list (empty or IPv6 strings) simulates a definitive DNS answer.
 */
@Volatile
internal var resolveIpv4OnlyArpaForTest: (suspend () -> List<String>?)? = null

internal fun resetNat64RefreshStateForTest() {
    synchronized(nat64StateLock) {
        lastNat64RefreshMs = 0L
        nat64Generation = 0L
    }
    resolveIpv4OnlyArpaForTest = null
}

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

internal actual suspend fun refreshPlatformNat64PrefixesIfStale(force: Boolean) {
    val generation = synchronized(nat64StateLock) {
        val now = System.currentTimeMillis()
        if (!force && lastNat64RefreshMs > 0L && now - lastNat64RefreshMs < NAT64_REFRESH_TTL_MS) {
            return
        }
        ++nat64Generation
    }

    val testOverride = resolveIpv4OnlyArpaForTest
    val resolvedIpv6: List<String>? = if (testOverride != null) {
        runCatching { withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) { testOverride() } }.getOrNull()
    } else {
        withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    val addresses = InetAddress.getAllByName(IPV4_ONLY_ARPA_HOST)
                    addresses.mapNotNull { addr ->
                        if (addr is Inet6Address) addr.hostAddress?.substringBefore('%') else null
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    if (resolvedIpv6 != null) {
        synchronized(nat64StateLock) {
            if (generation != nat64Generation) return
            val detected = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(resolvedIpv6)
            RemoteMediaPolicy.setDetectedNat64Prefixes(detected)
            lastNat64RefreshMs = System.currentTimeMillis()
        }
    }
}

actual fun startPlatformNat64PrefixMonitoring(platformContext: PlatformContext) {
    if (!nat64MonitoringStarted.compareAndSet(false, true)) return
    nat64MonitorScope.launch {
        refreshPlatformNat64PrefixesIfStale(force = true)
    }
}
