package mobi.giza.compose.mesh.wire

import fr.acinq.bitcoin.Crypto

/**
 * The payload bytes exactly as they arrived, kept beside the decoded payload so a re-encode (a
 * relay's TTL decrement, a signature check) reproduces the originator's bytes instead of running
 * this platform's DEFLATE over the payload (spec §5). The hash ties the bytes to the payload they
 * decode to: change the payload and the encoder compresses afresh.
 */
class WirePayload internal constructor(
    bytes: ByteArray,
    val compressed: Boolean,
    private val payloadSha256: ByteArray,
) {
    private val stored = bytes.copyOf()

    val bytes: ByteArray get() = stored.copyOf()

    internal fun storedBytes(): ByteArray = stored

    internal fun matches(payload: ByteArray): Boolean = Crypto.sha256(payload).contentEquals(payloadSha256)

    internal companion object {
        fun of(bytes: ByteArray, compressed: Boolean, payload: ByteArray) =
            WirePayload(bytes, compressed, Crypto.sha256(payload))
    }
}

/**
 * One bitchat mesh frame (spec §1):
 *
 * ```
 * version(1) type(1) ttl(1) timestamp(8) flags(1) payloadLength(2 | 4)
 * senderID(8) [recipientID(8)] [route: count(1) + 8n, v2 only]
 * [originalSize(2 | 4), when compressed] payload [signature(64)]
 * ```
 *
 * Every multi-byte integer is big-endian. `payloadLength` counts the payload and, when compressed,
 * the original-size field; never the route. Equality ignores [wirePayload].
 */
