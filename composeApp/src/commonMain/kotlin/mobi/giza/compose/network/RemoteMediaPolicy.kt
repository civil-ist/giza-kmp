package mobi.giza.compose.network

import io.ktor.http.Url
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-controlled preferences for automatic remote media loading.
 *
 * Defaults fail closed to protect viewer IP/timing privacy and prevent automatic
 * client-side requests triggered by untrusted posts or profiles.
 */
data class RemoteMediaPreferences(
    val autoLoadPostMedia: Boolean = false,
    val autoLoadProfileAvatars: Boolean = false,
)

/**
 * URL, destination, redirect, and response bounds for remote media fetches.
 *
 * Enforces HTTPS-only public destinations and rejects loopback, link-local,
 * RFC1918/ULA private, single-label, and obfuscated numeric hosts.
 */
object RemoteMediaPolicy {
    const val MAX_URL_LENGTH = 2048
    const val MAX_IMAGE_RESPONSE_BYTES = 10L * 1024L * 1024L
    const val MAX_REDIRECTS = 3
    const val CONNECT_TIMEOUT_MS = 10_000L
    const val REQUEST_TIMEOUT_MS = 15_000L
    const val SOCKET_TIMEOUT_MS = 10_000L

    private val _preferences = MutableStateFlow(RemoteMediaPreferences())
    val preferences: StateFlow<RemoteMediaPreferences> = _preferences.asStateFlow()

    fun setAutoLoadPostMedia(enabled: Boolean) {
        _preferences.value = _preferences.value.copy(autoLoadPostMedia = enabled)
    }

    fun setAutoLoadProfileAvatars(enabled: Boolean) {
        _preferences.value = _preferences.value.copy(autoLoadProfileAvatars = enabled)
    }

    fun updatePreferences(newPreferences: RemoteMediaPreferences) {
        _preferences.value = newPreferences
    }

    internal fun resetPreferences() {
        _preferences.value = RemoteMediaPreferences()
    }

    /**
     * Returns the trimmed URL if it is an `https://` URL targeting a non-local,
     * non-private host without embedded credentials; otherwise returns `null`.
     */
    fun validateRemoteMediaUrlOrNull(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val parsed = try {
            Url(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (!parsed.protocol.name.equals("https", ignoreCase = true)) return null
        if (parsed.user != null || parsed.password != null) return null
        if (parsed.port !in 1..65535) return null
        val host = parsed.host.trim()
        if (host.isEmpty() || isDisallowedLocalOrPrivateHost(host)) return null
        return trimmed
    }

    fun isAllowedMediaContentType(contentType: String?): Boolean {
        val raw = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val mime = raw.substringBefore(';').trim().lowercase()
        return mime.startsWith("image/") ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream"
    }

    fun isResponseContentLengthWithinLimit(contentLength: Long?): Boolean =
        contentLength == null || contentLength in 0L..MAX_IMAGE_RESPONSE_BYTES

    fun isDisallowedLocalOrPrivateHost(rawHost: String): Boolean {
        val normalized = rawHost.trim().lowercase().trimEnd('.')
        if (normalized.isEmpty()) return true
        val unbracketed = if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized.substring(1, normalized.length - 1)
        } else {
            normalized
        }
        if (unbracketed.isEmpty()) return true
        if (unbracketed == "localhost" ||
            unbracketed.endsWith(".localhost") ||
            unbracketed.endsWith(".local") ||
            unbracketed.endsWith(".internal") ||
            unbracketed.endsWith(".home.arpa") ||
            unbracketed.endsWith(".lan") ||
            unbracketed.endsWith(".localdomain")
        ) {
            return true
        }

        // IPv6 literal
        if (':' in unbracketed) {
            val hextets = parseIpv6Hextets(unbracketed) ?: return true
            return isDisallowedIpv6(hextets)
        }

        // Numeric / obfuscated IPv4 check (e.g., 127.0.0.1, 127.1, 0177.0.0.1, 2130706433, 0x7f000001)
        val labels = unbracketed.split('.')
        if (labels.any { it.isEmpty() }) return true
        if (labels.all { isNumericIpLabel(it) }) {
            val ipv4 = parseStrictDecimalIpv4(labels) ?: return true
            return isDisallowedIpv4(ipv4[0], ipv4[1], ipv4[2], ipv4[3])
        }

        // Reject single-label hostnames (e.g., "intranet", "metadata", "router")
        if (labels.size < 2) return true

        return false
    }

    private fun isNumericIpLabel(label: String): Boolean {
        if (label.startsWith("0x")) {
            return label.length > 2 && label.substring(2).all { it in '0'..'9' || it in 'a'..'f' }
        }
        return label.all { it in '0'..'9' }
    }

    private fun parseStrictDecimalIpv4(labels: List<String>): IntArray? {
        if (labels.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = labels[i]
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255 || part != value.toString()) return null
            octets[i] = value
        }
        return octets
    }

