package mobi.giza.compose.network

import io.ktor.http.Url
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-controlled preferences for automatic remote media loading.
 *
 * Post media defaults to tap-to-load (`false`) to protect viewer IP/timing privacy against
 * untrusted posts. Profile avatars default to loading (`true`) over [SafeRemoteMediaHttpClient]
 * so profiles that already have a relay photo display it and Jdenticon acts strictly as a
 * fallback; callers may still opt out via [RemoteMediaPolicy.setAutoLoadProfileAvatars].
 */
data class RemoteMediaPreferences(
    val autoLoadPostMedia: Boolean = false,
    val autoLoadProfileAvatars: Boolean = true,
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

    /** A link preview reads at most this much of a page, and stops at `</head>` before it. */
    const val MAX_PAGE_RESPONSE_BYTES = 512L * 1024L

    /** A link preview's image is not fetched past this; the preview goes without one. */
    const val MAX_PREVIEW_IMAGE_RESPONSE_BYTES = 2L * 1024L * 1024L
    const val MAX_REDIRECTS = 3
    const val CONNECT_TIMEOUT_MS = 10_000L
    const val REQUEST_TIMEOUT_MS = 15_000L
    const val SOCKET_TIMEOUT_MS = 10_000L

    /**
     * An RFC 6052 Network-Specific Prefix (NSP) used by a local NAT64 gateway.
     * Valid prefix lengths per RFC 6052 Section 2.2 are `/32`, `/40`, `/48`, `/56`, `/64`, `/96`.
     */
    data class Nat64Prefix(
        val prefixBytes: ByteArray,
        val prefixLengthBits: Int,
    ) {
        init {
            require(prefixLengthBits in VALID_NAT64_PREFIX_LENGTHS) {
                "Unsupported RFC 6052 NAT64 prefix length: /$prefixLengthBits"
            }
            require(prefixBytes.size == prefixLengthBits / 8) {
                "Prefix byte length (${prefixBytes.size}) does not match /$prefixLengthBits"
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Nat64Prefix) return false
            return prefixLengthBits == other.prefixLengthBits && prefixBytes.contentEquals(other.prefixBytes)
        }

        override fun hashCode(): Int = 31 * prefixLengthBits + prefixBytes.contentHashCode()
    }

    private val VALID_NAT64_PREFIX_LENGTHS = setOf(32, 40, 48, 56, 64, 96)

    private data class DetectedNat64Snapshot(
        val prefixes: List<Nat64Prefix> = emptyList(),
        val verifiedForCurrentNetwork: Boolean = false,
    )

    private data class EffectiveNat64State(
        val prefixes: List<Nat64Prefix>,
        val verified: Boolean,
    )

    @Volatile
    private var manualNat64Prefixes: List<Nat64Prefix> = emptyList()

    @Volatile
    private var detectedNat64Snapshot: DetectedNat64Snapshot = DetectedNat64Snapshot()

    private fun copyPrefix(prefix: Nat64Prefix): Nat64Prefix =
        prefix.copy(prefixBytes = prefix.prefixBytes.copyOf())

    private fun mergePrefixes(manual: List<Nat64Prefix>, detected: List<Nat64Prefix>): List<Nat64Prefix> {
        if (manual.isEmpty()) return detected
        if (detected.isEmpty()) return manual
        return (manual + detected).distinct()
    }

    private fun currentEffectiveNat64State(): EffectiveNat64State {
        val manual = manualNat64Prefixes
        val detected = detectedNat64Snapshot
        return EffectiveNat64State(
            prefixes = mergePrefixes(manual, detected.prefixes),
            verified = manual.isNotEmpty() || (detected.verifiedForCurrentNetwork && detected.prefixes.isNotEmpty()),
        )
    }

    /**
     * Returns the merged set of manually configured and automatically detected RFC 6052
     * network-specific NAT64 prefixes currently enforced by [isDisallowedLocalOrPrivateHost].
     */
    fun currentNat64Prefixes(): List<Nat64Prefix> = currentEffectiveNat64State().prefixes.map(::copyPrefix)

    /**
     * `true` ONLY when either:
     * - at least one manual NAT64 prefix is configured (`manualNat64Prefixes`), OR
     * - the **current** network discovery generation positively verified an active OS
     *   (`LinkProperties.nat64Prefix`) or DNS64 (`ipv4only.arpa` AAAA) prefix
     *   (`detectedNat64Snapshot.verifiedForCurrentNetwork && detectedNat64Snapshot.prefixes.isNotEmpty()`).
     *
     * Stale cached prefixes are STILL retained in [currentNat64Prefixes] across network changes or
     * transient DNS errors/empty-AAAA answers so known past NAT64 prefixes stay blocked, while
     * [isNat64ProtectionVerified] becomes `false` atomically via [detectedNat64Snapshot] on any
     * network transition or unverified probe so an unknown new NAT64 NSP cannot bypass filtering via
     * literal IPv6 URLs or attacker-controlled AAAA records (Kimi-P1 #5 / M4).
     */
    fun isNat64ProtectionVerified(): Boolean = currentEffectiveNat64State().verified

    /**
     * Atomically evaluates both [isDisallowedLocalOrPrivateHost] and [isUnverifiedNat64RiskHost]
     * against a single immutable NAT64 snapshot read so concurrent prefix/verification transitions
     * can never observe a torn `(prefixes, verified)` pair.
     */
    fun isDisallowedOrUnverifiedRemoteMediaHost(rawHost: String): Boolean {
        val state = currentEffectiveNat64State()
        return isDisallowedLocalOrPrivateHost(rawHost, state.prefixes) ||
            isUnverifiedNat64RiskHost(rawHost, state.verified, state.prefixes)
    }

    internal enum class ResolvedIpDecision {
        ALLOW,
        SKIP_UNVERIFIED_NAT64_IPV6,
        REJECT_HOST,
    }

    private fun classifyResolvedRemoteMediaIp(
        rawIp: String,
        state: EffectiveNat64State,
    ): ResolvedIpDecision = when {
        isDisallowedLocalOrPrivateHost(rawIp, state.prefixes) -> ResolvedIpDecision.REJECT_HOST
        isUnverifiedNat64RiskHost(rawIp, state.verified, state.prefixes) -> ResolvedIpDecision.SKIP_UNVERIFIED_NAT64_IPV6
        else -> ResolvedIpDecision.ALLOW
    }

    /**
     * Filters DNS-resolved IP strings against a single immutable NAT64 snapshot.
     *
     * Any disallowed local/private IP (including private IPv4 embedded in a known/stale NAT64
     * prefix) rejects the entire host and returns an empty list to block split-horizon or
     * dual-record SSRF. On networks where NAT64 prefix verification is unavailable, unverified
     * non-WKP IPv6 candidates are skipped so dual-stack CDN hosts can still connect via safe
     * public IPv4 addresses, while IPv6-only hosts still fail closed with an empty list.
     */
    internal fun filterValidatedRemoteMediaIps(rawIps: Collection<String>): List<String> {
        if (rawIps.isEmpty()) return emptyList()
        val state = currentEffectiveNat64State()
        val validated = ArrayList<String>(rawIps.size)
        for (rawIp in rawIps) {
            when (classifyResolvedRemoteMediaIp(rawIp, state)) {
                ResolvedIpDecision.REJECT_HOST -> return emptyList()
                ResolvedIpDecision.SKIP_UNVERIFIED_NAT64_IPV6 -> Unit
                ResolvedIpDecision.ALLOW -> validated += rawIp
            }
        }
        return validated
    }

    /**
     * Returns `true` when [rawHost] is an IPv6 literal outside the already-validated well-known
     * `64:ff9b::/96` prefix while [isNat64ProtectionVerified] is `false`.
     */
    fun isUnverifiedNat64RiskHost(rawHost: String): Boolean {
        val state = currentEffectiveNat64State()
        return isUnverifiedNat64RiskHost(rawHost, state.verified, state.prefixes)
    }

    private fun isUnverifiedNat64RiskHost(
        rawHost: String,
        verified: Boolean,
        nat64Prefixes: List<Nat64Prefix>,
    ): Boolean {
        if (verified) return false
        val normalized = rawHost.trim().lowercase().trimEnd('.')
        val unbracketed = if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized.substring(1, normalized.length - 1)
        } else {
            normalized
        }
        if (':' !in unbracketed) return false
        val h = parseIpv6Hextets(unbracketed) ?: return true
        // Well-known 64:ff9b::/96 has its embedded IPv4 validated directly by isDisallowedIpv6.
        if (h[0] == 0x0064 && h[1] == 0xff9b && h[2] == 0 && h[3] == 0 && h[4] == 0 && h[5] == 0) {
            return isDisallowedIpv6(h, nat64Prefixes)
        }
        return true
    }

    /** Returns `true` if [rawIp] is an authoritative RFC 7050 `ipv4only.arpa` IPv4 WKA (`192.0.0.170` or `192.0.0.171`). */
    fun isIpv4OnlyArpaWellKnownIpv4(rawIp: String): Boolean {
        val ipv4 = parseStrictDecimalIpv4(rawIp.trim().split('.')) ?: return false
        return ipv4[0] == 192 && ipv4[1] == 0 && ipv4[2] == 0 && (ipv4[3] == 170 || ipv4[3] == 171)
    }

    /**
     * Configures additional RFC 6052 network-specific NAT64 prefixes (e.g. `"2001:db8:1::/96"` or
     * `"2001:67c:2b0:db32::/64"`). Any IPv6 address matching a configured prefix has its embedded
     * IPv4 address extracted per RFC 6052 and checked against [isDisallowedIpv4].
     */
    fun setNat64Prefixes(cidrs: Collection<String>) {
        manualNat64Prefixes = cidrs.mapNotNull(::parseNat64PrefixOrNull).distinct()
    }

    /** Configures additional RFC 6052 network-specific NAT64 prefixes directly without CIDR round-tripping. */
    fun setNat64Prefixes(prefixes: List<Nat64Prefix>) {
        manualNat64Prefixes = prefixes.map(::copyPrefix).distinct()
    }

    /**
     * Updates the auto-detected RFC 6052 network-specific NAT64 prefixes (from OS link properties
     * or RFC 7050 `ipv4only.arpa` discovery) without clobbering manually configured prefixes.
     *
     * [verifiedForCurrentNetwork] records whether the current network discovery generation
     * positively verified those prefixes for the active network.
     */
    fun setDetectedNat64Prefixes(
        prefixes: List<Nat64Prefix>,
        verifiedForCurrentNetwork: Boolean = prefixes.isNotEmpty(),
    ) {
        val distinct = prefixes.map(::copyPrefix).distinct()
        detectedNat64Snapshot = DetectedNat64Snapshot(
            prefixes = distinct,
            verifiedForCurrentNetwork = verifiedForCurrentNetwork && distinct.isNotEmpty(),
        )
    }

    /**
     * Invalidates positive NAT64 verification for the current network (e.g., on network change or
     * when starting a fresh discovery generation) while keeping previously detected prefixes in
     * [detectedNat64Snapshot] so they remain enforced as a conservative blocklist.
     */
    fun invalidateDetectedNat64Verification() {
        detectedNat64Snapshot = detectedNat64Snapshot.copy(verifiedForCurrentNetwork = false)
    }

    /** Clears all configured and auto-detected network-specific NAT64 prefixes. */
    fun clearNat64Prefixes() {
        manualNat64Prefixes = emptyList()
        detectedNat64Snapshot = DetectedNat64Snapshot()
    }

    /** Parses an RFC 6052 NAT64 prefix in CIDR notation (e.g. `2001:67c:2b0:db32::/96`), or `null` if invalid. */
    fun parseNat64PrefixOrNull(cidr: String): Nat64Prefix? {
        val trimmed = cidr.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) return null
        val prefixLen = trimmed.substring(slash + 1).toIntOrNull() ?: return null
        if (prefixLen !in VALID_NAT64_PREFIX_LENGTHS) return null
        val addrPart = trimmed.substring(0, slash).removePrefix("[").removeSuffix("]")
        val hextets = parseIpv6Hextets(addrPart) ?: return null
        val bytes = hextetsToBytes(hextets)
        return Nat64Prefix(bytes.copyOfRange(0, prefixLen / 8), prefixLen)
    }

    /**
     * Extracts RFC 6052 NAT64 prefixes from IPv6 addresses returned by RFC 7050 resolution of
     * `ipv4only.arpa` (well-known IPv4 addresses `192.0.0.170` and `192.0.0.171`).
     *
     * Enforces RFC 6052 §2.2 / RFC 7050 §3 zero-suffix validation on all sub-`/96` prefix lengths
     * (`u` byte 8 and trailing suffix bytes after the embedded 32-bit IPv4 address MUST be zero in
     * DNS64-synthesized `ipv4only.arpa` answers). Because `192.0.0.{170,171}` ends in non-zero
     * octet `0xaa` / `0xab`, a longer `/96` prefix whose upper bits happen to contain `c000:00aa`
     * has non-zero bytes `12..15` and therefore never falsely matches or over-blocks shorter `/32`
     * – `/64` prefixes, while distinct multi-prefix AAAA records (e.g. a `/96` record plus a
     * zero-suffixed `/32` record) are all retained.
     */
    fun detectNat64PrefixesFromIpv4OnlyArpa(resolvedIpv6Addresses: Collection<String>): List<Nat64Prefix> {
        val lengths = listOf(96, 64, 56, 48, 40, 32)
        val detected = linkedSetOf<Nat64Prefix>()

        for (raw in resolvedIpv6Addresses) {
            val cleaned = raw.trim().removePrefix("[").removeSuffix("]")
            val hextets = parseIpv6Hextets(cleaned) ?: continue
            val bytes = hextetsToBytes(hextets)
            for (len in lengths) {
                if (!hasZeroRfc6052ReservedAndSuffix(bytes, len)) continue
                val ipv4 = extractRfc6052Ipv4(bytes, len)
                if (ipv4[0] == 192 && ipv4[1] == 0 && ipv4[2] == 0 && (ipv4[3] == 170 || ipv4[3] == 171)) {
                    detected += Nat64Prefix(bytes.copyOfRange(0, len / 8), len)
                }
            }
        }
        return detected.toList()
    }

    /**
     * Verifies RFC 6052 §2.2 `u` octet (`bytes[8] == 0`) and zero trailing suffix octets after
     * the embedded IPv4 address for sub-`/96` DNS64-synthesized `ipv4only.arpa` records.
     */
    private fun hasZeroRfc6052ReservedAndSuffix(bytes: ByteArray, prefixLengthBits: Int): Boolean {
        if (prefixLengthBits == 96) return true
        if ((bytes[8].toInt() and 0xff) != 0) return false
        val suffixStartByte = when (prefixLengthBits) {
            64 -> 13
            56 -> 12
            48 -> 11
            40 -> 10
            32 -> 9
            else -> return false
        }
        for (i in suffixStartByte..15) {
            if ((bytes[i].toInt() and 0xff) != 0) return false
        }
        return true
    }

    private fun hextetsToBytes(h: IntArray): ByteArray {
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((h[i] ushr 8) and 0xff).toByte()
            bytes[i * 2 + 1] = (h[i] and 0xff).toByte()
        }
        return bytes
    }

    /** Extracts the 4 embedded IPv4 octets from [bytes] per RFC 6052 Section 2.2 (skipping byte 8 `u`). */
    private fun extractRfc6052Ipv4(bytes: ByteArray, prefixLengthBits: Int): IntArray = when (prefixLengthBits) {
        32 -> intArrayOf(
            bytes[4].toInt() and 0xff,
            bytes[5].toInt() and 0xff,
            bytes[6].toInt() and 0xff,
            bytes[7].toInt() and 0xff,
        )
        40 -> intArrayOf(
            bytes[5].toInt() and 0xff,
            bytes[6].toInt() and 0xff,
            bytes[7].toInt() and 0xff,
            bytes[9].toInt() and 0xff,
        )
        48 -> intArrayOf(
            bytes[6].toInt() and 0xff,
            bytes[7].toInt() and 0xff,
            bytes[9].toInt() and 0xff,
            bytes[10].toInt() and 0xff,
        )
        56 -> intArrayOf(
            bytes[7].toInt() and 0xff,
            bytes[9].toInt() and 0xff,
            bytes[10].toInt() and 0xff,
            bytes[11].toInt() and 0xff,
        )
        64 -> intArrayOf(
            bytes[9].toInt() and 0xff,
            bytes[10].toInt() and 0xff,
            bytes[11].toInt() and 0xff,
            bytes[12].toInt() and 0xff,
        )
        96 -> intArrayOf(
            bytes[12].toInt() and 0xff,
            bytes[13].toInt() and 0xff,
            bytes[14].toInt() and 0xff,
            bytes[15].toInt() and 0xff,
        )
        else -> error("Unsupported RFC 6052 prefix length: $prefixLengthBits")
    }

    private fun matchesNat64Prefix(bytes: ByteArray, prefix: Nat64Prefix): Boolean {
        val lenBytes = prefix.prefixBytes.size
        for (i in 0 until lenBytes) {
            if (bytes[i] != prefix.prefixBytes[i]) return false
        }
        return true
    }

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
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f || it == '\\' }) return null
        val authority = trimmed.substringAfter("://", missingDelimiterValue = "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        if ('@' in authority || !hasValidOptionalPort(authority)) return null
        val parsed = try {
            Url(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (!parsed.protocol.name.equals("https", ignoreCase = true)) return null
        if (parsed.user != null || parsed.password != null) return null
        if (parsed.port !in 1..65535) return null
        val host = parsed.host.trim()
        if (host.isEmpty() || isDisallowedOrUnverifiedRemoteMediaHost(host)) return null
        return trimmed
    }

    internal fun hasValidOptionalPort(authority: String): Boolean {
        val portToken = if (authority.startsWith('[')) {
            val closing = authority.indexOf(']')
            if (closing < 0) return false
            val afterBracket = authority.substring(closing + 1)
            if (afterBracket.isEmpty()) return true
            if (!afterBracket.startsWith(':')) return false
            afterBracket.substring(1)
        } else {
            val colon = authority.indexOf(':')
            if (colon < 0) return true
            if (authority.indexOf(':', colon + 1) >= 0) return false
            authority.substring(colon + 1)
        }
        if (portToken.isEmpty() || !portToken.all { it in '0'..'9' }) return false
        val port = portToken.toIntOrNull() ?: return false
        return port in 1..65535
    }

    fun isAllowedMediaContentType(contentType: String?): Boolean {
        val raw = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val mime = raw.substringBefore(';').trim().lowercase()
        return mime.startsWith("image/") ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream"
    }

    /** HTML, the only thing a link preview reads a page as. docs/link-previews.md, D6. */
    fun isAllowedPageContentType(contentType: String?): Boolean {
        val raw = contentType?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val mime = raw.substringBefore(';').trim().lowercase()
        return mime == "text/html" || mime == "application/xhtml+xml"
    }

    fun isResponseContentLengthWithinLimit(contentLength: Long?): Boolean =
        contentLength == null || contentLength in 0L..MAX_IMAGE_RESPONSE_BYTES

    fun isDisallowedLocalOrPrivateHost(rawHost: String): Boolean =
        isDisallowedLocalOrPrivateHost(rawHost, currentNat64Prefixes())

    private fun isDisallowedLocalOrPrivateHost(
        rawHost: String,
        nat64Prefixes: List<Nat64Prefix>,
    ): Boolean {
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
            return isDisallowedIpv6(hextets, nat64Prefixes)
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

    private fun isDisallowedIpv6(
        h: IntArray,
        nat64Prefixes: List<Nat64Prefix>,
    ): Boolean {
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
        // ISATAP IPv4-embedded interface identifier (RFC 5214): ::{0000,0100,0200,0300}:5efe:a.b.c.d
        // Intra-site tunneling mechanism; reject unconditionally under any routing prefix.
        if ((h[4] and 0xfcff) == 0 && h[5] == 0x5efe) return true
        // Teredo tunneling 2001:0000::/32 (RFC 4380) embeds obfuscated IPv4 client endpoints.
        if (h[0] == 0x2001 && h[1] == 0x0000) return true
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
        // Configured and auto-detected RFC 6052 network-specific NAT64 prefixes
        if (nat64Prefixes.isNotEmpty()) {
            val bytes = hextetsToBytes(h)
            for (prefix in nat64Prefixes) {
                if (matchesNat64Prefix(bytes, prefix)) {
                    val ipv4 = extractRfc6052Ipv4(bytes, prefix.prefixLengthBits)
                    if (isDisallowedIpv4(ipv4[0], ipv4[1], ipv4[2], ipv4[3])) return true
                }
            }
        }
        return false
    }
}
