package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.ChannelOverflow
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
    if (RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(host)) {
        return emptyList()
    }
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
            RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(rawIp)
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
            if (RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(host)) {
                throw IllegalArgumentException("Blocked remote media host: disallowed local or private address")
            }
            val ips = resolvePublicIps(host)
            if (
                ips.isEmpty() ||
                ips.any { RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(it) }
            ) {
                throw IllegalArgumentException("Blocked remote media host resolving to private or local address")
            }
            ips
        }
    }
}

internal actual fun platformClientPinsValidatedDns(): Boolean = true

internal actual fun createPlatformSafeWebSocketClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = RemoteMediaPolicy.CONNECT_TIMEOUT_MS
    }
    install(WebSockets) {
        pingIntervalMillis = 20_000
        maxFrameSize = 1_048_576
        channels {
            incoming = bounded(capacity = 64, onOverflow = ChannelOverflow.SUSPEND)
            outgoing = bounded(capacity = 64, onOverflow = ChannelOverflow.SUSPEND)
        }
    }
    engine {
        proxy = null
        dnsResolver = { host ->
            if (RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(host)) {
                throw IllegalArgumentException("Blocked bunker relay host: disallowed local or private address")
            }
            val ips = resolvePublicIps(host)
            if (ips.isEmpty() || ips.any { RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(it) }) {
                throw IllegalArgumentException("Blocked bunker relay host resolving to private or local address")
            }
            ips
        }
    }
}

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
    // JVM has no OS network-change callback: never cache current-network verification across a
    // fixed TTL, because roaming to a new unknown NAT64 network within 60s must immediately fail
    // closed unless ipv4only.arpa proves the active network (Kimi-P1 #5).
    val generation = synchronized(nat64StateLock) {
        RemoteMediaPolicy.invalidateDetectedNat64Verification()
        ++nat64Generation
    }

    val testOverride = resolveIpv4OnlyArpaForTest
    val resolvedAll: List<String>? = if (testOverride != null) {
        runCatching { withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) { testOverride() } }.getOrNull()
    } else {
        withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    val addresses = InetAddress.getAllByName(IPV4_ONLY_ARPA_HOST)
                    addresses.mapNotNull { addr ->
                        addr.hostAddress?.substringBefore('%')
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    if (resolvedAll != null) {
        val ipv6Answers = resolvedAll.filter { ':' in it }
        val hasAuthoritativeIpv4Wka = resolvedAll.any {
            ':' !in it && RemoteMediaPolicy.isIpv4OnlyArpaWellKnownIpv4(it)
        }
        synchronized(nat64StateLock) {
            if (generation != nat64Generation) return
            if (ipv6Answers.isNotEmpty()) {
                val detected = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(ipv6Answers)
                if (detected.isNotEmpty()) {
                    RemoteMediaPolicy.setDetectedNat64Prefixes(detected, verifiedForCurrentNetwork = true)
                    lastNat64RefreshMs = System.currentTimeMillis()
                }
                // Non-WKA bogus AAAA answers neither overwrite active prefixes nor verify protection.
            } else if (hasAuthoritativeIpv4Wka) {
                // Definitive RFC 7050 IPv4-only answer (192.0.0.170 / 192.0.0.171 with zero AAAA):
                // clears stale DNS64 prefixes while keeping isNat64ProtectionVerified() dependent
                // on an explicit manual/OS/DNS64 prefix so unknown stateful NAT64 NSPs stay blocked.
                RemoteMediaPolicy.setDetectedNat64Prefixes(emptyList(), verifiedForCurrentNetwork = false)
                lastNat64RefreshMs = System.currentTimeMillis()
            }
            // An empty AAAA answer or DNS failure retains prior detected prefixes in the blocklist
            // while leaving detectedNat64Snapshot.verifiedForCurrentNetwork = false so unknown NSPs
            // fail closed on the current network (Kimi-P1 #5).
        }
    }
}

actual fun startPlatformNat64PrefixMonitoring(platformContext: PlatformContext) {
    if (!nat64MonitoringStarted.compareAndSet(false, true)) return
    nat64MonitorScope.launch {
        refreshPlatformNat64PrefixesIfStale(force = true)
    }
}
