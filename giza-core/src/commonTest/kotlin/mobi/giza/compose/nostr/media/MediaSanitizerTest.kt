package mobi.giza.compose.nostr.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the sanitizer takes from a picture before it is sent, read off the picture rather than
 * the type it was given. docs/p2p-media-webtorrent.md, Phase 5; found in review.
 */
class MediaSanitizerTest {

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun ascii(text: String) = text.encodeToByteArray()
    private fun chunk(type: String, body: ByteArray) = ascii(type) + le32(body.size) + body + (if (body.size % 2 == 1) byteArrayOf(0) else byteArrayOf())
    private fun text(bytes: ByteArray) = bytes.decodeToString(throwOnInvalidSequence = false)

    private val vp8 = ByteArray(31) { (it * 7 + 3).toByte() }

    private fun webp(): ByteArray {
        val vp8x = byteArrayOf(0x0C, 0, 0, 0, 9, 0, 0, 9, 0, 0) // EXIF and XMP flags set
        val body = ascii("WEBP") + chunk("VP8X", vp8x) + chunk("VP8 ", vp8) +
            chunk("EXIF", ascii("MM\u0000*GPS 37.7749 N")) + chunk("XMP ", ascii("<x:xmpmeta>2020-06-27</x:xmpmeta>"))
        return ascii("RIFF") + le32(body.size) + body
    }

    @Test
    fun `a WebP loses its EXIF and XMP chunks - and the flags that named them`() {
        val clean = MediaSanitizer.stripMetadata(webp(), "image/webp")

        assertFalse("GPS" in text(clean))
        assertFalse("xmpmeta" in text(clean))
        assertEquals(clean.size - 8, (clean[4].toInt() and 0xFF) or ((clean[5].toInt() and 0xFF) shl 8), "RIFF's size is wrong")
        assertEquals(0, clean[20].toInt() and 0x0C, "VP8X still says EXIF or XMP follow")
        val vp8At = text(clean).indexOf("VP8 ")
        assertContentEquals(vp8, clean.copyOfRange(vp8At + 8, vp8At + 8 + vp8.size), "the image was touched")
    }

    private val lzw = byteArrayOf(0x02, 0x02, 0x44, 0x01, 0x00) // minimum code size, one sub-block, terminator

    private fun gif(): ByteArray {
        val header = ascii("GIF89a") + byteArrayOf(1, 0, 1, 0, 0, 0, 0) // 1x1, no global colour table
        val comment = byteArrayOf(0x21, 0xFE.toByte(), 6) + ascii("secret") + byteArrayOf(0)
        val xmp = byteArrayOf(0x21, 0xFF.toByte(), 11) + ascii("XMP DataXMP") + byteArrayOf(9) + ascii("2020 here") + byteArrayOf(0)
        val image = byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0) + lzw
        return header + comment + xmp + image + byteArrayOf(0x3B)
    }

    @Test
    fun `a GIF loses its comments and its XMP - and keeps its image as it was`() {
        val clean = MediaSanitizer.stripMetadata(gif(), "image/gif")

        assertFalse("secret" in text(clean))
        assertFalse("XMP DataXMP" in text(clean))
        assertContentEquals(ascii("GIF89a") + byteArrayOf(1, 0, 1, 0, 0, 0, 0) + byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0) + lzw + byteArrayOf(0x3B), clean)
    }

    @Test
    fun `a picture is cleaned as what it is - whatever type it was given`() {
        val exif = ascii("Exif\u0000\u0000MM\u0000*GPS 37.7749 N")
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (exif.size + 2).toByte()) + exif +
            byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

        listOf("image/png", "application/octet-stream", "").forEach { said ->
            assertFalse("GPS" in text(MediaSanitizer.stripMetadata(jpeg, said)), "a JPEG called $said kept its Exif")
        }
        assertTrue("GPS" !in text(MediaSanitizer.stripMetadata(webp(), "image/jpeg")), "a WebP called a JPEG kept its EXIF")
    }
}
