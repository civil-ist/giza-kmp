package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int

/**
 * What a group discloses when it accepts a proposal: its admins, and how many of them it will
 * sign with inside the confederation.
 *
 * The bytes matter as much as the values. Every member who signs off on an acceptance rebuilds
 * this from their own view of the group and compares, so there is exactly one encoding:
 *
 * ```
 * {"v":1,"proposal":"<id>","group":"<npub hex>","threshold":<t>,"admins":["<hex>",...]}
 * {"v":2,"proposal":"<id>","group":"<npub hex>","threshold":<t>,"admins":["<hex>",...]}   an acceptance
 * {"v":2,"group":"<npub hex>","threshold":<t>,"admins":["<hex>",...]}                   a proposer's own
 * ```
 *
 * Version 1 was sealed to a coordinator (docs/confederation.md, D5). Version 2 travels in the
 * clear inside the groups' NIP-17 conversation (docs/confederation-without-coordinator.md, D4),
 * and a proposal carries its proposer's own list with no `proposal` in it, since a rumor's content
 * cannot hold the rumor's own id: [boundTo] binds it once the id is known.
 *
 * no whitespace, keys in that order, admins lowercase, sorted and distinct. [of] and [ofV2] are
 * the only ways to make one, and [decode] accepts only text that [encode] would have written: it
 * decodes and then re-encodes, and refuses anything that does not come back byte for byte.
 */
class ConfederationAdminList private constructor(
    /** The proposal this list answers; null only in a version 2 proposal's own list, before [boundTo]. */
    private val boundProposalId: HexKey?,
    val group: HexKey,
    val threshold: Int,
    val admins: List<HexKey>,
    val version: Int = VERSION,
    /** Whether [encode] writes the proposal: false for a proposal's own list, even once bound. */
    private val writesProposal: Boolean = true,
) {
    /** The proposal this list answers. A version 2 proposal's own list has one only once [boundTo] has run. */
    val proposalId: HexKey get() = boundProposalId ?: ""

    /** This list, knowing the proposal it is part of: what a proposal's own list is once its rumor id is known. */
    fun boundTo(proposalId: HexKey): ConfederationAdminList =
        ConfederationAdminList(proposalId.lowercase(), group, threshold, admins, version, writesProposal)

    fun encode(): String = buildString {
        append("{\"v\":").append(version)
        if (writesProposal) append(",\"proposal\":\"").append(proposalId).append('"')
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
        const val VERSION_2 = 2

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

        /**
         * A version 2 list: an acceptance's, answering [proposalId], or with [proposalId] null a
         * proposal's own. The same rules as [of].
         */
        fun ofV2(proposalId: HexKey?, group: HexKey, threshold: Int, admins: Collection<HexKey>): ConfederationAdminList? {
            val checked = of(proposalId ?: "0".repeat(64), group, threshold, admins) ?: return null
            return ConfederationAdminList(proposalId?.lowercase(), checked.group, checked.threshold, checked.admins, VERSION_2, writesProposal = proposalId != null)
        }

        fun decode(text: String): ConfederationAdminList? = runCatching {
            val json = Json.parseToJsonElement(text) as? JsonObject ?: return null
            val version = (json["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.int
            if (version != VERSION && version != VERSION_2) return null
            val proposal = (json["proposal"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (proposal == null && version == VERSION) return null
            val group = (json["group"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val threshold = (json["threshold"] as? JsonPrimitive)?.takeIf { !it.isString }?.int ?: return null
            val admins = (json["admins"] as? JsonArray)?.map {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null
            } ?: return null
            val list = if (version == VERSION) of(proposal!!, group, threshold, admins) else ofV2(proposal, group, threshold, admins)
            list?.takeIf { it.encode() == text }
        }.getOrNull()
    }
}
