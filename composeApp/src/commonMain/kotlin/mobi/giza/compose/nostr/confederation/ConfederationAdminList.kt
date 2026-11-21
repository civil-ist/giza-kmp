package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int

/**
 * What a group discloses to the coordinator when it accepts a proposal: its admins, and how many
 * of them it will sign with inside the confederation (docs/confederation.md, D5).
 *
 * The bytes matter as much as the values. Every member who signs off on an acceptance rebuilds
 * this from their own view of the group and reseals it, and the seal has to come out identical,
 * so there is exactly one encoding:
 *
 * ```
 * {"v":1,"proposal":"<id>","group":"<npub hex>","threshold":<t>,"admins":["<hex>",...]}
 * ```
 *
 * no whitespace, keys in that order, admins lowercase, sorted and distinct. [of] is the only way
 * to make one, and [decode] accepts only text that [encode] would have written: it decodes and
 * then re-encodes, and refuses anything that does not come back byte for byte.
 */
class ConfederationAdminList private constructor(
    val proposalId: HexKey,
    val group: HexKey,
    val threshold: Int,
    val admins: List<HexKey>,
) {
    fun encode(): String = buildString {
        append("{\"v\":").append(VERSION)
        append(",\"proposal\":\"").append(proposalId).append('"')
        append(",\"group\":\"").append(group).append('"')
        append(",\"threshold\":").append(threshold)
        append(",\"admins\":[")
        admins.forEachIndexed { i, admin ->
            if (i > 0) append(',')
            append('"').append(admin).append('"')
        }
        append("]}")
    }

    override fun equals(other: Any?): Boolean = other is ConfederationAdminList && other.encode() == encode()

    override fun hashCode(): Int = encode().hashCode()

    override fun toString(): String = encode()

    companion object {
        const val VERSION = 1

        /**
         * The list for [group]'s answer to [proposalId], or null if it could not be a roster
         * upstream accepts: fewer admins than [threshold], a [threshold] under
         * [ConfederationKinds.MIN_INNER_THRESHOLD], or a key that is not one.
         */
        fun of(proposalId: HexKey, group: HexKey, threshold: Int, admins: Collection<HexKey>): ConfederationAdminList? {
            val sorted = admins.map { it.lowercase() }.distinct().sorted()
            if (!ConfederationKinds.isHex32(proposalId.lowercase())) return null
            if (!ConfederationKinds.isPublicKey(group.lowercase())) return null
            if (sorted.any { !ConfederationKinds.isPublicKey(it) }) return null
            if (threshold < ConfederationKinds.MIN_INNER_THRESHOLD || threshold > sorted.size) return null
            return ConfederationAdminList(proposalId.lowercase(), group.lowercase(), threshold, sorted)
        }

        fun decode(text: String): ConfederationAdminList? = runCatching {
            val json = Json.parseToJsonElement(text) as? JsonObject ?: return null
            if ((json["v"] as? JsonPrimitive)?.int != VERSION) return null
            val proposal = (json["proposal"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val group = (json["group"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val threshold = (json["threshold"] as? JsonPrimitive)?.takeIf { !it.isString }?.int ?: return null
            val admins = (json["admins"] as? JsonArray)?.map {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null
            } ?: return null
            of(proposal, group, threshold, admins)?.takeIf { it.encode() == text }
        }.getOrNull()
    }
}
