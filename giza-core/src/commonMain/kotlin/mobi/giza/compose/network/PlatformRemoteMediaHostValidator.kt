package mobi.giza.compose.network

import io.ktor.client.HttpClient
import mobi.giza.compose.PlatformContext

/**
 * Resolves [host] and returns validated public numeric IP literals only if every resolved address
 * is strictly public (non-loopback, non-link-local, non-private, non-multicast). Returns an empty
 * list if resolution fails, any address is non-public, or the platform cannot bind DNS resolution
 * to the TLS connection without a rebinding window.
 */
internal expect fun resolvePublicRemoteMediaIps(host: String): List<String>

/**
 * Creates the platform-specific [HttpClient] for remote media fetching.
 * On JVM and Android, configures Ktor CIO with `proxy = null` and a custom `dnsResolver` that
 * connects directly to validated public IP addresses while preserving original TLS SNI and
 * certificate hostname verification (eliminating DNS rebinding TOCTOU).
 */
internal expect fun createPlatformSafeRemoteMediaClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient

/**
 * Creates a hardened WebSocket-capable [HttpClient] for NIP-46 bunker and NIP-34 lookups.
 * On JVM and Android, configures Ktor CIO with `proxy = null` and a custom `dnsResolver` that
 * pins validated public IP addresses at connect time while preserving TLS SNI and hostname
 * verification.
 */
internal expect fun createPlatformSafeWebSocketClient(
    resolvePublicIps: suspend (String) -> List<String>,
): HttpClient

/**
 * True when [createPlatformSafeRemoteMediaClient] enforces validated IP resolution directly at
 * socket-connect time (so [SafeRemoteMediaHttpClient] does not perform a separate pre-connect DNS
 * lookup).
 */
internal expect fun platformClientPinsValidatedDns(): Boolean

/**
 * True when the platform's default proxy configuration would route [url] through a non-DIRECT
 * proxy (causing Ktor CIO's `lookupGlobalProxy()` to bypass `dnsResolver` and delegate hostname
 * resolution to the proxy). Callers must fail closed whenever this returns `true`.
 */
internal expect fun hasDisallowedSystemProxyForUrl(url: String): Boolean

/**
 * Refreshes [RemoteMediaPolicy] with RFC 6052 network-specific NAT64 prefixes discovered from the
 * active network (OS link properties and/or RFC 7050 `ipv4only.arpa` resolution) when the cached
 * detection is stale or [force] is true.
 *
 * Transient DNS errors or timeouts retain previously detected prefixes so DNS disruption cannot
 * clear NAT64 SSRF protection; only a definitive OS link update or definitive `ipv4only.arpa`
 * answer replaces them.
 */
internal expect suspend fun refreshPlatformNat64PrefixesIfStale(force: Boolean = false)

/**
 * Installs platform NAT64 prefix monitoring (startup probe plus OS network-change callbacks where
 * supported) so [RemoteMediaPolicy] stays current across network switches.
 */
expect fun startPlatformNat64PrefixMonitoring(platformContext: PlatformContext)
