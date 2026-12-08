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
 * The confederation's key ceremony on the wire (docs/confederation.md, Phase 11, as
 * docs/confederation-without-coordinator.md, D8, took its coordinator out): rumors in the NIP-17
 * room over every admin of every group, gift-wrapped per member like the group's own ChillDKG
 * ceremony (docs/shared-key-ceremony.md). Nobody opens it and nobody relays it: every device
 * builds the same room and the same roster from the statements it holds.
 *
 * A person who is an admin of two groups holds two roles and sends one message per step,
 * carrying a value for each of their roles keyed by group. Every receiver checks the sender is
 * that group's admin in the roster before it reads a value.
 *
 * | kind  | from        | carries                                                                          |
 * |-------|-------------|----------------------------------------------------------------------------------|
 * | 30381 | each person | a host public key per role, a seed contribution, and the attestation it built     |
 * | 30382 | each person | a dealer record and ciphertext vector per role                                   |
 * | 30384 | each person | an authorization of the genesis per role, and the hash of the broadcast it made  |
 * | 30385 | each person | an acknowledgment per role: its share can be recovered from storage              |
 * | 30387 | anyone      | failure or abandonment, with a reason                                            |
 *
 * 30380 (a coordinator's opening) and 30383 (a coordinator's broadcast) are not sent any more:
 * every device builds the opening from what its groups' inboxes hold, and computes the
 * broadcast from the dealings, which needs no secret. 30386 is unused, since every device
 * assembles the certified genesis itself, and 30388 for the investigation a decryption fault
 * would start, which is not built.
 *
 * Every message names the ceremony (its id, derived from the statements and the attempt), the
 * proposal and the attempt, so a device that does not hold every statement yet keeps it until it
 * does.
 *
 * **Every message is a signed event, carried** (docs/confederation-dkg-inboxes.md, Phase 3), as the
 * confederation's signing messages are: signed by its author's own nostr key, never published, and
 * sent inside a [CARRIED] envelope whose content is a JSON array of such events. Whoever carries an
 * envelope cannot change what is in it, and a receiver checks each event's signature before it
 * reads anything. The signature is what binds a person's host keys to them, where a NIP-17 seal
 * used to.
 */
object ConfederationRitualEvents {
    const val HOST_KEYS: Kind = 30381
    const val DEALINGS: Kind = 30382
    const val AUTHORIZATIONS: Kind = 30384
    const val ACKNOWLEDGMENTS: Kind = 30385
    const val FAILURE: Kind = 30387

    /**
     * Signed ceremony messages, carried (docs/confederation-dkg-inboxes.md): the one kind of the
     * ceremony that travels. The ceremony's sibling of `ConfederationSigningEvents.CARRIED` (30398),
     * a kind of its own because the two expire on different floors and `DisappearingMessages.classOf`
     * is a function of the kind: a ceremony waits for every admin, signing for a day.
     */
    const val CARRIED: Kind = 30379

    val ALL: Set<Kind> = setOf(HOST_KEYS, DEALINGS, AUTHORIZATIONS, ACKNOWLEDGMENTS, FAILURE, CARRIED)

    /** The messages each person sends once, one value per role. */
    val PER_PERSON: Set<Kind> = setOf(HOST_KEYS, DEALINGS, AUTHORIZATIONS, ACKNOWLEDGMENTS)

    /** What a [CARRIED] envelope may hold: every message a person signs. */
    val SIGNED: Set<Kind> = PER_PERSON + FAILURE

    /** [events] as an envelope's content: the same JSON array of signed events signing's envelopes carry. */
    fun encodeCarried(events: List<com.vitorpamplona.quartz.nip01Core.core.Event>): String = ConfederationSigningEvents.encodeCarried(events)

    /** The events an envelope carries, unverified; null when it is not an array of events or carries too many. */
    fun decodeCarried(content: String): List<com.vitorpamplona.quartz.nip01Core.core.Event>? = ConfederationSigningEvents.decodeCarried(content)

    fun isRitualKind(kind: Kind): Boolean = kind in ALL

    const val SESSION_TAG = "confederation_ceremony"
    const val PROPOSAL_TAG = "confederation_proposal_id"
    const val ATTEMPT_TAG = "confederation_attempt"

    fun sessionTag(sessionId: String): Array<String> = arrayOf(SESSION_TAG, sessionId)

