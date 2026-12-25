package mobi.giza.compose.ui.composable.widgets

import androidx.compose.ui.test.ExperimentalTestApi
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
}
