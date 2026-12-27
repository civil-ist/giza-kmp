package mobi.giza.compose.ui.composable

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A thread is a screen of its own where it cannot sit beside the transcript
 * (docs/thread-screen.md, Phase 2), and a pane beside it where it can.
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadScreenJvmTest {

    @Test
    fun `on a phone the thread is a screen with its own bar and one way back`() = runDesktopComposeUiTest(400, 900) {
        var leftTheRoom = false
        setContent { ThreadFixture.Room(onNavigateBack = { leftTheRoom = true }) }

        openFixtureThread()

        onNodeWithText("Thread").assertIsDisplayed()
        // In the bar, and again over the replies.
        onAllNodesWithText("1 reply").onFirst().assertIsDisplayed()
        assertFalse(transcriptIsShown(), "the thread takes the transcript's place")
        // The room's own bar is gone with it: one back button, and it is the thread's.
        onAllNodesWithContentDescription("Back").assertCountEquals(1)

        onNodeWithContentDescription("Back").performClick()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
        assertFalse(threadIsOpen())
        assertFalse(leftTheRoom, "the thread's back closes the thread, not the room")
    }

    @Test
    fun `a wide window keeps the thread beside the transcript`() = runDesktopComposeUiTest(1000, 900) {
        setContent { ThreadFixture.Room(onNavigateBack = {}) }

        openFixtureThread()

        assertTrue(transcriptIsShown(), "the transcript stays beside the thread")
        onNodeWithContentDescription("Close thread").assertIsDisplayed()
        // The room's back button, for the pushed room; the pane closes with its X.
        onAllNodesWithContentDescription("Back").assertCountEquals(1)

        onNodeWithContentDescription("Close thread").performClick()

        waitUntil(timeoutMillis = 5_000) { !threadIsOpen() }
        assertTrue(transcriptIsShown())
    }

    @Test
    fun `the home screen's pane is too narrow at expanded, so the thread takes it`() = runDesktopComposeUiTest(1000, 900) {
        setContent { ThreadFixture.Room(onNavigateBack = null) }

        openFixtureThread()

        assertFalse(transcriptIsShown())
        onNodeWithContentDescription("Back").assertIsDisplayed().performClick()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
    }
}
