package mobi.giza.compose.ui.composable

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.theme.Breakpoint
import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * A half-written reply in a thread survives the thread moving between its own screen and
 * the pane beside the transcript, as a resize across the threshold moves it (docs/thread-screen.md, D4).
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadDraftJvmTest {

    @Test
    fun `a draft survives a resize into the pane and back`() = runDesktopComposeUiTest(1000, 900) {
        var breakpoint by mutableStateOf(Breakpoint.Compact)
        setContent { ThreadFixture.Room(onNavigateBack = {}, breakpoint = breakpoint) }

        openFixtureThread()
        assertFalse(transcriptIsShown(), "compact: the thread is a screen of its own")
        onNode(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).performTextInput("half a reply")

        runOnIdle { breakpoint = Breakpoint.Expanded }
        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() && oneThreadComposer() }
        onNode(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).assertTextContains("half a reply")

        runOnIdle { breakpoint = Breakpoint.Compact }
        waitUntil(timeoutMillis = 5_000) { !transcriptIsShown() && oneThreadComposer() }
        onNode(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).assertTextContains("half a reply")
    }

    /** Past the transition, where both the screen and the pane are briefly composed. */
    private fun androidx.compose.ui.test.ComposeUiTest.oneThreadComposer(): Boolean =
        onAllNodes(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).fetchSemanticsNodes().size == 1
}
