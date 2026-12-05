package mobi.giza.bridge

import co.touchlab.kermit.Logger
import java.net.URI
import java.net.URISyntaxException

/**
 * Security policy and resource bounds for Nostr relay URLs and WebSocket framing
 * used by `giza-agent-bridge`.
 *
 * Production builds require `wss://`. Cleartext `ws://` is permitted strictly for
 * loopback addresses (`localhost`, `127.0.0.0/8`, `[::1]`) only when explicitly opted in
 * via `GIZA_ALLOW_LOOPBACK_WS=1|true|yes` (or test override).
 */
object BridgeRelayUrlPolicy {
    private val logger = Logger.withTag("BridgeRelayUrlPolicy")

    const val LOOPBACK_WS_ENV_VAR = "GIZA_ALLOW_LOOPBACK_WS"
    const val MAX_URL_LENGTH = 2048
    const val MAX_ROOM_RELAYS = 16
    const val MAX_RELAYS_PER_PUBLISH = 16
    const val MAX_SUBSCRIPTION_RELAYS = 64
    const val MAX_PUBLISH_CONCURRENCY = 8
    const val MAX_FRAME_BYTES = 2L * 1024L * 1024L
    const val WS_INCOMING_CHANNEL_CAPACITY = 256
    const val WS_OUTGOING_CHANNEL_CAPACITY = 256

    @Volatile
    internal var allowLoopbackCleartextOverride: Boolean? = null

    fun isLoopbackCleartextEnabled(): Boolean {
        allowLoopbackCleartextOverride?.let { return it }
        val env = System.getenv(LOOPBACK_WS_ENV_VAR)?.trim()?.lowercase()
        return env == "1" || env == "true" || env == "yes"
    }

    fun isStrictLoopbackHost(host: String): Boolean {
        val raw = host.trim().lowercase()
        if (raw.isEmpty()) return false
        val unbracketed = if (raw.startsWith("[") && raw.endsWith("]")) {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }
        if (unbracketed == "localhost") return true
        if (unbracketed == "::1" || unbracketed == "0:0:0:0:0:0:0:1") return true
        val parts = unbracketed.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            val n = part.toIntOrNull() ?: return false
            if (n !in 0..255 || part != n.toString()) return false
            n
        }
        return octets[0] == 127
    }

    fun normalizeAllowedRelayUrlOrNull(
        raw: String,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextEnabled(),
    ): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.userInfo != null) return null
        if (uri.rawFragment != null) return null
        if (uri.port == 0 || uri.port > 65535) return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        when (scheme) {
            "wss" -> Unit
            "ws" -> if (!allowLoopbackCleartext || !isStrictLoopbackHost(host)) return null
            else -> return null
        }
        val authority = uri.rawAuthority?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$authority$path$query"
    }

    fun sanitizeRelayUrls(
        rawRelays: Collection<String>,
        maxCount: Int = MAX_RELAYS_PER_PUBLISH,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextEnabled(),
    ): List<String> {
        if (maxCount <= 0) return emptyList()
        val result = ArrayList<String>(minOf(rawRelays.size, maxCount))
        val seen = HashSet<String>()
        var truncatedCount = 0
        for (raw in rawRelays) {
            val normalized = normalizeAllowedRelayUrlOrNull(raw, allowLoopbackCleartext) ?: continue
            if (seen.add(normalized)) {
                if (result.size < maxCount) {
                    result += normalized
                } else {
                    truncatedCount += 1
                }
            }
        }
        if (truncatedCount > 0) {
            logger.w("Truncated $truncatedCount relay URL(s) exceeding cap ($maxCount)")
        }
        return result
    }

    /**
     * Resolves relay URLs while failing closed whenever a caller supplied a nonempty relay list
     * whose entries were all rejected by policy.
     *
     * Only an originally empty (or all-blank) [requestedRelays] list falls back to [fallbackRelays].
     */
    fun resolveAllowedRelaysOrDefault(
        requestedRelays: Collection<String>,
        fallbackRelays: Collection<String>,
        maxCount: Int = MAX_RELAYS_PER_PUBLISH,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextEnabled(),
    ): List<String> {
        val nonBlankRequested = requestedRelays.filter { it.isNotBlank() }
        if (nonBlankRequested.isEmpty()) {
            return sanitizeRelayUrls(
                rawRelays = fallbackRelays,
                maxCount = maxCount,
                allowLoopbackCleartext = allowLoopbackCleartext,
            )
        }
        return sanitizeRelayUrls(
            rawRelays = nonBlankRequested,
            maxCount = maxCount,
            allowLoopbackCleartext = allowLoopbackCleartext,
        )
    }
}
