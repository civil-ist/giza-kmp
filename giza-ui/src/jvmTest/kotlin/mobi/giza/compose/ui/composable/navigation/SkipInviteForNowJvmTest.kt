package mobi.giza.compose.ui.composable.navigation

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.navigation.routes.SocialPreconditionRoute
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * *Skip for now* puts Home in the invite screen's place (Curare's 8cb749f2). Home is a top-level
 * destination; pushed on top, back from it returned to the invite screen.
 *
 * Driven through the controller, as [NavigationSuiteRenderJvmTest] explains: a click that
 * navigates trips navigation-compose's main-thread assertion under this harness.
 */
@OptIn(ExperimentalTestApi::class)
class SkipInviteForNowJvmTest {

    private val publicKey = "de1a1e64d1c4e0d6bd97b0e73d4dfd0e1ec1cdd1e6d8d0e2b9a7f3c5d0e1a2b3"

    @Test
    fun `skip for now leaves nothing under Home to go back to`() = runDesktopComposeUiTest {
        lateinit var controller: NavHostController
        setContent {
            controller = rememberNavController()
            NavHost(controller, startDestination = SocialPreconditionRoute(publicKey)) {
                composable<SocialPreconditionRoute> { Text("invite screen") }
                composable<HomeRoute> { Text("home screen") }
            }
        }
        onNodeWithText("invite screen").assertIsDisplayed()

        runOnIdle { controller.skipInviteForNow(publicKey) }
        waitForIdle()

        onNodeWithText("home screen").assertIsDisplayed()
        assertNull(controller.previousBackStackEntry, "back from Home would go somewhere")
        assertFalse(
            controller.currentBackStack.value.any { it.destination.hasRoute(SocialPreconditionRoute::class) },
            "the invite screen is still on the back stack",
        )
    }
}
