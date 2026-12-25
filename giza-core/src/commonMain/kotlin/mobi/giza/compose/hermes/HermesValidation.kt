package mobi.giza.compose.hermes

import mobi.giza.compose.nostr.Relays

object HermesValidation {
    const val DEFAULT_ENDPOINT_URL = "https://agents.civil.ist"
    const val MAX_API_KEY_LENGTH = 4096
    val DEFAULT_GIZA_RELAYS: List<String> = listOf(Relays.ephemeral.url)

    private val SLUG_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,62}$")
    private val RESERVED_NAMES = setOf("default", "main")
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val HOST_REGEX = Regex("^[a-z0-9.-]+$")
    private val ORIGIN_REGEX = Regex("^(https|http|wss)://([^/@?#]+)(/.*)?$", RegexOption.IGNORE_CASE)
    private const val BECH32_CHARS = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val BECH32_GENERATORS = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    fun isValidSlug(value: String): Boolean =
        SLUG_REGEX.matches(value) && value !in RESERVED_NAMES

    fun isValidHex64(value: String): Boolean = HEX_64_REGEX.matches(value)

    fun isValidNpub(value: String): Boolean {
        if (value != value.lowercase() && value != value.uppercase()) return false
        val normalized = value.lowercase()
        if (normalized.length > 90 || !normalized.startsWith("npub1")) return false
        val sep = normalized.lastIndexOf('1')
        if (sep != 4) return false
        val dataPart = normalized.substring(sep + 1)
        if (dataPart.length < 7) return false
        val data = IntArray(dataPart.length)
        for (i in dataPart.indices) {
            val idx = BECH32_CHARS.indexOf(dataPart[i])
            if (idx == -1) return false
            data[i] = idx
        }
        val hrp = normalized.substring(0, sep)
        val expanded = IntArray(hrp.length * 2 + 1 + data.size)
        for (i in hrp.indices) {
            expanded[i] = hrp[i].code shr 5
            expanded[hrp.length + 1 + i] = hrp[i].code and 31
        }
        expanded[hrp.length] = 0
        for (i in data.indices) {
            expanded[hrp.length * 2 + 1 + i] = data[i]
        }
        if (bech32Polymod(expanded) != 1) return false

        var acc = 0
        var bits = 0
        var byteCount = 0
        for (i in 0 until data.size - 6) {
            acc = (acc shl 5) or data[i]
            bits += 5
            while (bits >= 8) {
                bits -= 8
                byteCount += 1
            }
        }
        if (bits >= 5 || ((acc shl (8 - bits)) and 0xff) != 0) return false
        return byteCount == 32
    }

    private fun bech32Polymod(values: IntArray): Int {
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in BECH32_GENERATORS.indices) {
                if (((top ushr i) and 1) != 0) chk = chk xor BECH32_GENERATORS[i]
            }
        }
        return chk
    }

    fun normalizePublicKey(value: String): String? {
        val trimmed = value.trim()
        return when {
            isValidHex64(trimmed) -> trimmed.lowercase()
            isValidNpub(trimmed) -> trimmed.lowercase()
            else -> null
        }
    }

    /**
     * Validates a WSS relay origin (no credentials, path, query, or fragment).
     * Must match the WebSocket schemes accepted by `giza-agent-bridge`.
     */
    fun normalizeRelayOrigin(value: String): String? =
        normalizeOrigin(value, allowedSchemes = setOf("wss"), allowLoopbackHttp = false)

    /**
     * Validates the provisioning server base URL. Requires HTTPS in production;
     * permits loopback HTTP only when [allowLoopbackHttp] is true (tests/local dev).
     */
    fun normalizeEndpointUrl(value: String, allowLoopbackHttp: Boolean = false): String? =
        normalizeOrigin(
            value,
            allowedSchemes = if (allowLoopbackHttp) setOf("https", "http") else setOf("https"),
            allowLoopbackHttp = allowLoopbackHttp,
        )

    private fun normalizeOrigin(
        value: String,
        allowedSchemes: Set<String>,
        allowLoopbackHttp: Boolean,
    ): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() } || '@' in trimmed || '?' in trimmed || '#' in trimmed) {
            return null
        }
        val match = ORIGIN_REGEX.matchEntire(trimmed) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val authority = match.groupValues[2]
        val path = match.groupValues[3]
        if (scheme !in allowedSchemes) return null
        if (path.isNotEmpty() && path != "/") return null

        val colonCount = authority.count { it == ':' }
        if (colonCount > 1) return null
        val hostPart: String
        val portPart: Int?
        if (colonCount == 1) {
            val split = authority.split(':')
            hostPart = split[0].lowercase()
            portPart = split[1].toIntOrNull()
            if (portPart == null || portPart !in 1..65535) return null
        } else {
            hostPart = authority.lowercase()
            portPart = null
        }
        if (hostPart.isEmpty() || !HOST_REGEX.matches(hostPart) || hostPart.startsWith('.') || hostPart.endsWith('.') || ".." in hostPart) {
            return null
        }
        if (scheme == "http" && (!allowLoopbackHttp || (hostPart != "127.0.0.1" && hostPart != "localhost"))) {
            return null
        }
        val defaultPort = (scheme == "https" && portPart == 443) || (scheme == "wss" && portPart == 443) || (scheme == "http" && portPart == 80)
        return if (portPart == null || defaultPort) {
            "$scheme://$hostPart"
        } else {
            "$scheme://$hostPart:$portPart"
        }
    }

    fun validateApiKey(value: String): String? {
        if (value.length > MAX_API_KEY_LENGTH) return "API key must be 4096 characters or fewer."
        if (value.any { it == '\u0000' || it == '\r' || it == '\n' }) {
            return "API key cannot contain control or newline characters."
        }
        return null
    }

    data class DraftErrors(
        val name: String? = null,
        val relays: String? = null,
        val allowedUsers: String? = null,
        val allowedGroups: String? = null,
        val model: String? = null,
        val apiKey: String? = null,
    ) {
        val hasErrors: Boolean
            get() = name != null || relays != null || allowedUsers != null || allowedGroups != null || model != null || apiKey != null
    }

    data class DraftResult(
        val errors: DraftErrors,
        val spec: HermesCreateSpec?,
    )

    fun validateCreateDraft(
        name: String,
        relaysInput: String,
        allowedUsersInput: String,
        allowedGroupsInput: String,
        requireMention: Boolean,
        modelPreset: String,
        modelId: String,
        apiKey: String,
        requiresApiKey: Boolean,
    ): DraftResult {
        val cleanName = name.trim()
        val nameError = when {
            cleanName in RESERVED_NAMES -> "Choose a name other than default or main."
            !SLUG_REGEX.matches(cleanName) -> "Use 1–63 lowercase letters, numbers, or hyphens, starting with a letter or number."
            else -> null
        }

        val rawRelays = relaysInput.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
        val normalizedRelays = LinkedHashSet<String>()
        var relayError: String? = null
        if (rawRelays.isEmpty()) {
            relayError = "Add at least one WSS relay origin."
        } else {
            for (raw in rawRelays) {
                val normalized = normalizeRelayOrigin(raw)
                if (normalized == null) {
                    relayError = "Use valid WSS relay origins without paths or credentials."
                    break
                }
                normalizedRelays.add(normalized)
            }
        }

        val rawUsers = allowedUsersInput.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
        val normalizedUsers = LinkedHashSet<String>()
        var usersError: String? = null
        if (rawUsers.isEmpty()) {
            usersError = "Add at least one authorized public key."
        } else {
            for (raw in rawUsers) {
                val normalized = normalizePublicKey(raw)
                if (normalized == null) {
                    usersError = "Use valid 64-character hex public keys or npubs."
                    break
                }
                normalizedUsers.add(normalized)
            }
        }

        val rawGroups = allowedGroupsInput.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
        val normalizedGroups = LinkedHashSet<String>()
        var groupsError: String? = null
        for (raw in rawGroups) {
            if (!isValidHex64(raw)) {
                groupsError = "Use 64-character hex group room IDs."
                break
            }
            normalizedGroups.add(raw.lowercase())
        }

        val modelError = if (modelPreset.isBlank() || modelId.isBlank()) {
            "Select a provider and model."
        } else {
            null
        }

        val apiKeyError = when {
            apiKey.isNotEmpty() -> validateApiKey(apiKey)
            requiresApiKey -> "An API key is required for the selected provider."
            else -> null
        }

        val errors = DraftErrors(
            name = nameError,
            relays = relayError,
            allowedUsers = usersError,
            allowedGroups = groupsError,
            model = modelError,
            apiKey = apiKeyError,
        )
        if (errors.hasErrors) return DraftResult(errors = errors, spec = null)
        return DraftResult(
            errors = errors,
            spec = HermesCreateSpec(
                name = cleanName,
                relays = normalizedRelays.toList(),
                allowedUsers = normalizedUsers.toList(),
                allowedGroups = normalizedGroups.toList(),
                requireMention = requireMention,
                modelPreset = modelPreset.trim(),
                modelId = modelId.trim(),
            ),
        )
    }
}
