package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import mobi.giza.compose.network.RemoteMediaPolicy
import mobi.giza.compose.network.RemoteMediaPreferences
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class IdenticonPainterJvmTest {

    private fun renderToPixels(
        seed: String,
        backgroundColor: Color,
        sizePx: Int = 128,
        padding: Float = IdenticonPainter.DEFAULT_CIRCULAR_PADDING,
    ): IntArray {
        val bitmap = ImageBitmap(sizePx, sizePx)
        val painter = IdenticonPainter(
            seed = seed,
            backgroundColor = backgroundColor,
            padding = padding,
        )
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(bitmap),
            size = Size(sizePx.toFloat(), sizePx.toFloat()),
        ) {
            with(painter) {
                draw(size)
            }
        }
        return IntArray(sizePx * sizePx).also { bitmap.readPixels(it) }
    }

    @Test
    fun `painter renders deterministic distinct bitmaps on light and dark backgrounds`() {
        val pubkeyA = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        val pubkeyB = "82341f882b6eabcd2ba7f1ef90aad961cf074af15b9ef44a09f9d2a8fbfbe6a2"
        val lightBg = Color.hsl(0f, 0f, 0.94f)
        val darkBg = Color.hsl(0f, 0f, 0.14f)

        val pixelsA1 = renderToPixels(pubkeyA, lightBg)
        val pixelsA2 = renderToPixels(pubkeyA, lightBg)
        val pixelsB = renderToPixels(pubkeyB, lightBg)
        val pixelsADark = renderToPixels(pubkeyA, darkBg)

        assertContentEquals(pixelsA1, pixelsA2)
        assertFalse(pixelsA1.contentEquals(pixelsB), "Different pubkeys should render distinct identicons")
        assertFalse(pixelsA1.contentEquals(pixelsADark), "Dark background palette should differ from light")
        assertTrue(pixelsA1.toSet().size > 2, "Rendered identicon should contain multiple colors")
        assertTrue(pixelsADark.toSet().size > 2, "Rendered dark identicon should contain multiple colors")
    }

    @Test
    fun `inverted circle and rectangle center shapes punch holes cleanly through Skia NonZero winding`() {
        val bg = Color.hsl(0f, 0f, 0.96f)
        val bgArgb = bg.toArgb()

        // hash[1] = 'a' (10) selects square-with-circular-cutout center shape;
        // hash[1] = '9' (9) selects square-with-rectangular-cutout center shape.
        // Choose padding = 0f at 128px so each cell is exactly 32px and center quadrants sit at [32..96].
        for (centerChar in listOf('a', '9')) {
            val hash = "0${centerChar}000000123" + "0".repeat(53)
            val pixels = renderToPixels(hash, bg, sizePx = 128, padding = 0f)

            // Center of quadrant (1,1) is at (32 + 16, 32 + 16) = (48, 48).
            // With inverted inner cutout, the interior of quadrant (1,1) must reveal background,
            // while the outer rim at (33, 33) must be filled with the center layer color.
            val rimPixel = pixels[33 * 128 + 33]
            val holeCenterPixel = pixels[48 * 128 + 48]

            assertFalse(rimPixel == bgArgb, "Expected solid rim at (33,33) for center='$centerChar'")
            assertEquals(bgArgb, holeCenterPixel, "Expected cutout hole at (48,48) for center='$centerChar'")
        }
    }

    @Test
    fun `resolveProfilePictureUrl loads safe HTTPS avatars by default and respects opt-out`() {
        val defaultPrefs = RemoteMediaPreferences()
        assertTrue(defaultPrefs.autoLoadProfileAvatars)
        assertEquals(
            "https://cdn.example.com/avatar.png",
            resolveProfilePictureUrl(" https://cdn.example.com/avatar.png ", defaultPrefs),
        )
        assertNull(resolveProfilePictureUrl(null, defaultPrefs))
        assertNull(resolveProfilePictureUrl("", defaultPrefs))
        assertNull(resolveProfilePictureUrl("http://insecure.example.com/a.png", defaultPrefs))
        assertNull(resolveProfilePictureUrl("https://127.0.0.1/a.png", defaultPrefs))

        val optedOut = defaultPrefs.copy(autoLoadProfileAvatars = false)
        assertNull(resolveProfilePictureUrl("https://cdn.example.com/avatar.png", optedOut))
    }

    @Test
    fun `ProfileAvatar renders identicon fallback across light and dark themes with avatars enabled by default`() =
        runDesktopComposeUiTest(300, 300) {
            val pubkey = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
            RemoteMediaPolicy.resetPreferences()
            try {
                assertTrue(RemoteMediaPolicy.preferences.value.autoLoadProfileAvatars)

                setContent {
                    GizaTheme(darkTheme = false) {
                        ProfileAvatar(
                            publicKey = pubkey,
                            picture = "https://example.com/avatar.png",
                            name = "Alice",
                        )
                    }
                }
                onNodeWithContentDescription("Profile picture for Alice").assertIsDisplayed()

                setContent {
                    GizaTheme(darkTheme = true) {
                        ProfileAvatar(
                            publicKey = pubkey,
                            picture = null,
                            name = null,
                        )
                    }
                }
                onNodeWithContentDescription("Profile picture for $pubkey").assertIsDisplayed()
            } finally {
                RemoteMediaPolicy.resetPreferences()
            }
        }
}
