package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import mobi.giza.compose.nostr.media.ThumbHash

/** The preview a bubble draws while an image is fetched (docs/p2p-media-webtorrent.md, D13). */
class ThumbHashPreviewJvmTest {

    @Test
    fun `the bitmap holds the decoded pixels, one point each`() {
        // An opaque landscape from the reference vectors in ThumbHashTest.
        val image = assertNotNull(ThumbHash.decode("HwgKPJpwd4dweId3iHeBgAj4hw=="))
        val pixels = image.toImageBitmap().toPixelMap()

        assertEquals(32 to 18, pixels.width to pixels.height)
        listOf(0 to 0, 31 to 17, 16 to 9, 5 to 12).forEach { (x, y) ->
            val i = (y * image.width + x) * 4
            val expected = (0 until 3).map { image.rgba[i + it].toInt() and 0xFF }
            val drawn = pixels[x, y].let { listOf(it.red, it.green, it.blue).map { channel -> Math.round(channel * 255) } }
            assertEquals(expected, drawn, "at $x, $y")
        }
    }

    @Test
    fun `dim gives the shape when it is one`() {
        assertEquals(2f, aspectRatioOf("1920x960"))
        assertEquals(0.5f, aspectRatioOf(" 600 x1200 "))
        listOf(null, "", "1920", "0x10", "10x0", "-5x10", "axb", "1x1000").forEach { assertNull(aspectRatioOf(it), it) }
    }
}
