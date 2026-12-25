package mobi.giza.compose.nostr.media

import mobi.giza.compose.ui.platform.ImageHintsOf
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import androidx.compose.ui.graphics.toPixelMap
import org.jetbrains.compose.resources.decodeToImageBitmap

/**
 * A phone stores a portrait photo sideways and says in its Exif which way up it goes. Stripping the
 * Exif used to take that with it. docs/p2p-media-webtorrent.md, Phase 5's sanitizer.
 */
class PhotoOrientationJvmTest {

    /** A [w] by [h] JPEG, as ImageIO writes one: SOI, a JFIF APP0, then the image. */
    private fun jpeg(w: Int, h: Int): ByteArray {
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        // Three quadrants of colour and one black, so every turn and mirror looks different.
        for (y in 0 until h) for (x in 0 until w) {
            val left = x < w / 2
            val top = y < h / 2
            image.setRGB(x, y, when { left && top -> 0xFF0000; !left && top -> 0x00FF00; left -> 0x0000FF; else -> 0x000000 })
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    /** A little-endian Exif APP1 with a camera make, which must go, and [orientation], which must stay. */
    private fun exif(orientation: Int): ByteArray {
        val make = "PhoneCo\u0000".encodeToByteArray()
        val tiff = mutableListOf<Int>()
        fun u16(v: Int) { tiff += v and 0xFF; tiff += (v shr 8) and 0xFF }
        fun u32(v: Int) { u16(v and 0xFFFF); u16(v ushr 16) }
        tiff += listOf(0x49, 0x49); u16(42); u32(8)
        u16(2)
        u16(0x010F); u16(2); u32(make.size); u32(8 + 2 + 2 * 12 + 4) // Make, ASCII, at the end
        u16(0x0112); u16(3); u32(1); u16(orientation); u16(0) // Orientation
        u32(0)
        val payload = "Exif\u0000\u0000".encodeToByteArray() + ByteArray(tiff.size) { tiff[it].toByte() } + make
        val length = payload.size + 2
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
    }

    /** [jpeg] with [segment] put straight after its SOI. */
    private fun withSegment(jpeg: ByteArray, segment: ByteArray) = jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)

    @Test
    fun `stripping keeps the orientation and drops everything else Exif said`() {
        val photo = withSegment(jpeg(40, 20), exif(6))
        assertEquals(6, MediaSanitizer.jpegOrientation(photo))

        val clean = MediaSanitizer.stripMetadata(photo, "image/jpeg")

        assertEquals(6, MediaSanitizer.jpegOrientation(clean), "the photo lost which way up it goes")
        assertFalse(clean.decodeToString(throwOnInvalidSequence = false).contains("PhoneCo"), "the camera's make survived")
    }

    @Test
    fun `an upright photo, or one with no Exif, gets none`() {
        val upright = MediaSanitizer.stripMetadata(withSegment(jpeg(40, 20), exif(1)), "image/jpeg")
        assertEquals(1, MediaSanitizer.jpegOrientation(upright))
        assertFalse(upright.decodeToString(throwOnInvalidSequence = false).contains("Exif"), "an Exif was written for nothing")

        val plain = jpeg(40, 20)
        assertEquals(1, MediaSanitizer.jpegOrientation(plain))
        assertTrue(MediaSanitizer.stripMetadata(plain, "image/jpeg").contentEquals(plain))
    }

    @Test
    fun `the photo still decodes, and on desktop the decoder turns it upright`() {
        val clean = MediaSanitizer.stripMetadata(withSegment(jpeg(40, 20), exif(6)), "image/jpeg")
        val decoded = clean.decodeToImageBitmap()
        assertEquals(20 to 40, decoded.width to decoded.height)
    }

    /** The colour a pixel is nearest to, of the four the test image is made of. */
    private fun nearest(r: Int, g: Int, b: Int) = listOf("red" to Triple(255, 0, 0), "green" to Triple(0, 255, 0), "blue" to Triple(0, 0, 255), "black" to Triple(0, 0, 0))
        .minBy { (_, c) -> (r - c.first) * (r - c.first) + (g - c.second) * (g - c.second) + (b - c.third) * (b - c.third) }.first

    /** The four quadrant colours of an RGBA image, read at their centres: top left, top right, bottom left, bottom right. */
    private fun quadrants(width: Int, height: Int, pixel: (Int, Int) -> Triple<Int, Int, Int>) =
        listOf(width / 4 to height / 4, 3 * width / 4 to height / 4, width / 4 to 3 * height / 4, 3 * width / 4 to 3 * height / 4)
            .map { (x, y) -> pixel(x, y).let { (r, g, b) -> nearest(r, g, b) } }

    @Test
    fun `each of Exif's eight orientations turns the pixels as Skia turns the photo`() {
        val stored = jpeg(40, 20)
        val raw = ImageIO.read(stored.inputStream())
        val rgba = ByteArray(40 * 20 * 4).also { out ->
            for (y in 0 until 20) for (x in 0 until 40) {
                val p = raw.getRGB(x, y)
                out[(y * 40 + x) * 4] = (p shr 16).toByte(); out[(y * 40 + x) * 4 + 1] = (p shr 8).toByte()
                out[(y * 40 + x) * 4 + 2] = p.toByte(); out[(y * 40 + x) * 4 + 3] = 0xFF.toByte()
            }
        }
        (1..8).forEach { orientation ->
            val ours = Orientation.apply(rgba, 40, 20, orientation)
            val skia = withSegment(stored, exif(orientation)).decodeToImageBitmap().toPixelMap()
            assertEquals(skia.width to skia.height, ours.width to ours.height, "orientation $orientation")
            val oursQuadrants = quadrants(ours.width, ours.height) { x, y ->
                val i = (y * ours.width + x) * 4
                Triple(ours.rgba[i].toInt() and 0xFF, ours.rgba[i + 1].toInt() and 0xFF, ours.rgba[i + 2].toInt() and 0xFF)
            }
            val skiaQuadrants = quadrants(skia.width, skia.height) { x, y ->
                skia[x, y].let { Triple((it.red * 255).toInt(), (it.green * 255).toInt(), (it.blue * 255).toInt()) }
            }
            assertEquals(skiaQuadrants, oursQuadrants, "orientation $orientation")
        }
    }

    @Test
    fun `a sideways photo's size and preview are of it standing up`() {
        val stored = jpeg(40, 20)
        // As Android's decoder hands it over: as stored, with the turn still to make.
        val hints = ImageHintsOf.hintsOf(stored.decodeToImageBitmap(), orientation = 6)!!

        assertEquals("20x40", hints.dim)
        val preview = ThumbHash.decode(hints.thumbhash)!!
        assertTrue(preview.height > preview.width, "the preview is still lying down: ${preview.width}x${preview.height}")
    }
}
