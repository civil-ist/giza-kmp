package mobi.giza.compose.mesh.wire

/**
 * The bitchat capability bitfield: a minimal little-endian `u64`. A client advertises only what it
 * implements (spec §8.1), so Giza never claims a bitchat bit for its own features.
 */
data class PeerCapabilities(val raw: Long) {
    fun contains(other: PeerCapabilities): Boolean = raw and other.raw == other.raw

    operator fun plus(other: PeerCapabilities) = PeerCapabilities(raw or other.raw)

    /** Minimal little-endian: at least one byte, no trailing zero bytes beyond the first. */
    fun encoded(): ByteArray {
        val out = ArrayList<Byte>(2)
        var v = raw
        do {
            out.add((v and 0xFF).toByte())
            v = v ushr 8
        } while (v != 0L)
        return out.toByteArray()
    }

    companion object {
        val NONE = PeerCapabilities(0)
        val PRIVATE_MEDIA = PeerCapabilities(1L shl 8)
        val PRIVATE_MEDIA_RECEIPTS = PeerCapabilities(1L shl 9)

        fun decode(bytes: ByteArray): PeerCapabilities {
            var v = 0L
            for (i in 0 until minOf(bytes.size, 8)) v = v or ((bytes[i].toLong() and 0xFF) shl (8 * i))
            return PeerCapabilities(v)
        }

        fun isCanonical(bytes: ByteArray): Boolean =
            bytes.isNotEmpty() && bytes.size <= 8 && decode(bytes).encoded().contentEquals(bytes)
    }
}

/** A TLV this codec does not model, kept so a re-encode does not erase a newer client's extension. */
class UnknownTlv(val type: Int, value: ByteArray) {
    val value: ByteArray = value.copyOf()

    override fun equals(other: Any?): Boolean = other is UnknownTlv && other.type == type && other.value.contentEquals(value)

    override fun hashCode(): Int = 31 * type + value.contentHashCode()
}

/**
 * The identity announce, payload of a `0x01` packet (spec §8.1). One-byte type, one-byte length.
 * Required: nickname, Noise static key, Ed25519 signing key. Optional: direct neighbours,
 * capabilities, bridge geohash. Unknown TLVs are skipped on decode, kept, and re-emitted last.
 *
 * Giza's marker (D4) is one such TLV, [GIZA_MARKER_TLV], which stock clients skip.
 */
class Announce(
    val nickname: String,
    noisePublicKey: ByteArray,
    signingPublicKey: ByteArray,
    val directNeighbors: List<MeshId>? = null,
    val capabilities: PeerCapabilities? = null,
    val bridgeGeohash: String? = null,
    val unknownTlvs: List<UnknownTlv> = emptyList(),
) {
    val noisePublicKey: ByteArray = noisePublicKey.copyOf()
    val signingPublicKey: ByteArray = signingPublicKey.copyOf()

    /**
     * Spec §6: the frame's sender id must derive from the Noise key it announces. An announce that
     * fails this is an impersonation attempt and is dropped before anything else reads it.
     */
    fun derivesTo(senderId: MeshId): Boolean = noisePublicKey.size == 32 && MeshId.ofNoiseKey(noisePublicKey) == senderId

    /** True when the announce carries Giza's marker TLV. */
    val isGiza: Boolean get() = unknownTlvs.any { it.type == GIZA_MARKER_TLV }

    fun encode(): ByteArray {
        val nick = nickname.encodeToByteArray()
        if (nick.size > 255) throw MeshWireException("nickname over 255 bytes")
        if (noisePublicKey.size > 255 || signingPublicKey.size > 255) throw MeshWireException("key over 255 bytes")
        val out = ByteWriter()
        out.tlv(TLV_NICKNAME, nick)
        out.tlv(TLV_NOISE_KEY, noisePublicKey)
        out.tlv(TLV_SIGNING_KEY, signingPublicKey)
        directNeighbors?.takeIf { it.isNotEmpty() }?.let { neighbours ->
            out.tlv(TLV_DIRECT_NEIGHBORS, neighbours.take(MAX_NEIGHBORS).fold(ByteArray(0)) { acc, id -> acc + id.toByteArray() })
        }
        capabilities?.let { out.tlv(TLV_CAPABILITIES, it.encoded()) }
        bridgeGeohash?.encodeToByteArray()?.takeIf { it.isNotEmpty() && it.size <= MAX_GEOHASH_BYTES }?.let {
            out.tlv(TLV_BRIDGE_GEOHASH, it)
        }
        for (u in unknownTlvs) {
            if (u.value.size > 255) throw MeshWireException("unknown TLV over 255 bytes")
            out.tlv(u.type, u.value)
        }
        return out.toByteArray()
    }

    /** The same announce with Giza's marker added once. */
    fun withGizaMarker(): Announce = if (isGiza) this else Announce(
        nickname, noisePublicKey, signingPublicKey, directNeighbors, capabilities, bridgeGeohash,
        unknownTlvs + UnknownTlv(GIZA_MARKER_TLV, byteArrayOf(GIZA_MARKER_VERSION.toByte())),
    )

    companion object {
        private const val TLV_NICKNAME = 0x01
        private const val TLV_NOISE_KEY = 0x02
        private const val TLV_SIGNING_KEY = 0x03
        private const val TLV_DIRECT_NEIGHBORS = 0x04
        private const val TLV_CAPABILITIES = 0x05
        private const val TLV_BRIDGE_GEOHASH = 0x06
        private const val MAX_NEIGHBORS = 10
        private const val MAX_GEOHASH_BYTES = 12

        /** Giza's announce marker (D4): free in both upstream registries and Sonar's (check 2). */
        const val GIZA_MARKER_TLV: Int = 0x47
        const val GIZA_MARKER_VERSION: Int = 1

        fun decode(data: ByteArray): Announce {
            var nickname: String? = null
            var noiseKey: ByteArray? = null
            var signingKey: ByteArray? = null
            var neighbours: List<MeshId>? = null
            var capabilities: PeerCapabilities? = null
            var geohash: String? = null
            val unknown = ArrayList<UnknownTlv>()
            for ((t, value) in tlvs(data)) {
                when (t) {
                    TLV_NICKNAME -> nickname = value.decodeUtf8OrNull()
                    TLV_NOISE_KEY -> noiseKey = value
                    TLV_SIGNING_KEY -> signingKey = value
                    TLV_DIRECT_NEIGHBORS -> if (value.isNotEmpty() && value.size % 8 == 0) {
                        neighbours = (value.indices step 8).map { MeshId(value.copyOfRange(it, it + 8)) }
                    }
                    TLV_CAPABILITIES -> capabilities = PeerCapabilities.decode(value)
                    TLV_BRIDGE_GEOHASH -> if (value.size <= MAX_GEOHASH_BYTES) geohash = value.decodeUtf8OrNull()
                    else -> unknown += UnknownTlv(t, value)
                }
            }
            return Announce(
                nickname = nickname ?: throw MeshWireException("announce without nickname"),
                noisePublicKey = noiseKey ?: throw MeshWireException("announce without noise key"),
                signingPublicKey = signingKey ?: throw MeshWireException("announce without signing key"),
                directNeighbors = neighbours,
                capabilities = capabilities,
                bridgeGeohash = geohash,
                unknownTlvs = unknown,
            )
        }
    }
}

