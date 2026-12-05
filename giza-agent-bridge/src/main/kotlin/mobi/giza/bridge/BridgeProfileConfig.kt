package mobi.giza.bridge

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ProfileJsonMetadata(
    val name: String,
    val pubkey: String,
    val npub: String? = null,
    val platform: String = "buzz",
    @SerialName("relay_url") val relayUrl: String = "",
    val relays: List<String> = emptyList(),
    @SerialName("allowed_users") val allowedUsers: List<String> = emptyList(),
    @SerialName("allowed_groups") val allowedGroups: List<String> = emptyList(),
    @SerialName("require_mention") val requireMention: Boolean = true,
    @SerialName("pr_review_allowed_repos") val prReviewAllowedRepos: List<String> = emptyList(),
)

/**
 * Runtime configuration for a single Giza Hermes agent profile loaded from
 * `<HERMES_HOME>/profiles/<name>/` (or built directly in tests).
 */
data class BridgeProfileConfig(
    val name: String,
    val privateKeyHex: String,
    val relays: List<String>,
    val allowedUsersHex: Set<String>,
    val allowedGroupsHex: Set<String>,
    val requireMention: Boolean = true,
    val stateDir: Path,
    val prReviewAllowedRepos: Set<String> = emptySet(),
) {
    init {
        require(HEX_64.matches(privateKeyHex)) { "privateKeyHex must be 64 hex characters" }
        require(relays.isNotEmpty()) { "at least one relay URL is required" }
        require(relays.size <= BridgeRelayUrlPolicy.MAX_ROOM_RELAYS) {
            "at most ${BridgeRelayUrlPolicy.MAX_ROOM_RELAYS} relay URLs are permitted"
        }
        require(relays.all { BridgeRelayUrlPolicy.normalizeAllowedRelayUrlOrNull(it) != null }) {
            "all configured relay URLs must be valid wss:// URLs (or opted-in loopback ws://)"
        }
        require(allowedUsersHex.isNotEmpty()) { "at least one allowed user is required" }
        require(prReviewAllowedRepos.size <= MAX_PR_REVIEW_ALLOWED_REPOS) {
            "at most $MAX_PR_REVIEW_ALLOWED_REPOS pr_review_allowed_repos entries are permitted"
        }
        require(prReviewAllowedRepos.all { BridgePrReviewAttestation.validateRepoSlugOrNull(it) != null }) {
            "all pr_review_allowed_repos entries must be valid owner/repo slugs"
        }
    }

    override fun toString(): String =
        "BridgeProfileConfig(name=$name, privateKeyHex=<secret>, relays=${relays.size}, " +
            "allowedUsers=${allowedUsersHex.size}, allowedGroups=${allowedGroupsHex.size}, " +
            "requireMention=$requireMention, prReviewAllowedRepos=${prReviewAllowedRepos.size})"

    companion object {
        internal const val MAX_PR_REVIEW_ALLOWED_REPOS = 64
        private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
        private const val BECH32_CHARS = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
        private val BECH32_GENERATORS = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        private val json = Json { ignoreUnknownKeys = true }

        fun loadFromProfileDir(profileDir: Path): BridgeProfileConfig? {
            val profileJsonPath = profileDir.resolve("profile.json")
            val envPath = profileDir.resolve(".env")
            val markerPath = profileDir.resolve(".hermes-profiles-recreate.json")
            if (!Files.isRegularFile(profileJsonPath) || !Files.isRegularFile(envPath) || Files.exists(markerPath)) {
                return null
            }
            val meta = json.decodeFromString<ProfileJsonMetadata>(Files.readString(profileJsonPath))
            if (meta.platform != "giza") return null
            val privateKeyHex = parseDotenvKey(Files.readString(envPath), "GIZA_PRIVATE_KEY")
                ?: throw IllegalStateException("Missing GIZA_PRIVATE_KEY in ${profileDir.fileName}/.env")
            val rawRelays = meta.relays.ifEmpty { listOfNotNull(meta.relayUrl.takeIf { it.isNotBlank() }) }
            val relays = BridgeRelayUrlPolicy.sanitizeRelayUrls(
                rawRelays = rawRelays,
                maxCount = BridgeRelayUrlPolicy.MAX_ROOM_RELAYS,
            )
            val allowedUsers = meta.allowedUsers.mapTo(LinkedHashSet()) { normalizePubkeyToHex(it) }
            val allowedGroups = meta.allowedGroups.mapTo(LinkedHashSet()) {
                require(HEX_64.matches(it)) { "Invalid group id: $it" }
                it.lowercase()
            }
            val prReviewAllowedRepos = meta.prReviewAllowedRepos.mapTo(LinkedHashSet()) { raw ->
                BridgePrReviewAttestation.validateRepoSlugOrNull(raw)
                    ?: throw IllegalArgumentException("Invalid pr_review_allowed_repos entry: $raw")
            }
            return BridgeProfileConfig(
                name = meta.name,
                privateKeyHex = privateKeyHex.lowercase(),
                relays = relays,
                allowedUsersHex = allowedUsers,
                allowedGroupsHex = allowedGroups,
                requireMention = meta.requireMention,
                stateDir = profileDir.resolve("giza-bridge-state"),
                prReviewAllowedRepos = prReviewAllowedRepos,
            )
        }

        fun parseDotenvKey(dotenvText: String, key: String): String? {
            for (line in dotenvText.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                if (trimmed.substring(0, eq).trim() != key) continue
                val raw = trimmed.substring(eq + 1).trim()
                if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                    return raw.substring(1, raw.length - 1)
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                }
                if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
                    return raw.substring(1, raw.length - 1)
                }
                return raw.substringBefore(" #").trim()
            }
            return null
        }

        fun normalizePubkeyToHex(value: String): String {
            val trimmed = value.trim()
            if (HEX_64.matches(trimmed)) return trimmed.lowercase()
            val lowered = trimmed.lowercase()
            require(lowered.startsWith("npub1")) { "Invalid public key: $value" }
            val dataPart = lowered.substring(5)
            require(dataPart.length >= 7) { "Invalid npub length" }
            val data = IntArray(dataPart.length) { idx ->
                val v = BECH32_CHARS.indexOf(dataPart[idx])
                require(v != -1) { "Invalid npub character" }
                v
            }
            val hrp = "npub"
            val expanded = IntArray(hrp.length * 2 + 1 + data.size)
            for (i in hrp.indices) {
                expanded[i] = hrp[i].code shr 5
                expanded[hrp.length + 1 + i] = hrp[i].code and 31
            }
            expanded[hrp.length] = 0
            for (i in data.indices) expanded[hrp.length * 2 + 1 + i] = data[i]
            require(bech32Polymod(expanded) == 1) { "Invalid npub checksum" }

            var acc = 0
            var bits = 0
            val out = ArrayList<Byte>(32)
            for (i in 0 until data.size - 6) {
                acc = (acc shl 5) or data[i]
                bits += 5
                while (bits >= 8) {
                    bits -= 8
                    out.add(((acc ushr bits) and 0xff).toByte())
                }
            }
            require(bits < 5 && ((acc shl (8 - bits)) and 0xff) == 0 && out.size == 32) { "Invalid npub payload" }
            return out.joinToString("") { "%02x".format(it.toInt() and 0xff) }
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
    }
}
