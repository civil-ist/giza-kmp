package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The confederation's key ceremony on the wire (docs/confederation.md, Phase 11): rumors in the
 * NIP-17 room the coordinator opens over every admin of every group, gift-wrapped per member
 * like the group's own ChillDKG ceremony (docs/shared-key-ceremony.md).
 *
 * A person who is an admin of two groups holds two roles and sends one message per step,
 * carrying a value for each of their roles keyed by group. Every receiver checks the sender is
 * that group's admin in the roster before it reads a value.
 *
 * | kind  | from        | carries                                                              |
 * |-------|-------------|----------------------------------------------------------------------|
 * | 30380 | coordinator | the opening: the 9430, every 9431, D7's conversation keys, the seed  |
 * | 30381 | each person | a host public key per role                                           |
 * | 30382 | each person | a dealer record and ciphertext vector per role                       |
 * | 30383 | coordinator | the roster as the coordinator built it, and the broadcast            |
 * | 30384 | each person | an authorization of the genesis per role                             |
 * | 30385 | each person | an acknowledgment per role: its share can be recovered from storage  |
 * | 30387 | anyone      | failure or abandonment, with a reason                                |
 *
 * There is no certificate message. Every device assembles the certified genesis itself from
 * the authorizations and acknowledgments it already holds: it needs no secret to do it, and a
 * device that builds its own cannot be handed someone else's. 30386 is left unused for that
 * reason, and 30388 for the investigation a decryption fault would start, which is not built.
 */
object ConfederationRitualEvents {
    const val OPENING: Kind = 30380
    const val HOST_KEYS: Kind = 30381
    const val DEALINGS: Kind = 30382
    const val BROADCAST: Kind = 30383
    const val AUTHORIZATIONS: Kind = 30384
    const val ACKNOWLEDGMENTS: Kind = 30385
    const val FAILURE: Kind = 30387

    val ALL: Set<Kind> = setOf(OPENING, HOST_KEYS, DEALINGS, BROADCAST, AUTHORIZATIONS, ACKNOWLEDGMENTS, FAILURE)

    /** The messages each person sends once, one value per role. */
    val PER_PERSON: Set<Kind> = setOf(HOST_KEYS, DEALINGS, AUTHORIZATIONS, ACKNOWLEDGMENTS)

    fun isRitualKind(kind: Kind): Boolean = kind in ALL

    const val SESSION_TAG = "confederation_ceremony"
    const val PROPOSAL_TAG = "confederation_proposal_id"

    fun sessionTag(sessionId: String): Array<String> = arrayOf(SESSION_TAG, sessionId)

    fun parseSessionId(tags: Array<Array<String>>): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == SESSION_TAG }?.get(1)?.takeIf(ConfederationKinds::isHex32)

    private val json = Json { ignoreUnknownKeys = false }

    /**
     * What the coordinator opens the ceremony with: the signed proposal and acceptances, a key that
     * opens each acceptance (D7), and the session seed every role's steps take.
     */
    data class Opening(
        val proposalJson: String,
        val acceptanceJsons: List<String>,
        /** By acceptance event id: the NIP-44 conversation key that opens it, and nothing else. */
        val conversationKeys: Map<HexKey, HexKey>,
        val sessionSeed: HexKey,
    ) {
        fun encode(): String = buildJsonObject {
            put("v", 1)
            put("proposal", proposalJson)
            put("acceptances", JsonArray(acceptanceJsons.map(::JsonPrimitive)))
            put("keys", JsonObject(conversationKeys.toSortedMap().mapValues { JsonPrimitive(it.value) }))
            put("seed", sessionSeed)
        }.toString()

        companion object {
            fun decode(content: String): Opening? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                require((obj["v"] as JsonPrimitive).content == "1")
                Opening(
                    proposalJson = (obj["proposal"] as JsonPrimitive).content,
                    acceptanceJsons = (obj["acceptances"] as JsonArray).map { (it as JsonPrimitive).content },
                    conversationKeys = (obj["keys"] as JsonObject).mapValues { (it.value as JsonPrimitive).content },
                    sessionSeed = (obj["seed"] as JsonPrimitive).content.also { require(ConfederationKinds.isHex32(it)) },
                )
            }.getOrNull()
        }
    }

    /** One value per role, keyed by the role's group: a host key, an authorization, an acknowledgment. */
    fun encodeByGroup(values: Map<HexKey, String>): String =
        JsonObject(values.toSortedMap().mapValues { JsonPrimitive(it.value) }).toString()

    fun decodeByGroup(content: String): Map<HexKey, String>? = runCatching {
        (json.parseToJsonElement(content) as JsonObject).mapValues { (it.value as JsonPrimitive).content }
    }.getOrNull()

    /** A dealing per role, keyed by the role's group. */
    data class Dealing(val record: String, val ciphertexts: String)

    fun encodeDealings(values: Map<HexKey, Dealing>): String = JsonObject(
        values.toSortedMap().mapValues { (_, d) ->
            buildJsonObject {
                put("record", d.record)
                put("ciphertexts", d.ciphertexts)
            }
        }
    ).toString()

    fun decodeDealings(content: String): Map<HexKey, Dealing>? = runCatching {
        (json.parseToJsonElement(content) as JsonObject).mapValues { (_, value) ->
            val obj = value as JsonObject
            Dealing((obj["record"] as JsonPrimitive).content, (obj["ciphertexts"] as JsonPrimitive).content)
        }
    }.getOrNull()

    /** The coordinator's broadcast, with the roster it was made over so every device can compare its own. */
    data class Broadcast(val roster: String, val broadcast: String) {
        fun encode(): String = buildJsonObject {
            put("roster", roster)
            put("broadcast", broadcast)
        }.toString()

        companion object {
            fun decode(content: String): Broadcast? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                Broadcast((obj["roster"] as JsonPrimitive).content, (obj["broadcast"] as JsonPrimitive).content)
            }.getOrNull()
        }
    }
}
