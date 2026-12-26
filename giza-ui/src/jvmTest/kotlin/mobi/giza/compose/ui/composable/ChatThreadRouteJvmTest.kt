package mobi.giza.compose.ui.composable

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse

/** A route can open a room at a thread (docs/thread-screen.md, Phase 4). */
@OptIn(ExperimentalTestApi::class)
class ChatThreadRouteJvmTest {

    @Test
    fun `a route that names a thread opens on it, and back shows the room`() = runDesktopComposeUiTest(400, 900) {
        var leftTheRoom = false
        setContent {
            ThreadFixture.Room(onNavigateBack = { leftTheRoom = true }, threadRootEventId = ThreadFixture.ROOT_ID)
        }

        waitUntil(timeoutMillis = 5_000) { threadIsOpen() }
        assertFalse(transcriptIsShown())

        onNodeWithContentDescription("Back").performClick()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
        assertFalse(threadIsOpen(), "the route's thread opens once, not again on the way back")
        assertFalse(leftTheRoom)
    }

    @Test
    fun `a thread that is not here leaves the room showing and says so`() = runDesktopComposeUiTest(400, 900) {
        setContent {
            ThreadFixture.Room(onNavigateBack = {}, threadRootEventId = "9".repeat(64))
        }

        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(hasText("That thread isn't here")).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(threadIsOpen())
        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
    }

}