/**
 * Noise payload `0x21` (spec §8.5): capabilities and the Ed25519 key, proven by the session they
 * arrive in. Strict: duplicates, non-canonical capabilities, bad lengths, missing fields and unknown
 * versions are rejected; unknown TLV types are skipped.
 */
class AuthenticatedPeerState(val capabilities: PeerCapabilities, signingPublicKey: ByteArray) {
    val signingPublicKey: ByteArray = signingPublicKey.copyOf()

    init {
        require(signingPublicKey.size == 32) { "an Ed25519 key is 32 bytes" }
    }

    fun encode(): ByteArray {
        val caps = capabilities.encoded()
        return ByteWriter().u8(VERSION).tlv(TLV_CAPABILITIES, caps).tlv(TLV_SIGNING_KEY, signingPublicKey).toByteArray()
    }

    companion object {
        private const val VERSION = 0x01
        private const val TLV_CAPABILITIES = 0x01
        private const val TLV_SIGNING_KEY = 0x02

        fun decode(data: ByteArray): AuthenticatedPeerState {
            if (data.isEmpty() || data[0].toInt() != VERSION) throw MeshWireException("unknown peer-state version")
            var caps: PeerCapabilities? = null
            var key: ByteArray? = null
            for ((t, value) in tlvs(data, start = 1, strict = true)) {
                when (t) {
                    TLV_CAPABILITIES -> {
                        if (caps != null || !PeerCapabilities.isCanonical(value)) {
                            throw MeshWireException("duplicate or non-canonical capabilities")
                        }
                        caps = PeerCapabilities.decode(value)
                    }
                    TLV_SIGNING_KEY -> {
                        if (key != null || value.size != 32) throw MeshWireException("duplicate or malformed signing key")
                        key = value
                    }
                }
            }
            return AuthenticatedPeerState(
                caps ?: throw MeshWireException("peer state without capabilities"),
                key ?: throw MeshWireException("peer state without signing key"),
            )
        }
    }
}

internal fun ByteWriter.tlv(type: Int, value: ByteArray): ByteWriter {
    require(value.size <= 255) { "a one-byte TLV holds at most 255 bytes" }
    return u8(type).u8(value.size).bytes(value)
}

/**
 * One-byte-length TLVs from [start]. A value that overruns the data is an error. A lone trailing
 * byte is ignored, as both reference decoders ignore it, unless [strict] asks for an error.
 */
internal fun tlvs(data: ByteArray, start: Int = 0, strict: Boolean = false): List<Pair<Int, ByteArray>> {
    val out = ArrayList<Pair<Int, ByteArray>>()
    var o = start
    while (o < data.size) {
        if (o + 2 > data.size) {
            if (strict) throw MeshWireException("truncated TLV header")
            break
        }
        val t = data[o].toInt() and 0xFF
        val len = data[o + 1].toInt() and 0xFF
        o += 2
        if (o + len > data.size) throw MeshWireException("TLV length overruns the payload")
        out += t to data.copyOfRange(o, o + len)
        o += len
    }
    return out
}

internal fun ByteArray.decodeUtf8OrNull(): String? = try {
    decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}
