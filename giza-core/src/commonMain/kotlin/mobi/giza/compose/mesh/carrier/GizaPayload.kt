package mobi.giza.compose.mesh.carrier

import mobi.giza.compose.mesh.wire.ByteReader
import mobi.giza.compose.mesh.wire.ByteWriter
import mobi.giza.compose.mesh.wire.MeshWireException
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.decodeUtf8OrNull

/**
 * Giza's Noise payload, type `0x47` (D3): sent only to a peer whose announce carries Giza's marker,
 * inside a session, so nothing in it is ever seen by anyone else. The body is TLVs with a one-byte
 * type and a two-byte big-endian length:
 *
 * | TLV | value |
 * |---|---|
 * | `0x01` | subtype, one byte |
 * | `0x02` | a Nostr event's JSON: a carried event, or a binding |
 * | `0x03` | an event id being acknowledged, 32 bytes |
 * | `0x04` | presence tags, a whole number of 8-byte tags |
 *
 * Unknown TLVs are skipped, so a later Giza can add one. A subtype this one does not know is
 * dropped by [decode], which returns null.
 */
sealed interface GizaPayload {
    /** A carried Nostr event (D1): a gift wrap or a group event, exactly as signed. */
    class CarriedEvent(val json: String) : GizaPayload

    /** "I have stored this event" (D6): only ever sent after the event is persisted. */
    class StoredAck(eventId: ByteArray) : GizaPayload {
        val eventId: ByteArray = eventId.copyOf()

        init {
            require(eventId.size == 32) { "an event id is 32 bytes" }
        }
    }

    /** This phone's presence tags (D4 step 2). */
    class Tags(val tags: List<ByteArray>) : GizaPayload

    /** A kind 30436 binding (D4 step 3), after a tag matched. */
    class Binding(val json: String) : GizaPayload

    /** "I will publish for you" (D10): sent to bound peers while the gateway setting is on. */
    data object GatewayOffer : GizaPayload

    /** "Publish this for me" (D10): a carried event and the relays its sender would have used. */
    class Uplink(val json: String, val relays: List<String>) : GizaPayload

    fun encode(): ByteArray {
        val w = ByteWriter()
        fun tlv(type: Int, value: ByteArray) {
            require(value.size <= 0xFFFF) { "a carrier TLV holds at most 65535 bytes" }
            w.u8(type).u16(value.size).bytes(value)
        }
        when (this) {
            is CarriedEvent -> {
                tlv(TLV_SUBTYPE, byteArrayOf(SUB_EVENT.toByte()))
                tlv(TLV_EVENT, json.encodeToByteArray())
            }
            is StoredAck -> {
                tlv(TLV_SUBTYPE, byteArrayOf(SUB_ACK.toByte()))
                tlv(TLV_EVENT_ID, eventId)
            }
            is Tags -> {
                tlv(TLV_SUBTYPE, byteArrayOf(SUB_TAGS.toByte()))
                tlv(TLV_TAGS, tags.fold(ByteArray(0)) { acc, t -> acc + t })
            }
            is Binding -> {
                tlv(TLV_SUBTYPE, byteArrayOf(SUB_BINDING.toByte()))
                tlv(TLV_EVENT, json.encodeToByteArray())
            }
            GatewayOffer -> tlv(TLV_SUBTYPE, byteArrayOf(SUB_GATEWAY_OFFER.toByte()))
            is Uplink -> {
                tlv(TLV_SUBTYPE, byteArrayOf(SUB_UPLINK.toByte()))
                tlv(TLV_EVENT, json.encodeToByteArray())
                tlv(TLV_RELAYS, relays.take(MAX_UPLINK_RELAYS).joinToString("\n").encodeToByteArray())
            }
        }
        return w.toByteArray()
    }

    /** The whole Noise plaintext: `[0x47][body]`. */
    fun toPlaintext(): ByteArray = NoisePayloadType.frame(NoisePayloadType.GIZA, encode())

    companion object {
        /**
         * A carried event is at most 60 KiB, inside the two-byte TLV length (D7 said 64 KiB; the TLV
         * cannot hold that). Phase 0 check 5 measures what Giza actually sends.
         */
        const val MAX_EVENT_JSON_BYTES: Int = 60 * 1024

        private const val TLV_SUBTYPE = 0x01
        private const val TLV_EVENT = 0x02
        private const val TLV_EVENT_ID = 0x03
        private const val TLV_TAGS = 0x04
        private const val TLV_RELAYS = 0x05

        /** An uplink names at most this many relays; the gateway checks each. */
        const val MAX_UPLINK_RELAYS: Int = 8
        private const val SUB_EVENT = 0x01
        private const val SUB_ACK = 0x02
        private const val SUB_TAGS = 0x03
        private const val SUB_BINDING = 0x04
        private const val SUB_GATEWAY_OFFER = 0x05
        private const val SUB_UPLINK = 0x06

        /** The payload in a `0x47` body, or null for anything malformed, oversized or unknown. */
        fun decode(body: ByteArray): GizaPayload? = try {
            val fields = HashMap<Int, ByteArray>()
            val r = ByteReader(body)
            while (r.remaining > 0) {
                val type = r.u8()
                val value = r.bytes(r.u16())
                if (type in fields) return null // a duplicate field is never ours
                fields[type] = value
            }
            val subtype = fields[TLV_SUBTYPE]?.singleOrNull()?.toInt() ?: return null
            when (subtype) {
                SUB_EVENT -> fields[TLV_EVENT]?.takeIf { it.size <= MAX_EVENT_JSON_BYTES }?.decodeUtf8OrNull()?.let(::CarriedEvent)
                SUB_ACK -> fields[TLV_EVENT_ID]?.takeIf { it.size == 32 }?.let(::StoredAck)
                SUB_TAGS -> fields[TLV_TAGS]?.let(mobi.giza.compose.mesh.identity.PresenceTags::decode)?.let(::Tags)
                SUB_BINDING -> fields[TLV_EVENT]?.takeIf { it.size <= 4_096 }?.decodeUtf8OrNull()?.let(::Binding)
                SUB_GATEWAY_OFFER -> GatewayOffer
                SUB_UPLINK -> {
                    val json = fields[TLV_EVENT]?.takeIf { it.size <= MAX_EVENT_JSON_BYTES }?.decodeUtf8OrNull()
                    val relays = fields[TLV_RELAYS]?.decodeUtf8OrNull()?.split('\n')?.filter { it.isNotBlank() }?.take(MAX_UPLINK_RELAYS)
                    if (json == null || relays == null) null else Uplink(json, relays)
                }
                else -> null
            }
        } catch (_: MeshWireException) {
            null
        }
    }
}
