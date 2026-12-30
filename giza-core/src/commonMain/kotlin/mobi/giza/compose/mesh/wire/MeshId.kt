package mobi.giza.compose.mesh.wire

import fr.acinq.bitcoin.Crypto

/**
 * An 8-byte mesh identifier: a peer id, a recipient, a route hop or a fragment id. Compared by
 * content, rendered as 16 lowercase hex characters.
 */
class MeshId(bytes: ByteArray) {
    private val value: ByteArray = bytes.copyOf()

    init {
        require(bytes.size == SIZE) { "a mesh id is $SIZE bytes" }
    }

    fun toByteArray(): ByteArray = value.copyOf()

    val hex: String get() = value.toLowerHex()

    override fun equals(other: Any?): Boolean = other is MeshId && other.value.contentEquals(value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = hex

    companion object {
        const val SIZE: Int = 8

        /** `ff × 8`: the broadcast recipient. An absent recipient is an undirected broadcast. */
        val BROADCAST: MeshId = MeshId(ByteArray(SIZE) { 0xFF.toByte() })

        /**
         * `SHA-256(noiseStaticPublicKey)[0..8]` (spec §6). This is a binding, not a convention: an
         * announce or handshake whose sender id does not derive from its key is rejected.
         */
        fun ofNoiseKey(noiseStaticPublicKey: ByteArray): MeshId =
            MeshId(Crypto.sha256(noiseStaticPublicKey).copyOfRange(0, SIZE))

        fun parse(hex: String): MeshId? {
            if (hex.length != SIZE * 2) return null
            return hex.hexToBytesOrNull()?.let(::MeshId)
        }

        /** Shorter ids are zero-padded and longer ones truncated, as both clients encode them. */
        fun fit(bytes: ByteArray): MeshId = MeshId(ByteArray(SIZE) { i -> if (i < bytes.size) bytes[i] else 0 })
    }
}

internal fun ByteArray.toLowerHex(): String {
    val chars = "0123456789abcdef"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        out.append(chars[v ushr 4]).append(chars[v and 0x0F])
    }
    return out.toString()
}

internal fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = this[2 * i].digitToIntOrNull(16) ?: return null
        val lo = this[2 * i + 1].digitToIntOrNull(16) ?: return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
