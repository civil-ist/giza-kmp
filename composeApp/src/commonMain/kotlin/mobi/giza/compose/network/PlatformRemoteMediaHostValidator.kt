package mobi.giza.compose.network

import io.ktor.client.HttpClient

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