    fun parseSessionId(tags: Array<Array<String>>): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == SESSION_TAG }?.get(1)?.takeIf(ConfederationKinds::isHex32)

    fun parseProposalId(tags: Array<Array<String>>): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == PROPOSAL_TAG }?.get(1)?.takeIf(ConfederationKinds::isHex32)

    fun parseAttempt(tags: Array<Array<String>>): Int? =
        tags.firstOrNull { it.size >= 2 && it[0] == ATTEMPT_TAG }?.get(1)?.toIntOrNull()?.takeIf { it >= 1 }

    private val json = Json { ignoreUnknownKeys = false }

    /**
     * What a ceremony is built from, on one device: the proposal and every other group's acceptance,
     * as the statements this device's inboxes opened (D8). Kept on the ceremony, since every step
     * rebuilds the roster's plan from it.
     */
    data class Basis(val proposalJson: String, val acceptanceJsons: List<String>) {
        fun encode(): String = buildJsonObject {
            put("v", 2)
            put("proposal", proposalJson)
            put("acceptances", JsonArray(acceptanceJsons.map(::JsonPrimitive)))
        }.toString()

        companion object {
            fun decode(content: String): Basis? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                require((obj["v"] as JsonPrimitive).content == "2")
                Basis(
                    proposalJson = (obj["proposal"] as JsonPrimitive).content,
                    acceptanceJsons = (obj["acceptances"] as JsonArray).map { (it as JsonPrimitive).content },
                )
            }.getOrNull()
        }
    }

    /**
     * One person's 30381: a host key per role, keyed by group; their contribution to the session
     * seed (D9); and the attestation they built, with the statement each group's admins came from,
     * so a device that built another names the group whose statement differs (D3).
     */
    data class HostKeys(
        val keys: Map<HexKey, HexKey>,
        val seed: HexKey,
        val attestation: HexKey,
        val statements: Map<HexKey, HexKey>,
    ) {
        fun encode(): String = buildJsonObject {
            put("keys", JsonObject(keys.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) }))
            put("seed", seed)
            put("attestation", attestation)
            put("statements", JsonObject(statements.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) }))
        }.toString()

        companion object {
            fun decode(content: String): HostKeys? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                require(obj.keys == setOf("keys", "seed", "attestation", "statements"))
                HostKeys(
                    keys = (obj["keys"] as JsonObject).mapValues { (it.value as JsonPrimitive).content },
                    seed = (obj["seed"] as JsonPrimitive).content.also { require(ConfederationKinds.isHex32(it)) },
                    attestation = (obj["attestation"] as JsonPrimitive).content.also { require(ConfederationKinds.isHex32(it)) },
                    statements = (obj["statements"] as JsonObject).mapValues { (it.value as JsonPrimitive).content },
                )
            }.getOrNull()
        }
    }

    /**
     * One person's 30384: an authorization per role, keyed by group, and the hash of the broadcast
     * their device computed, so two devices that were dealt different things find out by name (D8).
     */
    data class Authorizations(val values: Map<HexKey, String>, val broadcast: HexKey) {
        fun encode(): String = buildJsonObject {
            put("authorizations", JsonObject(values.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) }))
            put("broadcast", broadcast)
        }.toString()

        companion object {
            fun decode(content: String): Authorizations? = runCatching {
                val obj = json.parseToJsonElement(content) as JsonObject
                require(obj.keys == setOf("authorizations", "broadcast"))
                Authorizations(
                    values = (obj["authorizations"] as JsonObject).mapValues { (it.value as JsonPrimitive).content },
                    broadcast = (obj["broadcast"] as JsonPrimitive).content.also { require(ConfederationKinds.isHex32(it)) },
                )
            }.getOrNull()
        }
    }

    /** One value per role, keyed by the role's group: an acknowledgment, or a recovery package. */
    fun encodeByGroup(values: Map<HexKey, String>): String =
        JsonObject(values.entries.sortedBy { it.key }.associate { (k, v) -> k to JsonPrimitive(v) }).toString()

    fun decodeByGroup(content: String): Map<HexKey, String>? = runCatching {
        (json.parseToJsonElement(content) as JsonObject).mapValues { (it.value as JsonPrimitive).content }
    }.getOrNull()

    /** A dealing per role, keyed by the role's group. */
    data class Dealing(val record: String, val ciphertexts: String)

    fun encodeDealings(values: Map<HexKey, Dealing>): String = JsonObject(
        values.entries.sortedBy { it.key }.associate { (k, d) ->
            k to buildJsonObject {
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
}
