package mobi.giza.compose.bunker

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import mobi.giza.compose.identity.remote.RemoteSignerConfig

/** One permission entry parsed from a `nostrconnect://` URI `perms` query parameter. */
data class RequestedBunkerPermission(
    val method: String,
    val kind: Int?,
    val supportedByGroupBunker: Boolean,
)

/**
 * Validated, sanitized representation of a client-initiated `nostrconnect://` URI
 * (NIP-46 client -> group bunker signer).
 *
 * Security controls:
 * - Caps total URI length and secret length to prevent oversized inputs.
 * - Requires [clientPubKey] to be a valid 64-hex x-only secp256k1 public key.
 * - Validates every relay with [GroupBunkerManager.validateBunkerRelays].
 * - Sanitizes [name] and [url] with [BunkerSanitizer] and intentionally discards `image`
 *   so scanning a QR code can never trigger automatic remote media fetches.
 * - Supports Amber's fallback when `secret` is omitted or blank (`""` -> echoes `"ack"`).
 */
data class GroupBunkerNostrConnectUri(
    val clientPubKey: HexKey,
    val relays: List<NormalizedRelayUrl>,
    val secret: String,
    val name: String? = null,
    val url: String? = null,
    val requestedPermissions: List<RequestedBunkerPermission> = emptyList(),
) {
    /** Redacts [secret] so accidental logging never leaks the pairing secret. */
    override fun toString(): String =
        "GroupBunkerNostrConnectUri(clientPubKey=${clientPubKey.take(12)}…, " +
            "relays=${relays.map { it.url }}, secret=<redacted>, name=$name, url=$url, " +
            "requestedPermissions=${requestedPermissions.size})"

    companion object {
        const val SCHEME = "nostrconnect://"
        const val MAX_URI_LENGTH = 4096
        const val MAX_SECRET_LENGTH = 128
        private const val MAX_NAME_LENGTH = 64
        private const val MAX_URL_LENGTH = 256

        private val SIGNING_METHODS = setOf(
            "connect",
            "ping",
            "get_public_key",
            "get_relays",
            "switch_relays",
            "logout",
        )

        fun parse(
            rawUri: String,
            allowInsecureRelaysForTest: Boolean = false,
        ): Result<GroupBunkerNostrConnectUri> {
            val trimmed = rawUri.trim()
            if (trimmed.length > MAX_URI_LENGTH) {
                return Result.failure(IllegalArgumentException("Nostr Connect URI is too long"))
            }
            if (!trimmed.startsWith(SCHEME, ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("URI must start with nostrconnect://"))
            }

            val body = trimmed.substring(SCHEME.length)
            val rawPubKey = body.substringBefore('?').substringBefore('/').trim().lowercase()
            if (!RemoteSignerConfig.isValidPublicKey(rawPubKey)) {
                return Result.failure(IllegalArgumentException("Invalid client public key in Nostr Connect URI"))
            }

            val rawQuery = body.substringAfter('?', missingDelimiterValue = "")
            val rawRelays = mutableListOf<String>()
            val fields = mutableMapOf<String, String>()
            val permissionStrings = mutableListOf<String>()
            var metadataJson: String? = null

            if (rawQuery.isNotEmpty()) {
                for (pair in rawQuery.split('&')) {
                    if (pair.isEmpty()) continue
                    val eqIndex = pair.indexOf('=')
                    val key = (if (eqIndex >= 0) pair.substring(0, eqIndex) else pair).trim().lowercase()
                    val rawValue = if (eqIndex >= 0) pair.substring(eqIndex + 1) else ""
                    val value = percentDecode(rawValue)
                        ?: return Result.failure(IllegalArgumentException("Malformed percent-encoding in Nostr Connect URI"))
                    when (key) {
                        "relay" -> if (value.isNotBlank()) rawRelays += value
                        "secret", "name", "url" -> fields[key] = value
                        "perms" -> if (value.isNotBlank()) permissionStrings += value
                        "metadata" -> metadataJson = value
                    }
                }
            }

            // Legacy metadata JSON param overrides top-level display fields / perms when well-formed.
            metadataJson?.let { rawMeta ->
                parseMetadataObject(rawMeta)?.let { obj ->
                    obj.stringField("name")?.let { fields["name"] = it }
                    obj.stringField("url")?.let { fields["url"] = it }
                    obj.stringField("perms")?.let { if (it.isNotBlank()) permissionStrings += it }
                }
            }

            val validatedRelays = GroupBunkerManager.validateBunkerRelays(
                relayUrls = rawRelays,
                allowInsecureForTest = allowInsecureRelaysForTest,
            ).getOrElse { return Result.failure(it) }

            val rawSecret = fields["secret"].orEmpty()
            val secret = if (rawSecret.isBlank()) {
                ""
            } else {
                if (rawSecret.length > MAX_SECRET_LENGTH) {
                    return Result.failure(IllegalArgumentException("Nostr Connect pairing secret exceeds $MAX_SECRET_LENGTH characters"))
                }
                if (rawSecret.any { it.code < 0x20 || it.code == 0x7f || BunkerSanitizer.clean(it.toString()) != it.toString() }) {
                    return Result.failure(IllegalArgumentException("Nostr Connect pairing secret contains invalid characters"))
                }
                rawSecret
            }

            val name = BunkerSanitizer.cleanOpt(fields["name"], MAX_NAME_LENGTH)
            val url = sanitizeDisplayUrl(fields["url"])
            val requestedPermissions = parsePermissions(permissionStrings)

            return Result.success(
                GroupBunkerNostrConnectUri(
                    clientPubKey = rawPubKey,
                    relays = validatedRelays.toList(),
                    secret = secret,
                    name = name,
                    url = url,
                    requestedPermissions = requestedPermissions,
                )
            )
        }

        private fun sanitizeDisplayUrl(raw: String?): String? {
            val cleaned = BunkerSanitizer.cleanOpt(raw, MAX_URL_LENGTH) ?: return null
            return cleaned.takeIf {
                it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
            }
        }

        private fun parsePermissions(entries: List<String>): List<RequestedBunkerPermission> {
            val result = mutableListOf<RequestedBunkerPermission>()
            for (rawList in entries) {
                for (item in rawList.split(',')) {
                    val trimmed = item.trim()
                    if (trimmed.isEmpty()) continue
                    val rawMethod = trimmed.substringBefore(':').trim().lowercase()
                    val method = BunkerSanitizer.cleanOpt(rawMethod, 32) ?: continue
                    val kindText = trimmed.substringAfter(':', missingDelimiterValue = "").trim()
                    val kind = if (kindText.isNotEmpty()) kindText.toIntOrNull() ?: continue else null
                    val supported = when (method) {
                        in SIGNING_METHODS -> true
                        "sign_event" -> kind == null || !GroupBunkerPolicy.isBlockedKind(kind)
                        else -> false
                    }
                    result += RequestedBunkerPermission(
                        method = method,
                        kind = kind,
                        supportedByGroupBunker = supported,
                    )
                }
            }
            return result.distinct()
        }

        private fun parseMetadataObject(raw: String): JsonObject? =
            runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()

        private fun JsonObject.stringField(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        /**
         * Percent-decodes UTF-8 RFC 3986 URI query values (`%XX`), preserving literal `+`
         * (matching Quartz's `NostrConnectURI.decode`). Returns null on truncated or invalid
         * `%XX` hex escapes.
         */
        private fun percentDecode(input: String): String? {
            if ('%' !in input) return input
            val bytes = ArrayList<Byte>(input.length)
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                if (ch == '%') {
                    if (i + 2 >= input.length) return null
                    val hi = hexDigit(input[i + 1])
                    val lo = hexDigit(input[i + 2])
                    if (hi < 0 || lo < 0) return null
                    bytes += ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    val utf8 = ch.toString().encodeToByteArray()
                    for (b in utf8) bytes += b
                    i++
                }
            }
            return ByteArray(bytes.size) { bytes[it] }.decodeToString()
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch.code - '0'.code
            in 'a'..'f' -> ch.code - 'a'.code + 10
            in 'A'..'F' -> ch.code - 'A'.code + 10
            else -> -1
        }
    }
}
