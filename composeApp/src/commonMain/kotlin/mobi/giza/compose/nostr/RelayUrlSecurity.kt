package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import kotlin.concurrent.Volatile
import mobi.giza.compose.getPlatform

/**
 * Enforces encrypted WebSocket (`wss://`) relay URLs by default, disallowing cleartext `ws://`
 * and `http://` relay URLs except for strict loopback hosts (`localhost`, `127.0.0.0/8`, `[::1]`)
 * when explicitly opted into development mode via [ALLOW_LOOPBACK_WS_ENV].
 */
object RelayUrlSecurity {
    const val ALLOW_LOOPBACK_WS_ENV = "GIZA_ALLOW_LOOPBACK_WS"

    @Volatile
    internal var allowLoopbackCleartextOverride: Boolean? = null

    fun isLoopbackCleartextAllowed(): Boolean {
        allowLoopbackCleartextOverride?.let { return it }
        val raw = getPlatform().env(ALLOW_LOOPBACK_WS_ENV)?.trim()?.lowercase()
        return raw == "1" || raw == "true" || raw == "yes"
    }

    /**
     * Normalizes [rawUrl] if it is an allowed relay URL, or returns null.
     *
     * - `wss://` is allowed (and `https://` is upgraded to `wss://`).
     * - `http://` is always rejected (never downgraded to cleartext `ws://`).
     * - `ws://` is rejected unless [allowLoopbackCleartext] is true AND the host is strictly loopback.
     * - Embedded userinfo credentials (`user@host`) are rejected.
     */
    fun normalizeAllowedRelayUrlOrNull(
        rawUrl: String,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextAllowed(),
    ): NormalizedRelayUrl? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val candidate = when {
            trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("ws://", ignoreCase = true) -> {
                if (!allowLoopbackCleartext) return null
                trimmed
            }
            else -> return null
        }
        val rawAuthority = candidate.substringAfter("://", missingDelimiterValue = "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        if (rawAuthority.isEmpty() || '@' in rawAuthority) return null

        val normalized = RelayUrlNormalizer.normalizeOrNull(candidate) ?: return null
        if (normalized.url.startsWith("ws://", ignoreCase = true)) {
            if (!allowLoopbackCleartext || !isLoopbackRelay(normalized)) return null
        }
        return normalized
    }

    fun isAllowedRelayUrl(
        rawUrl: String,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextAllowed(),
    ): Boolean = normalizeAllowedRelayUrlOrNull(rawUrl, allowLoopbackCleartext) != null

    /**
     * Returns true ONLY for strict loopback hosts (`localhost`, `127.0.0.0/8`, `::1` / `[::1]`).
     * Does NOT delegate to Quartz's `isLocalHost()`, which also matches RFC 1918 LAN,
     * link-local, CGNAT, IPv6 ULA, `.local`, `.lan`, and single-label hostnames.
     */
    internal fun isLoopbackRelay(normalized: NormalizedRelayUrl): Boolean {
        val host = extractHost(normalized.url) ?: return false
        return isStrictLoopbackHost(host)
    }

    internal fun isStrictLoopbackHost(rawHost: String): Boolean {
        val trimmed = rawHost.trim().lowercase()
        if (trimmed.isEmpty()) return false
        val unbracketed = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        if (unbracketed == "localhost") return true
        if (unbracketed == "::1" || unbracketed == "0:0:0:0:0:0:0:1") return true
        return isStrictLoopbackIpv4(unbracketed)
    }

    private fun extractHost(url: String): String? {
        val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return null
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end <= 1) return null
            val trailing = authority.substring(end + 1)
            if (trailing.isNotEmpty() && !trailing.startsWith(":")) return null
            return authority.substring(0, end + 1).lowercase()
        }
        return authority.substringBefore(':').lowercase().takeIf { it.isNotEmpty() }
    }

    private fun isStrictLoopbackIpv4(host: String): Boolean {
        val octets = host.split('.')
        if (octets.size != 4) return false
        val nums = octets.map { part ->
            val n = part.toIntOrNull() ?: return false
            if (n !in 0..255 || part != n.toString()) return false
            n
        }
        return nums[0] == 127
    }
}
