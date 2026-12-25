package mobi.giza.compose.nostr.media

import mobi.giza.compose.ui.platform.ImageHintsOf
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** A picture's size and preview, made from its bytes as they are sent (docs/p2p-media-webtorrent.md, D13). */
class ImageHintsJvmTest {

    /** A [w] by [h] PNG: red across, blue down, so its preview has a shape and colours to check. */
    private fun png(w: Int, h: Int): ByteArray {
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until h) for (x in 0 until w) {
            image.setRGB(x, y, (0xFF shl 24) or ((x * 255 / (w - 1)) shl 16) or (64 shl 8) or (y * 255 / (h - 1)))
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun `a picture gives its size, and a preview of its shape and colours`() = runBlocking {
        val hints = assertNotNull(ImageHintsOf.of(png(400, 240), "image/png"))

        assertEquals("400x240", hints.dim)
        val preview = assertNotNull(ThumbHash.decode(hints.thumbhash))
        assertEquals(32 to 18, preview.width to preview.height, "the preview lost the picture's shape")
        fun pixel(x: Int, y: Int) = (0 until 3).map { preview.rgba[(y * preview.width + x) * 4 + it].toInt() and 0xFF }
        val topLeft = pixel(1, 1)
        val bottomRight = pixel(30, 16)
        assertTrue(topLeft[0] < bottomRight[0], "red should grow across: $topLeft, $bottomRight")
        assertTrue(topLeft[2] < bottomRight[2], "blue should grow down: $topLeft, $bottomRight")
    }

    @Test
    fun `a small picture is hashed as it is`() = runBlocking {
        assertEquals("60x90", assertNotNull(ImageHintsOf.of(png(60, 90), "image/png")).dim)
    }

    @Test
    fun `what is not a picture gives none`() = runBlocking {
        assertNull(ImageHintsOf.of(png(10, 10), "application/octet-stream"), "not said to be a picture")
        assertNull(ImageHintsOf.of(ByteArray(100) { it.toByte() }, "image/png"), "said to be one, and is not")
    }
}
