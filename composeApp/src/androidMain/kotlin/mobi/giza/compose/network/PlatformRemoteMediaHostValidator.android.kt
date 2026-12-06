package mobi.giza.compose.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

private val lastNat64RefreshMs = AtomicLong(0L)
private val nat64MonitoringStarted = AtomicBoolean(false)
private val nat64MonitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Volatile
private var androidConnectivityManager: ConnectivityManager? = null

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

private fun extractOsNat64Prefix(linkProperties: LinkProperties?): RemoteMediaPolicy.Nat64Prefix? {
    if (linkProperties == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    val ipPrefix = linkProperties.nat64Prefix ?: return null
    val host = ipPrefix.address.hostAddress?.substringBefore('%') ?: return null
    return RemoteMediaPolicy.parseNat64PrefixOrNull("$host/${ipPrefix.prefixLength}")
}

private suspend fun resolveIpv4OnlyArpaIpv6(): List<String>? =
    withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            try {
                InetAddress.getAllByName(IPV4_ONLY_ARPA_HOST).mapNotNull { addr ->
                    if (addr is Inet6Address) addr.hostAddress?.substringBefore('%') else null
                }
            } catch (_: Exception) {
                null
            }
        }
    }

private suspend fun applyLinkPropertiesAndFallback(linkProperties: LinkProperties?) {
    val osPrefix = extractOsNat64Prefix(linkProperties)
    val dnsIpv6 = resolveIpv4OnlyArpaIpv6()
    val dnsPrefixes = dnsIpv6?.let { RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(it) }
    val combined = buildList {
        if (osPrefix != null) add(osPrefix)
        if (dnsPrefixes != null) addAll(dnsPrefixes)
    }.distinct()
    // Replace detected prefixes whenever either OS LinkProperties (API 30+) or DNS gave a
    // definitive answer; retain prior prefixes if both were unavailable/failed.
    if (osPrefix != null || dnsIpv6 != null || (linkProperties != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)) {
        RemoteMediaPolicy.setDetectedNat64Prefixes(combined)
        lastNat64RefreshMs.set(System.currentTimeMillis())
    }
}

internal actual suspend fun refreshPlatformNat64PrefixesIfStale(force: Boolean) {
    val now = System.currentTimeMillis()
    val previous = lastNat64RefreshMs.get()
    if (!force && previous > 0L && now - previous < NAT64_REFRESH_TTL_MS) return
    if (!lastNat64RefreshMs.compareAndSet(previous, now) && !force) return
    if (force) lastNat64RefreshMs.set(now)

    val cm = androidConnectivityManager
    val linkProps = if (cm != null) {
        runCatching { cm.getLinkProperties(cm.activeNetwork) }.getOrNull()
    } else {
        null
    }
    applyLinkPropertiesAndFallback(linkProps)
}

actual fun startPlatformNat64PrefixMonitoring(platformContext: PlatformContext) {
    if (!nat64MonitoringStarted.compareAndSet(false, true)) return
    val cm = runCatching {
        platformContext.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()
    androidConnectivityManager = cm

    if (cm != null) {
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val props = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    nat64MonitorScope.launch { applyLinkPropertiesAndFallback(props) }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    nat64MonitorScope.launch { applyLinkPropertiesAndFallback(linkProperties) }
                }

                override fun onLost(network: Network) {
                    nat64MonitorScope.launch { refreshPlatformNat64PrefixesIfStale(force = true) }
                }
            })
        }
    }

    nat64MonitorScope.launch {
        refreshPlatformNat64PrefixesIfStale(force = true)
    }
}
