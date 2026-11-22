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
 * The confederation signing as itself, on the wire (docs/confederation.md, Phase 14): rumors in the
 * confederation's own Marmot room, over upstream's Option A signing.
 *
 * | kind  | from          | carries                                                              |
 * |-------|---------------|----------------------------------------------------------------------|
 * | 30390 | the proposer  | the unsigned event, authored by the confederation's room             |
 * | 30391 | each person   | per role, by group: whether that role will sign ("yes" or "no")      |
 * | 30392 | the proposer  | the selection it fixed from the yeses, and the D_sign it encodes      |
 * | 30393 | each selected | per role: its public nonce                                           |
 * | 30394 | each selected | per role: its confirmation of the transcript and the event           |
 * | 30395 | each selected | per role: its member partial                                         |
 * | 30396 | a role holder | a group's signed voucher for a kind:0 (docs/confederation-profile.md) |
 * | 30399 | anyone        | failure, with a reason                                               |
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
     * A group's voucher for a kind:0 its confederation is to sign, carried into the confederation's
     * room by the group's role holders once the group has signed it (docs/confederation-profile.md,
     * D5). No attempt yet, so no session tag: it is what an attempt is started from.
     */
    const val VOUCHER: Kind = 30396

    /** On a 30390 over a kind:0: one signed 9438 per group that vouched for it. */
    const val VOUCHER_TAG = "voucher"

    val ALL: Set<Kind> = setOf(PROPOSAL, AVAILABILITY, SESSION, NONCES, CONFIRMATIONS, PARTIALS, VOUCHER, FAILURE)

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
            put("selection", JsonObject(selection.toSortedMap().entries.associate { (g, admins) ->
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
