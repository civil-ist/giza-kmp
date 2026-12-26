package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The preview decoder against the reference. Each hash and what it decodes to were made by Evan
 * Wallace's thumbhash 0.1.1 (`rgbaToThumbHash`, then `thumbHashToRGBA`) from three synthetic
 * images: a landscape, a portrait with alpha, and a square. The decoded pixels are pinned by their
 * SHA-256, and a few by value so a mismatch says where.
 */
class ThumbHashTest {

    private class Vector(val hash: String, val width: Int, val height: Int, val sha256: String, val pixels: Map<Pair<Int, Int>, List<Int>>)

    private val vectors = listOf(
        Vector(
            "HwgKPJpwd4dweId3iHeBgAj4hw==", 32, 18, "6d47ceed1c331193a52ad95456c5ae545a7a7fcba3c6ec4c41b2b864b313d915",
            mapOf((0 to 0) to listOf(15, 2, 122, 255), (31 to 17) to listOf(247, 234, 90, 255), (16 to 9) to listOf(124, 142, 129, 255)),
        ),
        Vector(
            "nceFGw4ogGGGd3eAUAf4es5wiHiIeHg=", 19, 32, "4233c69ec20aadcc27d6ea6f21ee145593abeba443048d4ee9815888ef590b77",
            mapOf((0 to 0) to listOf(48, 52, 133, 182), (18 to 31) to listOf(160, 165, 124, 179), (9 to 16) to listOf(95, 126, 121, 85)),
        ),
        Vector(
            "HwgKPxqAh4dwh3eHiHiId4h3BweIcI8I", 32, 32, "d9ac32efd4d3a1f1f662207abce1d60a6df347da1103da19ab2150cbd9ce913c",
            mapOf((0 to 0) to listOf(19, 7, 146, 255), (31 to 31) to listOf(254, 241, 97, 255), (16 to 16) to listOf(131, 127, 118, 255)),
        ),
    )

    private fun ThumbHash.Image.pixel(x: Int, y: Int): List<Int> {
        val i = (y * width + x) * 4
        return (0 until 4).map { rgba[i + it].toInt() and 0xFF }
    }

    @Test
    fun `each hash decodes to what the reference draws`() {
        vectors.forEach { vector ->
            val image = assertNotNull(ThumbHash.decode(vector.hash), vector.hash)
            assertEquals(vector.width to vector.height, image.width to image.height, vector.hash)
            vector.pixels.forEach { (at, expected) -> assertEquals(expected, image.pixel(at.first, at.second), "${vector.hash} at $at") }
            assertEquals(vector.sha256, sha256(image.rgba).toHexKey(), vector.hash)
        }
    }

    @Test
    fun `the same hash reads unpadded - and as hex`() {
        val vector = vectors[1]
        val bytes = Base64.decode(vector.hash)
        listOf(vector.hash.trimEnd('='), bytes.toHexKey()).forEach { text ->
            assertEquals(vector.sha256, sha256(assertNotNull(ThumbHash.decode(text), text).rgba).toHexKey(), text)
        }
    }

    /** Found in review: hex whose length is a multiple of four is valid base64 too, and was read as that. */
    @Test
    fun `hex that is also valid base64 reads as hex`() {
        vectors.forEach { vector ->
            val hex = Base64.decode(vector.hash).toHexKey()
            listOf(hex, hex.uppercase()).forEach { text ->
                assertEquals(vector.sha256, sha256(assertNotNull(ThumbHash.decode(text), text).rgba).toHexKey(), text)
            }
        }
    }

    @Test
    fun `the aspect ratio is the hash's`() {
        assertEquals(1.75f, ThumbHash.approximateAspectRatio(Base64.decode(vectors[0].hash)))
        assertEquals(0.6f, ThumbHash.approximateAspectRatio(Base64.decode(vectors[1].hash)))
        assertEquals(1f, ThumbHash.approximateAspectRatio(Base64.decode(vectors[2].hash)))
    }

    @Test
    fun `what is not a hash draws nothing`() {
        listOf("", "   ", "!!!!", "AAAA", "x".repeat(200)).forEach { assertNull(ThumbHash.decode(it), it) }
        // A header promising more coefficients than it carries.
        assertNull(ThumbHash.toRgba(Base64.decode(vectors[0].hash).copyOf(8)))
    }

    /** Found in review: a layout nibble of 0 made a ratio of 0 or infinity, and a bitmap of no pixels. */
    @Test
    fun `a header that says a side of nothing draws nothing`() {
        assertNull(ThumbHash.toRgba(ByteArray(25)), "portrait with no width")
        assertNull(ThumbHash.toRgba(ByteArray(25).also { it[4] = 0x80.toByte() }), "landscape with no height")
        assertNull(ThumbHash.decode(Base64.encode(ByteArray(25))))
    }

    // --- The encoder ----------------------------------------------------------------------

    /**
     * The images the encoder vectors were made from, built the way the reference's generator
     * built them, with integer arithmetic only so both sides have the same pixels.
     */
    private fun pattern(w: Int, h: Int, alpha: Boolean) = ByteArray(w * h * 4).also { rgba ->
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            rgba[i] = (if (w == 1) 0 else x * 255 / (w - 1)).toByte()
            rgba[i + 1] = (if (h == 1) 0 else y * 255 / (h - 1)).toByte()
            rgba[i + 2] = ((x * 7 + y * 13) % 256).toByte()
            rgba[i + 3] = (if (alpha) (x * 3 + y * 5) % 256 else 255).toByte()
        }
    }

    /** `rgbaToThumbHash` of thumbhash 0.1.1 on [pattern]'s images. */
    private val encoded = listOf(
        Triple(100 to 60, false, "3wcKPJpwd4dweHh3d3eAgAj4dw=="),
        Triple(50 to 90, true, "IPiFGw4YcYComXeAcAf4d2Z3VohqNRA="),
        Triple(64 to 64, false, "3wcKPxpwhndweId3d3iHd3d3BwiIgI8H"),
        Triple(1 to 1, false, "AAgCBwAAAAAAAAAAAAAAAAAAAAAAAAAA"),
    )

    @Test
    fun `each image encodes to the reference's hash`() {
        encoded.forEach { (size, alpha, expected) ->
            val (w, h) = size
            assertEquals(expected, ThumbHash.toText(ThumbHash.encode(w, h, pattern(w, h, alpha))), "${w}x$h alpha=$alpha")
        }
    }

    @Test
    fun `what it encodes decodes again - the same shape`() {
        val hash = ThumbHash.encode(100, 60, pattern(100, 60, alpha = false))
        val image = assertNotNull(ThumbHash.decode(ThumbHash.toText(hash)))
        assertEquals(32 to 18, image.width to image.height)
    }

    @Test
    fun `an image too large to encode - or the wrong number of bytes - is refused`() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { ThumbHash.encode(101, 10, ByteArray(101 * 10 * 4)) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { ThumbHash.encode(10, 10, ByteArray(10)) }
    }
}
