package mobi.giza.compose.ui.composable.widgets

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.compose_multiplatform
import org.jetbrains.compose.resources.painterResource
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The in-app logo -- `compose-multiplatform.xml`, drawn in the middle of every QR code and as
 * the desktop window's icon -- is the sphinx from docs/brand/giza-sphinx.svg on black.
 *
 * The drawable is generated (docs/scripts/app-icons.py), and nothing else would notice it
 * going wrong: a QR code with the wrong mark in it still scans. So this samples it where the
 * master is unambiguous -- each point sits in the middle of an 11 px patch of one colour in
 * ImageMagick's 256 px render of the master -- and asks for the master's colour back:
 *
 *  - sand in the face and in the disc, which a dropped or recoloured mark changes;
 *  - black in a cutout inside the disc (the band between the left lappet's stripes), which a
 *    master whose cutouts filled in changes. Today's master has no nested sub-paths, so its
 *    fill rule does not matter; a redraw that nests them would, and this is where it shows;
 *  - black in the corner, which a dropped background changes.
 *
 * The test density is 1, so 256.dp is 256 pixels and the points are the render's own.
 * See docs/giza-app-icon.md, Phase 2.
 */
@OptIn(ExperimentalTestApi::class)
class AppLogoDrawableJvmTest {

    // The brand's own two colours, which the drawable is checked against.
    private val sand = Color(0xFFD2AB5E)
    private val black = Color(0xFF000000)

    private val expected = listOf(
        Triple("the face", Point(128, 140), sand),
        Triple("the disc", Point(62, 62), sand),
        Triple("a cutout inside the disc", Point(61, 146), black),
        Triple("the corner", Point(10, 10), black),
    )

    @Test
    fun `the logo is the sphinx on black`() = runDesktopComposeUiTest(width = 256, height = 256) {
        setContent {
            Image(
                painter = painterResource(Res.drawable.compose_multiplatform),
                contentDescription = null,
                modifier = Modifier.size(256.dp).testTag(Logo),
            )
        }

        // A resource painter is empty until the file has been read, which happens off the
        // composition. Wait for the background to arrive rather than for idleness.
        waitUntil(timeoutMillis = 10_000) {
            onNodeWithTag(Logo).captureToImage().toPixelMap()[10, 10].alpha > 0.99f
        }

        val pixels = onNodeWithTag(Logo).captureToImage().toPixelMap()
        expected.forEach { (where, at, colour) ->
            val seen = pixels[at.x, at.y]
            assertTrue(seen.near(colour), "$where at (${at.x}, ${at.y}): expected $colour, saw $seen")
        }
    }

    private data class Point(val x: Int, val y: Int)

    /** Within two 8-bit steps per channel, for antialiasing and colour-space rounding. */
    private fun Color.near(other: Color) =
        abs(red - other.red) < 2.5f / 255 &&
            abs(green - other.green) < 2.5f / 255 &&
            abs(blue - other.blue) < 2.5f / 255

    private companion object {
        const val Logo = "logo"
    }
}