    private fun isDisallowedIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
        if (a == 0) return true // 0.0.0.0/8
        if (a == 10) return true // 10.0.0.0/8
        if (a == 100 && b in 64..127) return true // 100.64.0.0/10 CGNAT
        if (a == 127) return true // 127.0.0.0/8 loopback
        if (a == 169 && b == 254) return true // 169.254.0.0/16 link-local & cloud metadata
        if (a == 172 && b in 16..31) return true // 172.16.0.0/12
        if (a == 192 && b == 168) return true // 192.168.0.0/16
        if (a == 192 && b == 0 && c == 0) return true // 192.0.0.0/24
        if (a == 192 && b == 0 && c == 2) return true // 192.0.2.0/24 TEST-NET-1
        if (a == 198 && (b == 18 || b == 19)) return true // 198.18.0.0/15
        if (a == 198 && b == 51 && c == 100) return true // 198.51.100.0/24 TEST-NET-2
        if (a == 203 && b == 0 && c == 113) return true // 203.0.113.0/24 TEST-NET-3
        if (a >= 224) return true // multicast + reserved + broadcast
        return d < 0 || d > 255
    }

    private fun parseIpv6Hextets(raw: String): IntArray? {
        val withoutZone = raw.substringBefore('%')
        val doubleColonParts = withoutZone.split("::")
        if (doubleColonParts.size > 2) return null

        fun parseSegmentList(segment: String): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val tokens = segment.split(':')
            val out = ArrayList<Int>(tokens.size)
            for (idx in tokens.indices) {
                val tok = tokens[idx]
                if (tok.isEmpty()) return null
                if ('.' in tok) {
                    // Dotted IPv4 tail only allowed in the final token
                    if (idx != tokens.lastIndex) return null
                    val ipv4 = parseStrictDecimalIpv4(tok.split('.')) ?: return null
                    out += (ipv4[0] shl 8) or ipv4[1]
                    out += (ipv4[2] shl 8) or ipv4[3]
                } else {
                    if (tok.length > 4) return null
                    val value = tok.toIntOrNull(16) ?: return null
                    out += value
                }
            }
            return out
        }

        val left = parseSegmentList(doubleColonParts[0]) ?: return null
        val right = if (doubleColonParts.size == 2) {
            parseSegmentList(doubleColonParts[1]) ?: return null
        } else {
            emptyList()
        }
        val total = left.size + right.size
        if (doubleColonParts.size == 1 && total != 8) return null
        if (doubleColonParts.size == 2 && total >= 8) return null

        val result = IntArray(8)
        for (i in left.indices) result[i] = left[i]
        val rightStart = 8 - right.size
        for (i in right.indices) result[rightStart + i] = right[i]
        return result
    }

    private fun isDisallowedIpv6(h: IntArray): Boolean {
        val allZeroPrefix5 = h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0
        // Unspecified ::
        if (allZeroPrefix5 && h[5] == 0 && h[6] == 0 && h[7] == 0) return true
        // Loopback ::1
        if (allZeroPrefix5 && h[5] == 0 && h[6] == 0 && h[7] == 1) return true
        // IPv4-mapped ::ffff:a.b.c.d or IPv4-compatible ::a.b.c.d
        if (allZeroPrefix5 && (h[5] == 0xffff || h[5] == 0)) {
            val a = (h[6] ushr 8) and 0xff
            val b = h[6] and 0xff
            val c = (h[7] ushr 8) and 0xff
            val d = h[7] and 0xff
            return isDisallowedIpv4(a, b, c, d)
        }
        // IPv4-translated ::ffff:0:a.b.c.d (RFC 2765)
        if (h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0xffff && h[5] == 0) {
            return true
        }
        // NAT64 well-known prefix 64:ff9b::/96 (RFC 6052)
        if (h[0] == 0x0064 && h[1] == 0xff9b && h[2] == 0 && h[3] == 0 && h[4] == 0 && h[5] == 0) {
            val a = (h[6] ushr 8) and 0xff
            val b = h[6] and 0xff
            val c = (h[7] ushr 8) and 0xff
            val d = h[7] and 0xff
            return isDisallowedIpv4(a, b, c, d)
        }
        // NAT64 local-use prefix 64:ff9b:1::/48 (RFC 8215) — non-global; reject the entire /48
        if (h[0] == 0x0064 && h[1] == 0xff9b && h[2] == 0x0001) return true
        // Discard-only 100::/64 (RFC 6666)
        if (h[0] == 0x0100 && h[1] == 0 && h[2] == 0 && h[3] == 0) return true
        // 6to4 2002::/16
        if (h[0] == 0x2002) {
            val a = (h[1] ushr 8) and 0xff
            val b = h[1] and 0xff
            val c = (h[2] ushr 8) and 0xff
            val d = h[2] and 0xff
            if (isDisallowedIpv4(a, b, c, d)) return true
        }
        // Unique Local Addresses fc00::/7
        if ((h[0] and 0xfe00) == 0xfc00) return true
        // Link-local fe80::/10 and deprecated site-local fec0::/10
        if ((h[0] and 0xffc0) == 0xfe80 || (h[0] and 0xffc0) == 0xfec0) return true
        // Multicast ff00::/8
        if ((h[0] and 0xff00) == 0xff00) return true
        // Documentation 2001:db8::/32
        if (h[0] == 0x2001 && h[1] == 0x0db8) return true
        return false
    }
}
