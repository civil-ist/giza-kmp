package mobi.giza.compose.ui.composable.navigation

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable
import mobi.giza.compose.notifications.NotificationTaps
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A tapped notification opens once its identity is signed in -- on a pushed screen too -- and one
 * for another profile waits for that profile. A host's route is resolved by its key.
 */
@OptIn(ExperimentalTestApi::class)
class OpenNotificationTapsJvmTest {

    @Serializable
    data object GateRoute

    @Serializable
    data class PushedRoute(val activeUserPublicKey: String)

    @Serializable
    data class RoutinesRoute(val activeUserPublicKey: String)

    private val owner = "aa".repeat(32)
    private val other = "bb".repeat(32)

    private val routes: (String, String) -> Any? = { routeKey, publicKey ->
        if (routeKey == "goals/routines") RoutinesRoute(publicKey) else null
    }

    @AfterTest
    fun noTapLeftBehind() {
        NotificationTaps.pending.value?.let(NotificationTaps::consumed)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.graph(start: Any): () -> NavHostController {
        lateinit var controller: NavHostController
        setContent {
            controller = rememberNavController()
            OpenNotificationTaps(controller, routes)
            NavHost(controller, startDestination = start) {
                composable<GateRoute> { Text("gate") }
                composable<HomeRoute> { Text("home for ${it.toRoute<HomeRoute>().activeUserPublicKey.take(2)}") }
                composable<PushedRoute> { Text("pushed") }
                composable<RoutinesRoute> { Text("routines for ${it.toRoute<RoutinesRoute>().activeUserPublicKey.take(2)}") }
            }
        }
        return { controller }
    }

    @Test
    fun `a reminder tapped while a pushed screen shows opens over it`() = runDesktopComposeUiTest {
        val controller = graph(HomeRoute(owner))
        runOnIdle { controller().navigate(PushedRoute(owner)) }
        onNodeWithText("pushed").assertIsDisplayed()

        runOnIdle { NotificationTaps.openedHostRoute(owner, "goals/routines") }
        waitForIdle()

        onNodeWithText("routines for aa").assertIsDisplayed()
        assertNull(NotificationTaps.pending.value)
        // Back returns to where the person was.
        runOnIdle { controller().popBackStack() }
        onNodeWithText("pushed").assertIsDisplayed()
    }

    @Test
    fun `a tap waits for sign-in, and for its own profile`() = runDesktopComposeUiTest {
        val controller = graph(GateRoute)
        runOnIdle { NotificationTaps.openedHostRoute(owner, "goals/routines") }
        waitForIdle()
        onNodeWithText("gate").assertIsDisplayed()
        assertNotNull(NotificationTaps.pending.value)

        runOnIdle { controller().navigate(HomeRoute(other)) { popUpTo(0) } }
        waitForIdle()
        onNodeWithText("home for bb").assertIsDisplayed()
        assertNotNull(NotificationTaps.pending.value)

        runOnIdle { controller().navigate(HomeRoute(owner)) { popUpTo(0) } }
        waitForIdle()
        onNodeWithText("routines for aa").assertIsDisplayed()
        assertNull(NotificationTaps.pending.value)
    }

    @Test
    fun `a route key the host no longer knows is set aside and opens nothing`() = runDesktopComposeUiTest {
        val controller = graph(HomeRoute(owner))
        runOnIdle { NotificationTaps.openedHostRoute(owner, "goals/retired") }
        waitForIdle()
        onNodeWithText("home for aa").assertIsDisplayed()
        assertNull(NotificationTaps.pending.value)
        assertNull(runOnIdle { controller().previousBackStackEntry })
    }
}
