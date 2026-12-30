package mobi.giza.compose.mesh.wire

/**
 * PKCS#7-style frame padding (spec §4). Every pad byte equals the pad length. A frame more than
 * 255 bytes below its bucket travels unpadded rather than padded to a smaller bucket. Decoders
 * accept either shape, so what gets padded is airtime, not compatibility.
 */
object MeshPadding {
    val BLOCK_SIZES: IntArray = intArrayOf(256, 512, 1024, 2048)

    /** The smallest bucket that fits [dataSize] plus 16, or [dataSize] itself when none does. */
    fun optimalBlockSize(dataSize: Int): Int {
        val total = dataSize + 16
        for (b in BLOCK_SIZES) if (total <= b) return b
        return dataSize
    }

    fun pad(data: ByteArray, target: Int): ByteArray {
        if (data.size >= target) return data
        val needed = target - data.size
        if (needed > 255) return data
        return data + ByteArray(needed) { needed.toByte() }
    }

    /** Strips a valid tail of `n` bytes of value `n`; anything else comes back unchanged. */
    fun unpad(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        val padLength = data.last().toInt() and 0xFF
        if (padLength == 0 || padLength > data.size) return data
        val start = data.size - padLength
        for (i in start until data.size) if (data[i] != data.last()) return data
        return data.copyOfRange(0, start)
    }
}

/** Which frames are padded on the way out. */
enum class PaddingPolicy {
    /** Every frame: the shape the signature preimage is computed over. */
    ALWAYS,

    /** Noise handshake and transport frames only: what both reference clients send today. */
    NOISE_ONLY,
    NEVER;

    fun pads(packetType: Int): Boolean = when (this) {
        ALWAYS -> true
        NEVER -> false
        NOISE_ONLY -> packetType == MessageType.NOISE_HANDSHAKE || packetType == MessageType.NOISE_ENCRYPTED
    }
}
