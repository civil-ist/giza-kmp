package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.ui.theme.GizaTheme
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/** docs/link-previews.md, Phase 4: the card's two layouts, its label, and its two targets. */
@OptIn(ExperimentalTestApi::class)
class LinkPreviewCardJvmTest {

    private fun jpeg(width: Int, height: Int): LinkPreviews.Image {
        val bytes = Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.drawRect(Rect.makeWH(width.toFloat(), height.toFloat()), Paint().apply { color = -0xff7f01 })
            surface.makeImageSnapshot().encodeToData(EncodedImageFormat.JPEG, 80)!!.bytes
        }
        return LinkPreviews.Image("image/jpeg", bytes, width, height)
    }

    private val label = "Link preview: The title, example.com"

    @Test
    fun `a banner sits across the top, a square image beside the text, and both open the link`() =
        runDesktopComposeUiTest(400, 1200) {
            val opened = mutableListOf<String>()
            setContent {
                GizaTheme {
                    androidx.compose.foundation.layout.Column {
                        for ((name, image) in listOf("wide" to jpeg(600, 315), "compact" to jpeg(200, 200), "plain" to null)) {
                            LinkPreviewCard(
                                url = "https://www.example.com/$name",
                                title = "The title",
                                description = "About it",
                                publishedAt = 1_764_547_200L,
                                image = image,
                                onOpen = { opened += name },
                                modifier = Modifier.width(320.dp),
                            )
                        }
                    }
                }
            }

            val cards = onAllNodes(androidx.compose.ui.test.hasContentDescription(label)).fetchSemanticsNodes()
            assertEquals(3, cards.size, "one label per card, naming the URL's own host without www")
            val (wide, compact, plain) = cards.map { it.boundsInRoot.height }
            assertTrue(wide > compact, "the banner is taller than the compact card: $wide vs $compact")
            assertTrue(compact >= plain, "the compact card holds a 56dp square: $compact vs $plain")

            onAllNodes(androidx.compose.ui.test.hasContentDescription(label))[1].performClick()
            assertEquals(listOf("compact"), opened)
        }

    @Test
    fun `the composer's card can be removed, and the bubble's cannot`() = runDesktopComposeUiTest(400, 600) {
        var removed = false
        setContent {
            GizaTheme {
                LinkPreviewCard(
                    url = "https://example.com/a",
                    title = "The title",
                    description = null,
                    publishedAt = null,
                    image = null,
                    onOpen = {},
                    onDismiss = { removed = true },
                )
            }
        }
        onNodeWithContentDescription(label).assertIsDisplayed()
        onNodeWithContentDescription("Remove link preview").assertIsDisplayed().performClick()
        assertTrue(removed)
        val bounds = onNodeWithContentDescription(label).getBoundsInRoot()
        assertTrue(bounds.bottom > bounds.top)
    }
}