class MeshPacket(
    val version: Int = 1,
    val type: Int,
    val ttl: Int,
    val timestamp: Long,
    val senderId: MeshId,
    val recipientId: MeshId? = null,
    val route: List<MeshId>? = null,
    payload: ByteArray = ByteArray(0),
    signature: ByteArray? = null,
    val isRsr: Boolean = false,
    /** Set by [decode]; null for a packet built here. */
    val wirePayload: WirePayload? = null,
) {
    private val payloadBytes: ByteArray = payload.copyOf()
    private val signatureBytes: ByteArray? = signature?.copyOf()

    init {
        require(signature == null || signature.size == SIGNATURE_SIZE) { "a signature is $SIGNATURE_SIZE bytes" }
    }

    val payload: ByteArray get() = payloadBytes.copyOf()
    val signature: ByteArray? get() = signatureBytes?.copyOf()

    fun copy(
        ttl: Int = this.ttl,
        signature: ByteArray? = this.signatureBytes,
        isRsr: Boolean = this.isRsr,
        recipientId: MeshId? = this.recipientId,
    ): MeshPacket = MeshPacket(
        version, type, ttl, timestamp, senderId, recipientId, route, payloadBytes, signature, isRsr, wirePayload,
    )

    /** Padded to its bucket whatever the policy: the form the signature preimage uses. */
    fun encode(): ByteArray = encode(PaddingPolicy.ALWAYS)

    fun encodeUnpadded(): ByteArray = encode(PaddingPolicy.NEVER)

    /** The frame as it goes on the air under [padding]. */
    fun encode(padding: PaddingPolicy): ByteArray {
        val raw = encodeCore()
        return if (padding.pads(type)) MeshPadding.pad(raw, MeshPadding.optimalBlockSize(raw.size)) else raw
    }

    private fun encodeCore(): ByteArray {
        if (version != 1 && version != 2) throw MeshWireException("unsupported protocol version")
        val v2 = version == 2
        val lengthField = if (v2) 4 else 2
        val maxOriginal = if (v2) UInt.MAX_VALUE.toLong() else 0xFFFFL

        // Reuse the originator's bytes while the payload is unchanged; otherwise decide like the clients.
        val reused = wirePayload?.takeIf { it.matches(payloadBytes) }
        val wireBytes: ByteArray
        val compressed: Boolean
        if (reused != null) {
            wireBytes = reused.storedBytes()
            compressed = reused.compressed
        } else {
            val fresh = if (payloadBytes.size <= maxOriginal && MeshCompression.shouldCompress(payloadBytes)) {
                MeshCompression.compress(payloadBytes)
            } else {
                null
            }
            wireBytes = fresh ?: payloadBytes
            compressed = fresh != null
        }
        val originalSizeField = if (compressed) lengthField else 0
        val payloadFieldLength = wireBytes.size.toLong() + originalSizeField
        if (!v2 && (payloadFieldLength > 0xFFFF || payloadBytes.size > 0xFFFF)) {
            throw MeshWireException("payload exceeds the v1 u16 length field")
        }
        val hops = if (v2) route.orEmpty() else emptyList()
        if (hops.size > 255) throw MeshWireException("route has more than 255 hops")

        val out = ByteWriter()
        out.u8(version)
        out.u8(type)
        out.u8(ttl)
        out.u64(timestamp)
        var flags = 0
        if (recipientId != null) flags = flags or PacketFlags.HAS_RECIPIENT
        if (signatureBytes != null) flags = flags or PacketFlags.HAS_SIGNATURE
        if (compressed) flags = flags or PacketFlags.IS_COMPRESSED
        if (hops.isNotEmpty()) flags = flags or PacketFlags.HAS_ROUTE
        if (isRsr) flags = flags or PacketFlags.IS_RSR
        out.u8(flags)
        if (v2) out.u32(payloadFieldLength) else out.u16(payloadFieldLength.toInt())
        out.bytes(senderId.toByteArray())
        recipientId?.let { out.bytes(it.toByteArray()) }
        if (hops.isNotEmpty()) {
            out.u8(hops.size)
            hops.forEach { out.bytes(it.toByteArray()) }
        }
        if (compressed) {
            if (v2) out.u32(payloadBytes.size.toLong()) else out.u16(payloadBytes.size)
        }
        out.bytes(wireBytes)
        signatureBytes?.let { out.bytes(it) }
        return out.toByteArray()
    }

    override fun equals(other: Any?): Boolean = other is MeshPacket &&
        version == other.version && type == other.type && ttl == other.ttl &&
        timestamp == other.timestamp && senderId == other.senderId &&
        recipientId == other.recipientId && route == other.route &&
        payloadBytes.contentEquals(other.payloadBytes) &&
        signatureBytes.contentEquals(other.signatureBytes) &&
        isRsr == other.isRsr

    override fun hashCode(): Int {
        var h = version
        h = 31 * h + type
        h = 31 * h + timestamp.hashCode()
        h = 31 * h + senderId.hashCode()
        h = 31 * h + payloadBytes.contentHashCode()
        return h
    }

    override fun toString(): String =
        "MeshPacket(v$version type=0x${type.toString(16)} ttl=$ttl from=$senderId to=$recipientId ${payloadBytes.size}B)"

    companion object {
        const val SIGNATURE_SIZE: Int = 64
        private const val V1_HEADER_SIZE = 14
        private const val V2_HEADER_SIZE = 16

        /**
         * Decodes a frame, padded or not: as received first, then with padding stripped. Per-type
         * ceilings and the DEFLATE ratio bound are checked before anything is allocated for the payload.
         */
        fun decode(data: ByteArray): MeshPacket = try {
            decodeCore(data)
        } catch (e: MeshWireException) {
            val unpadded = MeshPadding.unpad(data)
            if (unpadded.size == data.size) throw e
            decodeCore(unpadded)
        }

        fun decodeOrNull(data: ByteArray): MeshPacket? = try {
            decode(data)
        } catch (_: MeshWireException) {
            null
        }

        private fun decodeCore(raw: ByteArray): MeshPacket {
            if (raw.size < V1_HEADER_SIZE + MeshId.SIZE) throw MeshWireException("shorter than a v1 header")
            val r = ByteReader(raw)
            val version = r.u8()
            if (version != 1 && version != 2) throw MeshWireException("unsupported protocol version")
            val v2 = version == 2
            if (raw.size < (if (v2) V2_HEADER_SIZE else V1_HEADER_SIZE) + MeshId.SIZE) {
                throw MeshWireException("shorter than the header")
            }
            val type = r.u8()
            val ttl = r.u8()
            val timestamp = r.u64()
            val flags = r.u8()
            val hasRecipient = flags and PacketFlags.HAS_RECIPIENT != 0
            val hasSignature = flags and PacketFlags.HAS_SIGNATURE != 0
            val isCompressed = flags and PacketFlags.IS_COMPRESSED != 0
            val hasRoute = v2 && flags and PacketFlags.HAS_ROUTE != 0
            val isRsr = flags and PacketFlags.IS_RSR != 0
            val lengthField = if (v2) 4 else 2
            val payloadLength: Long = if (v2) r.u32() else r.u16().toLong()

            val sender = MeshId(r.bytes(MeshId.SIZE))
            val recipient = if (hasRecipient) MeshId(r.bytes(MeshId.SIZE)) else null
            val route = if (hasRoute) {
                val count = r.u8()
                List(count) { MeshId(r.bytes(MeshId.SIZE)) }.ifEmpty { null }
            } else {
                null
            }

            val cap = PayloadLimits.maxPayloadBytes(type).toLong()
            val payload: ByteArray
            val wire: WirePayload
            if (isCompressed) {
                if (payloadLength < lengthField) throw MeshWireException("compressed payload shorter than its size field")
                val original: Long = if (v2) r.u32() else r.u16().toLong()
                if (original == 0L || original > cap) throw MeshWireException("original size outside the type ceiling")
                val compressedLength = payloadLength - lengthField
                if (compressedLength == 0L) throw MeshWireException("compressed payload has no deflate bytes")
                if (original > compressedLength * PayloadLimits.MAX_DEFLATE_RATIO) {
                    throw MeshWireException("impossible compression ratio")
                }
                if (compressedLength > r.remaining) throw MeshWireException("truncated")
                val stream = r.bytes(compressedLength.toInt())
                payload = MeshCompression.decompress(stream, original.toInt())
                    ?: throw MeshWireException("invalid deflate stream")
                wire = WirePayload.of(stream, true, payload)
            } else {
                if (payloadLength > cap) throw MeshWireException("payload exceeds the type ceiling")
                if (payloadLength > r.remaining) throw MeshWireException("truncated")
                payload = r.bytes(payloadLength.toInt())
                wire = WirePayload.of(payload, false, payload)
            }
            val signature = if (hasSignature) r.bytes(SIGNATURE_SIZE) else null
            return MeshPacket(version, type, ttl, timestamp, sender, recipient, route, payload, signature, isRsr, wire)
        }
    }
}

internal class ByteWriter {
    private val buffer = okio.Buffer()
    fun u8(v: Int) = apply { buffer.writeByte(v and 0xFF) }
    fun u16(v: Int) = apply { buffer.writeShort(v and 0xFFFF) }
    fun u32(v: Long) = apply { buffer.writeInt(v.toInt()) }
    fun u64(v: Long) = apply { buffer.writeLong(v) }
    fun bytes(b: ByteArray) = apply { buffer.write(b) }
    fun toByteArray(): ByteArray = buffer.readByteArray()
}

internal class ByteReader(private val data: ByteArray) {
    private var offset = 0
    val remaining: Int get() = data.size - offset

    fun u8(): Int {
        if (offset >= data.size) throw MeshWireException("truncated")
        return data[offset++].toInt() and 0xFF
    }

    fun u16(): Int = (u8() shl 8) or u8()
    fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
    fun u64(): Long = (u32() shl 32) or u32()

    fun bytes(n: Int): ByteArray {
        if (n < 0 || n > remaining) throw MeshWireException("truncated")
        return data.copyOfRange(offset, offset + n).also { offset += n }
    }
}
