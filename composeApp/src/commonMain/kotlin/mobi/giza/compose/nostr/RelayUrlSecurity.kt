package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.isLocalHost
import kotlin.concurrent.Volatile
import mobi.giza.compose.getPlatform

/**
 * Enforces encrypted WebSocket (`wss://`) relay URLs by default, disallowing cleartext `ws://`
 * and `http://` relay URLs except for loopback hosts when explicitly opted into development mode
 * via [ALLOW_LOOPBACK_WS_ENV].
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
     */
    fun normalizeAllowedRelayUrlOrNull(
        rawUrl: String,
        allowLoopbackCleartext: Boolean = isLoopbackCleartextAllowed(),
    ): NormalizedRelayUrl? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("ws://", ignoreCase = true) -> {
                if (!allowLoopbackCleartext) return null
                trimmed
            }
            else -> return null
        }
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

    internal fun isLoopbackRelay(normalized: NormalizedRelayUrl): Boolean {
        if (normalized.isLocalHost()) return true
        val host = extractHost(normalized.url) ?: return false
        return host == "localhost" ||
            host == "::1" ||
            host == "[::1]" ||
            isLoopbackIpv4(host)
    }

    private fun extractHost(url: String): String? {
        val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return null
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            return if (end > 0) hostPort.substring(0, end + 1).lowercase() else null
        }
        return hostPort.substringBefore(':').lowercase().takeIf { it.isNotEmpty() }
    }

    private fun isLoopbackIpv4(host: String): Boolean {
        val octets = host.split('.')
        if (octets.size != 4) return false
        val nums = octets.map { it.toIntOrNull() ?: return false }
        return nums[0] == 127 && nums.all { it in 0..255 }
    }
}
