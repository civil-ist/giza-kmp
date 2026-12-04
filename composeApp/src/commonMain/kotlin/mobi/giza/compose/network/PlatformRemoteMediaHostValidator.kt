package mobi.giza.compose.network

/**
 * Verifies that [host] does not resolve to any loopback, link-local, or private IP address.
 */
internal expect fun isRemoteMediaHostResolvablePublic(host: String): Boolean
