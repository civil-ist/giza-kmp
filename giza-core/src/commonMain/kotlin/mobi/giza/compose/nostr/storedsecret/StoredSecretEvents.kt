package mobi.giza.compose.nostr.storedsecret

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import fr.acinq.bitcoin.Crypto
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.extensions.toHex

/**
 * The kinds and tags of a secret stored with the group (docs/group-stored-secrets.md, D12).
 *
 * The messages travel as inner events of the room whose key decides, as a share refresh's do.
 * The two statements are never sent on their own: they are the unsigned events of signing
 * proposals, signed by the room's key, and every holder's device reads them out of the
 * session that signed them.
 */
object StoredSecretEvents {
    /** The dealer: the sealed deal, and one share per holder sealed to that holder's host key. */
    val DEAL: Kind = 30420

    /** A holder: the share checked out, with a Schnorr signature by it over the secret's id. */
    val ACK: Kind = 30421

    /** A holder: the deal does not check out, and why. Fails the deal for everyone. */
    val DECLINE: Kind = 30422

    /** The room's key: the group holds this secret. Signed through a FROST session. */
    val RECORD: Kind = 30423

    // 30424 was the stored nsec's own key state, for a refresh after the deal. The deal is
    // randomized by the dealer instead (D4, as built), so nothing signs it; kept free.

    /** A holder: please open this secret for me. */
    val RECOVERY_REQUEST: Kind = 30425

    /** A holder: my partial for a request, sealed to the requester's host key. */
    val RECOVERY_PARTIAL: Kind = 30426

    /** A holder: no. */
    val RECOVERY_DECLINE: Kind = 30427

    /** The room's key: the group no longer holds this secret. Signed through a FROST session. */
    val RETIRE: Kind = 30428

    /** What travels between devices as inner events. */
    val MESSAGES: Set<Kind> = setOf(DEAL, ACK, DECLINE, RECOVERY_REQUEST, RECOVERY_PARTIAL, RECOVERY_DECLINE)

    /** What the room's key signs. */
    val STATEMENTS: Set<Kind> = setOf(RECORD, RETIRE)

    val ALL: Set<Kind> = MESSAGES + STATEMENTS

    fun isMessageKind(kind: Kind): Boolean = kind in MESSAGES

    const val SECRET_TAG = "stored_secret"
    const val REQUEST_TAG = "secret_request"
    const val SHARE_TAG = "secret_share"
    const val PROOF_TAG = "secret_proof"
    const val HOST_KEY_TAG = "secret_host_key"
    const val TO_TAG = "secret_to"

    /** Hash inputs, so protocol: `mantra/` like every tag (docs/giza-rebrand.md). */
    private const val ID_TAG = "mantra/stored-secret/id/v1"

    /** The id of a stored secret: of the room, the key dealt and the dealer's nonce. */
    fun secretId(chatRoomId: HexKey, thresholdPublicKey: HexKey, nonce: ByteArray): HexKey =
        Crypto.taggedHash(chatRoomId.encodeToByteArray() + thresholdPublicKey.encodeToByteArray() + nonce, ID_TAG).toHex()

    fun value(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    fun parseSecretId(tags: Array<Array<String>>): HexKey? = value(tags, SECRET_TAG)?.takeIf { it.isHex64() }

    fun parseRequestId(tags: Array<Array<String>>): HexKey? = value(tags, REQUEST_TAG)?.takeIf { it.isHex64() }

    /** `["secret_share", <host key>, <sealed share>]`, sorted by host key. */
    fun shareTags(shares: Map<HexKey, String>): List<Array<String>> =
        shares.entries.sortedBy { it.key }.map { (host, sealed) -> arrayOf(SHARE_TAG, host, sealed) }

    fun parseShares(tags: Array<Array<String>>): Map<HexKey, String> =
        tags.filter { it.size >= 3 && it[0] == SHARE_TAG && it[1].length == 66 }.associate { it[1].lowercase() to it[2] }

    private fun String.isHex64(): Boolean = length == 64 && all { it in "0123456789abcdef" }
}

/** What a stored secret is, fixed at the deal (D2). */
enum class StoredSecretType(val wire: String) {
    /** A nostr key the group signs with. */
    NSEC("nsec"),

    /** Anything else, sealed under a dealt key the group can only open together. */
    OPAQUE("opaque");

    companion object {
        fun fromWire(value: String): StoredSecretType? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * The sealed body of a deal: what every holder reads before checking their share (D5, D6).
 *
 * Encoded once by the dealer, and the string itself is what the record's hash covers, so two
 * devices never have to agree on a re-encoding: each hashes the plaintext it opened.
 */
@Serializable
data class StoredSecretDeal(
    @SerialName("v") val version: Int = VERSION,
    val secret: HexKey,
    val type: String,
    val label: String,
    /** The dealt key's point, 33-byte compressed hex: the nsec's own, or `K`. */
    @SerialName("x") val thresholdPublicKey: HexKey,
    /** Every holder's public share, in participant order. */
    @SerialName("shares") val publicShares: List<HexKey>,
    @SerialName("t") val threshold: Int,
    /** The holders in participant order: the bytewise order of their host keys. */
    val holders: List<Holder>,
    @SerialName("dealer_host") val dealerHostKey: HexKey,
    /** `OPAQUE` only: the capsule's `R`, compressed hex. */
    @SerialName("r") val capsule: HexKey? = null,
    /** `OPAQUE` only: NIP-44 v2 of the plaintext under `x(r·K)`'s conversation key. */
    val ciphertext: String? = null,
) {
    @Serializable
    data class Holder(
        val member: HexKey,
        val host: HexKey,
    )

    fun secretType(): StoredSecretType? = StoredSecretType.fromWire(type)

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        const val VERSION = 1

        private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }

        fun decode(plaintext: String): StoredSecretDeal? = runCatching { json.decodeFromString(serializer(), plaintext) }
            .getOrNull()
            ?.takeIf { it.version == VERSION && it.secretType() != null }

        /** What the record carries for a deal: the hash of the exact plaintext the holder opened. */
        fun hashOf(plaintext: String): HexKey = Crypto.sha256(plaintext.encodeToByteArray()).toHex()
    }
}

/**
 * The content of the room-signed statements: `{"v":1,"secret":…,"deal":…}` for a record, and
 * without `deal` for a retirement. Hashes only, so a member who is not a holder, who sees the
 * signing proposal, learns that a secret exists and nothing about it (D5).
 */
@Serializable
data class StoredSecretStatement(
    @SerialName("v") val version: Int = 1,
    val secret: HexKey,
    val deal: HexKey? = null,
) {
    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { encodeDefaults = true; explicitNulls = false }

        fun decode(content: String): StoredSecretStatement? =
            runCatching { json.decodeFromString(serializer(), content) }.getOrNull()?.takeIf { it.version == 1 && it.secret.length == 64 }
    }
}
