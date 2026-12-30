package mobi.giza.compose.ui.composable.nearby

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.setHostedContent
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** The nearby composer keeps what the person typed until it is a line (review of #223). */
@OptIn(ExperimentalTestApi::class)
class ComposerJvmTest {
    private val sends = ArrayList<Pair<String, (Boolean) -> Unit>>()

    private fun androidx.compose.ui.test.ComposeUiTest.composer() {
        setHostedContent {
            GizaTheme {
                Composer(hint = "Message", sendDescription = "Send", maxBytes = null) { text, done -> sends += text to done }
            }
        }
    }

    @Test
    fun `a send that did not become a line keeps the draft, and one that did clears it`() = runDesktopComposeUiTest(width = 400, height = 300) {
        composer()
        val field = onNode(hasSetTextAction())
        field.performTextInput("hello nearby")
        onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("hello nearby"), sends.map { it.first })

        // One at a time: while it is out, the button waits.
        onNodeWithContentDescription("Send").assertIsNotEnabled()

        // The outbox was full: nothing is lost.
        sends.single().second(false)
        waitForIdle()
        field.assertTextContains("hello nearby")

        onNodeWithContentDescription("Send").performClick()
        sends.last().second(true)
        waitForIdle()
        assertEquals("", field.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
    }

    @Test
    fun `what was typed while a send was out stays`() = runDesktopComposeUiTest(width = 400, height = 300) {
        composer()
        val field = onNode(hasSetTextAction())
        field.performTextInput("first")
        onNodeWithContentDescription("Send").performClick()
        field.performTextInput(" and more")
        sends.single().second(true)
        waitForIdle()
        field.assertTextContains("first and more")
    }
}
