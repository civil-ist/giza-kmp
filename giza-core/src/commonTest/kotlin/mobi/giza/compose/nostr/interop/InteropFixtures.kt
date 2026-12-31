package mobi.giza.compose.nostr.interop

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.model.GiftWrapMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GiftWrapSeal
import mobi.giza.compose.database.model.NostrEvent

/*
 * What the interop vectors share: reading the JSON, the keys the NIP-17 goldens were made with, and
 * the path giza's inbox opens a gift wrap along. The vectors and where each came from are in
 * src/commonTest/vectors/README.md.
 */

internal fun vectorJson(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

internal fun JsonObject.hex(key: String): ByteArray = str(key).hexToByteArray()

internal fun JsonObject.objects(key: String): List<JsonObject> = getValue(key).jsonArray.map { it.jsonObject }

internal fun Array<Array<String>>.tagValues(name: String): List<String> = filter { it.size > 1 && it[0] == name }.map { it[1] }

internal fun Array<Array<String>>.tagValue(name: String): String? = tagValues(name).firstOrNull()

/**
 * A NIP-17 golden file from quartz/tools/nip17-vector-gen: one gift wrap per case, the recipient
 * that can open it, and what the generator found inside.
 */
internal class Nip17Golden(text: String) {
    private val root = vectorJson(text)

    /** The client that made the wraps or read them: `nostr-tools 2.26.1`. */
    val source: String = root.str("source")

    /** Each user's public key, as the generator derived it from [SECRET_KEYS]. */
    val users: Map<String, String> = root.getValue("users").jsonObject.mapValues { it.value.jsonPrimitive.content }

    val cases: List<JsonObject> = root.objects("cases")

    fun case(name: String): JsonObject = cases.single { it.str("name") == name }

    /** The key [case] is addressed to: a fixture user's, or the one NIP-17's own example names. */
    fun recipient(case: JsonObject): KeyPair =
        case["recipient_sk"]?.jsonPrimitive?.content?.let { KeyPair(it.hexToByteArray()) } ?: keyPair(case.str("recipient"))

    companion object {
        /** The generator's fixed keys (Nip17VectorFixture.SK in Quartz). */
        val SECRET_KEYS = linkedMapOf(
            "alice" to "44".repeat(32),
            "bob" to "55".repeat(32),
            "carol" to "66".repeat(32),
            "mallory" to "77".repeat(32),
        )

        fun keyPair(who: String) = KeyPair(SECRET_KEYS.getValue(who).hexToByteArray())
    }
}

/** A wrap as giza's inbox opened it: the three rows NostrDao files. */
internal class OpenedWrap(
    val message: GiftWrapMessage,
    val seal: GiftWrapSeal,
    val payload: GiftWrapPayload,
)

/**
 * NostrDao's inbound path for a kind 1059, without the database: the relay check
 * ([NostrEvent.fromEvent] verifies the wrap's id and signature), the wrap row, the address check,
 * then unwrap and unseal. Null wherever giza would not file the wrap.
 */
internal suspend fun openAsGiza(wrapJson: String, recipient: KeyPair): OpenedWrap? {
    val event = NostrEvent.fromEvent(Event.fromJson(wrapJson)) ?: return null
    val message = event.toGiftWrapMessageWithReceiverPTag() ?: return null
    if (!message.isAddressedTo(recipient)) return null
    val seal = message.decryptGiftWrapSeal(recipient) ?: return null
    val payload = seal.decryptGiftWrapPayload(recipient.privKey!!) ?: return null
    return OpenedWrap(message, seal, payload)
}

private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

/**
 * The payload read in the generator's vocabulary, for each field [expect] names, so a golden's
 * `expect` and giza's reading compare as JSON. `id` is the rumor's NIP-01 id, recomputed: what a
 * reply or a reaction from another client cites.
 */
internal fun GiftWrapPayload.readAs(expect: JsonObject): JsonObject = JsonObject(
    expect.keys.associateWith { key ->
        when (key) {
            "id" -> JsonPrimitive(rumorEventId())
            "kind" -> JsonPrimitive(kind)
            "pubkey" -> JsonPrimitive(publicKey)
            "content" -> JsonPrimitive(content)
            "recipients" -> strings(tags.tagValues("p").sorted())
            "reply_to", "target", "deletes" -> strings(tags.tagValues("e"))
            "subject" -> parseSubject()?.let(::JsonPrimitive) ?: JsonNull
            "file" -> JsonObject(
                mapOf(
                    "url" to JsonPrimitive(content),
                    "type" to JsonPrimitive(tags.tagValue("file-type")),
                    "algorithm" to JsonPrimitive(tags.tagValue("encryption-algorithm")),
                    "key" to JsonPrimitive(tags.tagValue("decryption-key")),
                    "nonce" to JsonPrimitive(tags.tagValue("decryption-nonce")),
                    "x" to JsonPrimitive(tags.tagValue("x")),
                ),
            )
            else -> JsonPrimitive("giza has no reading for '$key'")
        }
    },
)

/** The differences between [ours] and [theirs], one line each, for an assertion message. */
internal fun diff(name: String, ours: JsonObject, theirs: JsonObject): List<String> =
    theirs.mapNotNull { (key, value) ->
        val mine: JsonElement? = ours[key]
        if (mine == value) null else "$name.$key: giza=$mine expected=$value"
    }
