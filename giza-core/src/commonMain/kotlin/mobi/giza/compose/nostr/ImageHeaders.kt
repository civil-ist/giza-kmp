package mobi.giza.compose.nostr

/**
 * Reads an image's width and height from its header, without decoding a pixel.
 *
 * A preview's thumbnail arrives from whoever sent the message, so its size has to be known
 * before anything decodes it: a few bytes can declare a picture large enough to exhaust memory.
 * docs/link-previews.md, D5.6. Pure Kotlin, so every target makes the same decision.
 */
object ImageHeaders {
    data class Size(val width: Int, val height: Int)

    const val JPEG = "image/jpeg"
    const val PNG = "image/png"
    const val WEBP = "image/webp"

    /** The size [bytes] declares for [mime], or null if they are not a well-formed header of that type. */
    fun sizeOf(bytes: ByteArray, mime: String): Size? = when (mime) {
        JPEG -> jpegSize(bytes)
        PNG -> pngSize(bytes)
        WEBP -> webpSize(bytes)
        else -> null
    }?.takeIf { it.width > 0 && it.height > 0 }

    private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 0xff
    private fun be16(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl 8) or u8(bytes, at + 1)
    private fun le16(bytes: ByteArray, at: Int): Int = u8(bytes, at) or (u8(bytes, at + 1) shl 8)
    private fun le24(bytes: ByteArray, at: Int): Int = le16(bytes, at) or (u8(bytes, at + 2) shl 16)
    private fun be32(bytes: ByteArray, at: Int): Long =
        (be16(bytes, at).toLong() shl 16) or be16(bytes, at + 2).toLong()

    private fun jpegSize(bytes: ByteArray): Size? {
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return null
        var i = 2
        while (i + 3 < bytes.size) {
            if (u8(bytes, i) != 0xFF) return null
            var marker = u8(bytes, i + 1)
            // Fill bytes: any number of 0xFF may precede a marker.
            while (marker == 0xFF && i + 2 < bytes.size) {
                i += 1
                marker = u8(bytes, i + 1)
            }
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            if (marker == 0xD9 || marker == 0xDA) return null // end, or scan data before any frame
            if (i + 3 >= bytes.size) return null
            val length = be16(bytes, i + 2)
            if (length < 2) return null
            val isFrame = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isFrame) {
                if (length < 7 || i + 2 + length > bytes.size) return null
                return Size(width = be16(bytes, i + 7), height = be16(bytes, i + 5))
            }
            i += 2 + length
        }
        return null
    }

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    private fun pngSize(bytes: ByteArray): Size? {
        if (bytes.size < 24) return null
        for (k in PNG_SIGNATURE.indices) if (bytes[k] != PNG_SIGNATURE[k]) return null
        if (bytes.decodeToString(12, 16) != "IHDR") return null
        val width = be32(bytes, 16)
        val height = be32(bytes, 20)
        if (width > Int.MAX_VALUE || height > Int.MAX_VALUE) return null
        return Size(width.toInt(), height.toInt())
    }

    private fun webpSize(bytes: ByteArray): Size? {
        if (bytes.size < 30) return null
        if (bytes.decodeToString(0, 4) != "RIFF" || bytes.decodeToString(8, 12) != "WEBP") return null
        return when (bytes.decodeToString(12, 16)) {
            // Lossy: a key frame's start code, then 14-bit width and height.
            "VP8 " -> {
                if (u8(bytes, 23) != 0x9D || u8(bytes, 24) != 0x01 || u8(bytes, 25) != 0x2A) return null
                Size(le16(bytes, 26) and 0x3FFF, le16(bytes, 28) and 0x3FFF)
            }
            // Lossless: a signature byte, then 14-bit width-1 and height-1 packed little-endian.
            "VP8L" -> {
                if (u8(bytes, 20) != 0x2F) return null
                val b1 = u8(bytes, 21)
                val b2 = u8(bytes, 22)
                val b3 = u8(bytes, 23)
                val b4 = u8(bytes, 24)
                val width = 1 + (((b2 and 0x3F) shl 8) or b1)
                val height = 1 + (((b4 and 0x0F) shl 10) or (b3 shl 2) or ((b2 and 0xC0) shr 6))
                Size(width, height)
            }
            // Extended: 24-bit canvas width-1 and height-1.
            "VP8X" -> Size(1 + le24(bytes, 24), 1 + le24(bytes, 27))
            else -> null
        }
    }
}
