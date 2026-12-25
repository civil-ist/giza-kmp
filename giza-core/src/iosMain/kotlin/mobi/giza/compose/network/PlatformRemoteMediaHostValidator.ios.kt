package mobi.giza.compose.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.ChannelOverflow
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.PlatformContext
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.INET6_ADDRSTRLEN
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.darwin.inet_ntop
import platform.posix.memset
import platform.posix.sockaddr_in6
import kotlin.time.Clock

private const val IPV4_ONLY_ARPA_HOST = "ipv4only.arpa"
private const val NAT64_REFRESH_TTL_MS = 60_000L
private const val NAT64_DNS_TIMEOUT_MS = 1_500L

private val nat64StateMutex = Mutex()
private var lastNat64RefreshMs: Long = 0L
private var nat64Generation: Long = 0L
private var nat64MonitoringStarted: Boolean = false

private val nat64MonitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

internal actual fun createPlatformSafeWebSocketClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient = HttpClient(Darwin) {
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
}

internal actual fun hasDisallowedSystemProxyForUrl(url: String): Boolean = false

@OptIn(ExperimentalForeignApi::class)
private fun resolveIpv4OnlyArpaIpv6Sync(): List<String>? = memScoped {
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_family = AF_UNSPEC
    val resultVar = alloc<CPointerVar<addrinfo>>()
    val rc = getaddrinfo(IPV4_ONLY_ARPA_HOST, null, hints.ptr, resultVar.ptr)
    if (rc != 0) return@memScoped null
    val head = resultVar.value ?: return@memScoped emptyList()
    try {
        val ipv6 = mutableListOf<String>()
        val buf = allocArray<ByteVar>(INET6_ADDRSTRLEN)
        var current = head
        while (true) {
            if (current.pointed.ai_family == AF_INET6) {
                val sin6 = current.pointed.ai_addr?.reinterpret<sockaddr_in6>()
                if (sin6 != null) {
                    val text = inet_ntop(
                        AF_INET6,
                        sin6.pointed.sin6_addr.ptr,
                        buf,
                        INET6_ADDRSTRLEN.convert(),
                    )?.toKString()
                    if (text != null) {
                        ipv6 += text.substringBefore('%')
                    }
                }
            }
            current = current.pointed.ai_next ?: break
        }
        ipv6
    } finally {
        freeaddrinfo(head)
    }
}

internal actual suspend fun refreshPlatformNat64PrefixesIfStale(force: Boolean) {
    // iOS monitor currently lacks an NWPathMonitor roam callback, so re-prove ipv4only.arpa
    // before every remote media fetch instead of trusting a stale 60s TTL across network roams.
    val generation = nat64StateMutex.withLock {
        RemoteMediaPolicy.invalidateDetectedNat64Verification()
        ++nat64Generation
    }

    val resolvedIpv6 = withTimeoutOrNull(NAT64_DNS_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            runCatching { resolveIpv4OnlyArpaIpv6Sync() }.getOrNull()
        }
    }
    if (!resolvedIpv6.isNullOrEmpty()) {
        nat64StateMutex.withLock {
            if (generation != nat64Generation) return@withLock
            val detected = RemoteMediaPolicy.detectNat64PrefixesFromIpv4OnlyArpa(resolvedIpv6)
            if (detected.isNotEmpty()) {
                RemoteMediaPolicy.setDetectedNat64Prefixes(detected, verifiedForCurrentNetwork = true)
                lastNat64RefreshMs = Clock.System.now().toEpochMilliseconds()
            }
        }
    }
}

actual fun startPlatformNat64PrefixMonitoring(platformContext: PlatformContext) {
    nat64MonitorScope.launch {
        val shouldStart = nat64StateMutex.withLock {
            if (nat64MonitoringStarted) {
                false
            } else {
                nat64MonitoringStarted = true
                true
            }
        }
        if (shouldStart) {
            refreshPlatformNat64PrefixesIfStale(force = true)
        }
    }
}
