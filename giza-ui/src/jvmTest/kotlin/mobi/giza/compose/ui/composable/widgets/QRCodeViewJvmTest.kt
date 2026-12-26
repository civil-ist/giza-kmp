package mobi.giza.compose.ui.composable.widgets

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.ExperimentalTestApi
import mobi.giza.compose.ui.extension.HostQrLogo
import mobi.giza.compose.ui.extension.LocalQrLogo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class QRCodeViewJvmTest {
    @Test
    fun `pairing secrets stay out of accessibility descriptions`() = runDesktopComposeUiTest(400, 400) {
        val uri = "nostrconnect://public-key?relay=wss%3A%2F%2Frelay.example&secret=pairing-secret"

        setContent { QRCodeView(data = uri, showLogo = false) }

        onNodeWithContentDescription("QR code").assertIsDisplayed()
        onNodeWithContentDescription(uri).assertDoesNotExist()
        onNodeWithContentDescription("pairing-secret", substring = true).assertDoesNotExist()
    }

    @Test
    fun `ordinary QR descriptions are preserved`() = runDesktopComposeUiTest(400, 400) {
        val npub = "npub1example"

        setContent { QRCodeView(data = npub, showLogo = false) }

        onNodeWithContentDescription(npub).assertIsDisplayed()
    }

    /**
     * The mark in the middle comes from the host (Phase 7: civil.ist's codes drew Giza's mark, because
     * the library had no way to be handed another).
     */
    @Test
    fun `a host's logo is the one drawn`() = runDesktopComposeUiTest(400, 400) {
        val mark = RecordingPainter()

        setContent {
            CompositionLocalProvider(LocalQrLogo provides HostQrLogo(painter = { mark }, background = { Color.Red })) {
                QRCodeView(data = "npub1example")
            }
        }
        waitForIdle()

        kotlin.test.assertTrue(mark.drawn, "the host's mark should be drawn in the code")
    }

    @Test
    fun `asking for no logo draws none, even with a host's`() = runDesktopComposeUiTest(400, 400) {
        val mark = RecordingPainter()

        setContent {
            CompositionLocalProvider(LocalQrLogo provides HostQrLogo(painter = { mark })) {
                QRCodeView(data = "npub1example", showLogo = false)
            }
        }
        waitForIdle()

        kotlin.test.assertFalse(mark.drawn)
    }

    @Test
    fun `a host that wants no mark gets a plain code`() = runDesktopComposeUiTest(400, 400) {
        setContent {
            CompositionLocalProvider(LocalQrLogo provides null) {
                QRCodeView(data = "npub1example")
            }
        }

        onNodeWithContentDescription("npub1example").assertIsDisplayed()
    }

    private class RecordingPainter : Painter() {
        var drawn = false
            private set

        override val intrinsicSize: Size = Size(10f, 10f)

        override fun DrawScope.onDraw() {
            drawn = true
        }
    }
}
