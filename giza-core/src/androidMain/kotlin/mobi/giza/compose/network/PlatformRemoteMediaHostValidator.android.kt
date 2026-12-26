package mobi.giza.compose.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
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

/**
 * Monotonic generation counter and lock protecting OS vs DNS NAT64 prefix state.
 * Every network change callback or forced refresh bumps [nat64Generation] before suspending on
 * DNS so a slower callback from an older network can never roll back a newer network's prefixes
 * or refresh its TTL (M4).
 */
private val nat64Generation = AtomicLong(0L)
private val nat64StateLock = Any()
private var osDetectedNat64Prefix: RemoteMediaPolicy.Nat64Prefix? = null
private var retainedOsNat64Prefixes: Set<RemoteMediaPolicy.Nat64Prefix> = emptySet()
private var dnsDetectedNat64Prefixes: List<RemoteMediaPolicy.Nat64Prefix> = emptyList()
private val androidNetworkCallbackRegistered = AtomicBoolean(false)

@Volatile
private var androidConnectivityManager: ConnectivityManager? = null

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

private fun extractOsNat64Prefix(linkProperties: LinkProperties?): RemoteMediaPolicy.Nat64Prefix? {
    if (linkProperties == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    val ipPrefix = linkProperties.nat64Prefix ?: return null
    val host = ipPrefix.address.hostAddress?.substringBefore('%') ?: return null
    return RemoteMediaPolicy.parseNat64PrefixOrNull("$host/${ipPrefix.prefixLength}")
}

private suspend fun resolveIpv4OnlyArpaAll(): List<String>? =
    withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            try {
                InetAddress.getAllByName(IPV4_ONLY_ARPA_HOST).mapNotNull { addr ->
                    addr.hostAddress?.substringBefore('%')
                }
            } catch (_: Exception) {
                null
            }
        }
    }

private fun publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork: Boolean) {
    val combined = buildList {
        osDetectedNat64Prefix?.let { add(it) }
        addAll(retainedOsNat64Prefixes)
        addAll(dnsDetectedNat64Prefixes)
    }.distinct()
    RemoteMediaPolicy.setDetectedNat64Prefixes(combined, verifiedForCurrentNetwork = verifiedForCurrentNetwork)
}

private fun beginNat64TransitionLocked(resetRefreshTimestamp: Boolean = false): Long =
    synchronized(nat64StateLock) {
        val nextGen = nat64Generation.incrementAndGet()
        osDetectedNat64Prefix = null
        if (resetRefreshTimestamp) {
            lastNat64RefreshMs.set(0L)
        }
        RemoteMediaPolicy.invalidateDetectedNat64Verification()
        nextGen
    }

private suspend fun applyLinkPropertiesAndFallback(
    linkProperties: LinkProperties?,
    generation: Long,
) {
    val hasOsField = linkProperties != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val osPrefix = if (hasOsField) extractOsNat64Prefix(linkProperties) else null
    val hasOsPrefixForThisNetwork = osPrefix != null
    synchronized(nat64StateLock) {
        if (generation != nat64Generation.get()) return
        if (hasOsField) {
            osDetectedNat64Prefix = osPrefix
            if (osPrefix != null) {
                retainedOsNat64Prefixes = retainedOsNat64Prefixes + osPrefix
                lastNat64RefreshMs.set(System.currentTimeMillis())
            }
            publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork = hasOsPrefixForThisNetwork)
        }
    }

    val dnsAll = resolveIpv4OnlyArpaAll()
    synchronized(nat64StateLock) {
        // Discard stale results from an older network callback without touching prefixes or TTL.
        if (generation != nat64Generation.get()) return
        if (dnsAll != null) {
            val dnsIpv6 = dnsAll.filter { ':' in it }
            val hasAuthoritativeIpv4Wka = dnsAll.any {
                ':' !in it && RemoteMediaPolicy.isIpv4OnlyArpaWellKnownIpv4(it)
            }
            if (dnsIpv6.isNotEmpty()) {
                val detected = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(dnsIpv6)
                if (detected.isNotEmpty()) {
                    dnsDetectedNat64Prefixes = detected
                    publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork = true)
                    lastNat64RefreshMs.set(System.currentTimeMillis())
                    return
                }
            } else if (hasAuthoritativeIpv4Wka) {
                dnsDetectedNat64Prefixes = emptyList()
                publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork = hasOsPrefixForThisNetwork)
                lastNat64RefreshMs.set(System.currentTimeMillis())
                return
            }
        }
        // When dnsAll is null, empty-AAAA, or bogus-AAAA, retain prior prefixes in the blocklist
        // while marking verification true ONLY if THIS invocation's LinkProperties carried a
        // current-network OS nat64Prefix (never from stale global osDetectedNat64Prefix).
        publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork = hasOsPrefixForThisNetwork)
    }
}

internal actual suspend fun refreshPlatformNat64PrefixesIfStale(force: Boolean) {
    val generation = synchronized(nat64StateLock) {
        val now = System.currentTimeMillis()
        val previous = lastNat64RefreshMs.get()
        if (!force &&
            androidNetworkCallbackRegistered.get() &&
            previous > 0L &&
            now - previous < NAT64_REFRESH_TTL_MS
        ) {
            return
        }
        beginNat64TransitionLocked()
    }
    val cm = androidConnectivityManager
    val linkProps = if (cm != null) {
        runCatching { cm.getLinkProperties(cm.activeNetwork) }.getOrNull()
    } else {
        null
    }
    applyLinkPropertiesAndFallback(linkProps, generation)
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
                    val generation = beginNat64TransitionLocked(resetRefreshTimestamp = true)
                    val props = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    nat64MonitorScope.launch { applyLinkPropertiesAndFallback(props, generation) }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    val generation = beginNat64TransitionLocked(resetRefreshTimestamp = true)
                    nat64MonitorScope.launch { applyLinkPropertiesAndFallback(linkProperties, generation) }
                }

                override fun onLost(network: Network) {
                    val generation = synchronized(nat64StateLock) {
                        val nextGen = beginNat64TransitionLocked(resetRefreshTimestamp = true)
                        publishMergedDetectedPrefixesLocked(verifiedForCurrentNetwork = false)
                        nextGen
                    }
                    nat64MonitorScope.launch {
                        val activeProps = runCatching { cm.getLinkProperties(cm.activeNetwork) }.getOrNull()
                        applyLinkPropertiesAndFallback(activeProps, generation)
                    }
                }
            })
            androidNetworkCallbackRegistered.set(true)
        }
    }

    nat64MonitorScope.launch {
        refreshPlatformNat64PrefixesIfStale(force = true)
    }
}
