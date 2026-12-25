package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put

/**
 * The confederation signing as itself, on the wire (docs/confederation.md, Phase 14), over upstream's
 * Option A signing.
 *
 * | kind  | from          | carries                                                              |
 * |-------|---------------|----------------------------------------------------------------------|
 * | 30390 | the proposer  | the unsigned event, authored by the confederation's room             |
 * | 30391 | each person   | per role, by group: whether that role will sign ("yes" or "no")      |
 * | 30392 | the proposer  | the selection it fixed from the yeses, and the D_sign it encodes      |
 * | 30393 | each selected | per role: its public nonce                                           |
 * | 30394 | each selected | per role: its confirmation of the transcript and the event           |
 * | 30395 | each selected | per role: its member partial                                         |
 * | 30396 | a role holder | retired: a group's voucher, now carried as itself in a 30398         |
 * | 30398 | anyone        | signed events, carried: the envelope every message above travels in  |
 * | 30399 | anyone        | failure, with a reason                                               |
 *
 * **Every message is a signed event, carried** (docs/confederation-room-removal.md, D3). A message
 * is signed by its author's own key, names its confederation and its attempt, and is never
 * published; it travels inside a 30398, whose content is a JSON array of such events. Whoever
 * carries an envelope -- its author, or an admin bridging it between rooms and inboxes -- cannot
 * change what is in it, and a receiver checks each event's signature before anything else. A
 * group's voucher (9438) is already a signed event, and goes in an envelope as itself.
 *
 * Only the selection needs a coordinator: approvals arrive in a different order on every device,
 * and somebody has to say which of them sign. Everything after it -- the nonce transcript, the
 * confirmation certificate, each group's partial and the signature -- takes no secret, so every
 * device computes it from the public messages it holds, and nobody can be handed a wrong one.
 * Group coordinators, which the protocol leaves to the application, are therefore every device.
 */
object ConfederationSigningEvents {
    const val PROPOSAL: Kind = 30390
    const val AVAILABILITY: Kind = 30391
    const val SESSION: Kind = 30392
    const val NONCES: Kind = 30393
    const val CONFIRMATIONS: Kind = 30394
    const val PARTIALS: Kind = 30395
    const val FAILURE: Kind = 30399

    /**
     * Retired: a group's voucher for a kind:0, wrapped by a role holder (docs/confederation-profile.md,
     * D5). A voucher is a signed event, so it now travels in a [CARRIED] envelope as itself
     * (docs/confederation-room-removal.md, D7); one that arrives in this wrapper, from an older build,
     * is ignored. The number stays reserved.
     */
    const val VOUCHER: Kind = 30396

    /**
     * Signed events, carried (docs/confederation-room-removal.md, D3): the one kind that travels.
     * Tagged with the confederation it is about; its content is a JSON array of signed events.
     */
    const val CARRIED: Kind = 30398

    /** On a carried envelope and on every signed message in it: the confederation it is about. */
    const val CONFEDERATION_TAG = "confederation"

    /** The most events one envelope may carry: a nonce round of twelve groups of ten, with room to spare. */
    const val MAX_CARRIED = 256

    fun confederationTag(confederationId: String): Array<String> = arrayOf(CONFEDERATION_TAG, confederationId)

    /** On an envelope written into a room: which one. Nothing reads it; it keeps one room's envelope from being another's. */
    const val ROOM_TAG = "room"

    fun parseConfederation(tags: Array<Array<String>>): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == CONFEDERATION_TAG }?.get(1)?.takeIf(ConfederationKinds::isHex32)

    /** [events] as an envelope's content. */
    fun encodeCarried(events: List<com.vitorpamplona.quartz.nip01Core.core.Event>): String =
        JsonArray(events.map { json.parseToJsonElement(it.toJson()) }).toString()

    /** The events an envelope carries, unverified; null when it is not an array of events or carries too many. */
    internal fun decodeCarried(
        content: String,
        maxBytes: Int = ConfederationKinds.MAX_CARRIED_BYTES,
        maxEvents: Int = MAX_CARRIED,
    ): List<com.vitorpamplona.quartz.nip01Core.core.Event>? = runCatching {
        if (content.encodeToByteArray().size > maxBytes) return null
        val array = json.parseToJsonElement(content) as JsonArray
        if (array.size > maxEvents) return null
        array.map { com.vitorpamplona.quartz.nip01Core.core.Event.fromJson(it.toString()) }
    }.getOrNull()

    /** The kinds a person signs and sends: everything but the envelope and the retired voucher wrapper. */
    val SIGNED: Set<Kind> = setOf(PROPOSAL, AVAILABILITY, SESSION, NONCES, CONFIRMATIONS, PARTIALS, FAILURE)

    /** On a 30390: one signed 9438 per group that vouched for it. */
    const val VOUCHER_TAG = "voucher"

    /** On a 30390: the exact 9435 change id being signed, binding vouchers and lifecycle checks. */
    const val CHANGE_TAG = "change"

    val ALL: Set<Kind> = setOf(PROPOSAL, AVAILABILITY, SESSION, NONCES, CONFIRMATIONS, PARTIALS, VOUCHER, CARRIED, FAILURE)

    fun changeTag(changeId: String): Array<String> = arrayOf(CHANGE_TAG, changeId)

    fun parseChangeId(tags: Array<Array<String>>): String? =
        tags.filter { it.size >= 2 && it[0] == CHANGE_TAG }
            .map { it[1] }
            .singleOrNull()
            ?.takeIf(ConfederationKinds::isHex32)

    /** The vouchers a 30390 carries, as the events they are. */
    fun parseVouchers(tags: Array<Array<String>>): List<com.vitorpamplona.quartz.nip01Core.core.Event> =
        tags.filter { it.size >= 2 && it[0] == VOUCHER_TAG }.mapNotNull { com.vitorpamplona.quartz.nip01Core.core.Event.fromJsonOrNull(it[1]) }

    /** Sent once per person, a value per role. */
    val PER_PERSON: Set<Kind> = setOf(AVAILABILITY, NONCES, CONFIRMATIONS, PARTIALS)

    fun isSigningKind(kind: Kind): Boolean = kind in ALL

    const val SESSION_TAG = "confederation_signing"
    const val YES = "yes"
    const val NO = "no"

    fun sessionTag(sessionId: String): Array<String> = arrayOf(SESSION_TAG, sessionId)

    fun parseSessionId(tags: Array<Array<String>>): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == SESSION_TAG }?.get(1)?.takeIf(ConfederationKinds::isHex32)

    private val json = Json { ignoreUnknownKeys = false }

    /** The proposer's selection, by group id, and the D_sign it encodes. */
    data class Session(val selection: Map<UInt, Set<UInt>>, val dSign: String) {
        fun encode(): String = buildJsonObject {
            put("selection", JsonObject(selection.entries.sortedBy { it.key }.associate { (g, admins) ->
                g.toString() to JsonArray(admins.sorted().map { JsonPrimitive(it.toInt()) })
            }))
            put("dSign", dSign)
        }.toString()

        companion object {
            fun decode(content: String): Session? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                Session(
                    selection = (obj["selection"] as JsonObject).entries.associate { (g, admins) ->
                        g.toUInt() to (admins as JsonArray).map { (it as JsonPrimitive).int.toUInt() }.toSet()
                    },
                    dSign = (obj["dSign"] as JsonPrimitive).content,
                )
            }.getOrNull()
        }
    }
}
