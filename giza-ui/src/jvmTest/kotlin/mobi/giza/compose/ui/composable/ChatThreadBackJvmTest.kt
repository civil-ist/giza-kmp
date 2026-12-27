package mobi.giza.compose.ui.composable

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Back from a thread returns to the room's messages (docs/thread-screen.md, Phase 3).
 *
 * Back is dispatched the way a platform does it, through the window's navigation event
 * dispatcher, so the room's handler has to win against the `NavHost`'s own, as it does on a
 * phone. Esc on the desktop reaches the same dispatcher from the window's `ComposeSceneMediator`,
 * which a test scene does not have, so it is checked by hand.
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadBackJvmTest {

    private val back = DirectNavigationEventInput()

    /** Registers [back] with the window's dispatcher, as a platform's own input is. */
    @Composable
    private fun WithBackInput(content: @Composable () -> Unit) {
        val dispatcher = checkNotNull(LocalNavigationEventDispatcherOwner.current).navigationEventDispatcher
        DisposableEffect(dispatcher) {
            dispatcher.addInput(back)
            onDispose { dispatcher.removeInput(back) }
        }
        content()
    }

    private fun ComposeUiTest.pressBack() {
        runOnIdle { back.backCompleted() }
        waitForIdle()
    }

    @Test
    fun `on a phone back closes the thread, and only the next back leaves the room`() = runDesktopComposeUiTest(400, 900) {
        lateinit var navController: NavHostController
        setContent {
            WithBackInput {
                navController = rememberNavController()
                NavHost(navController, startDestination = "home") {
                    composable("home") { Text("Home") }
                    composable("room") { ThreadFixture.Room(onNavigateBack = { navController.popBackStack() }) }
                }
            }
        }
        runOnIdle { navController.navigate("room") }
        openFixtureThread()

        pressBack()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
        assertFalse(threadIsOpen())
        assertEquals("room", runOnIdle { navController.currentDestination?.route })

        pressBack()

        waitUntil(timeoutMillis = 5_000) { runOnIdle { navController.currentDestination?.route } == "home" }
        onNodeWithText("Home").assertIsDisplayed()
    }

    @Test
    fun `back closes a thread beside the transcript, and the room stays`() = runDesktopComposeUiTest(1000, 900) {
        var leftTheRoom = false
        setContent { WithBackInput { ThreadFixture.Room(onNavigateBack = { leftTheRoom = true }) } }
        openFixtureThread()
        assertTrue(transcriptIsShown(), "a pushed room at expanded shows the thread beside it")

        pressBack()

        waitUntil(timeoutMillis = 5_000) { !threadIsOpen() }
        assertTrue(transcriptIsShown())
        assertFalse(leftTheRoom)
    }

    @Test
    fun `in the home screen's pane back returns to the room's transcript`() = runDesktopComposeUiTest(1000, 900) {
        setContent { WithBackInput { ThreadFixture.Room(onNavigateBack = null) } }
        openFixtureThread()
        assertFalse(transcriptIsShown(), "the pane is too narrow at expanded, so the thread takes it")

        pressBack()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
    }

    @Test
    fun `closing the thread finds the transcript where the reader left it`() = runDesktopComposeUiTest(400, 900) {
        setContent { WithBackInput { ThreadFixture.Room(onNavigateBack = {}, filler = 40) } }
        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
        // The root is forty messages back: scroll up to it and open its thread there.
        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(hasText("Later message", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1 reply", substring = true))
        onNode(hasText("1 reply", substring = true)).performClick()
        waitUntil(timeoutMillis = 5_000) { threadIsOpen() }

        pressBack()

        waitUntil(timeoutMillis = 5_000) { transcriptIsShown() }
        onNode(hasText("1 reply", substring = true)).assertIsDisplayed()
    }
}
