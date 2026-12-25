package mobi.giza.compose.ui.extension

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.serialization.Serializable
import mobi.giza.compose.ui.composable.navigation.GizaNavigationSuite
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.GizaColorSchemes
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.ThemeContrast
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a host adds to the screens, drawn (docs/giza-library.md, Phase 5): its colours reach every
 * component through MaterialTheme, and its own top-level destination sits in the bar beside the
 * library's, is selected on its screen, and takes the signed-in key there.
 */
@OptIn(ExperimentalTestApi::class)
class GizaUiExtensionsJvmTest {

    @Serializable
    data class ListsRoute(val activeUserPublicKey: String)

    private val publicKey = "de1a1e64d1c4e0d6bd97b0e73d4dfd0e1ec1cdd1e6d8d0e2b9a7f3c5d0e1a2b3"

    private val lists = HostTopLevelDestination(
        key = "lists",
        icon = Icons.Default.List,
        label = { "Lists" },
        isCurrent = { it.hasRoute(ListsRoute::class) },
        route = { ListsRoute(it) },
        activeUserPublicKeyOf = { it.toRoute<ListsRoute>().activeUserPublicKey },
    )

    @Test
    fun `a host's scheme is what the components draw with`() = runDesktopComposeUiTest {
        // civil.ist's rebrand, in one line: the primary re-seeded, everything else the library's.
        val blue = Color(0xFF2563EB)
        val schemes = GizaColorSchemes.Default.copy(light = GizaColorSchemes.Default.light.copy(primary = blue))
        var drawn: Color? = null
        setContent {
            GizaTheme(darkTheme = false, contrast = ThemeContrast.Standard, dynamicColor = false, colorSchemes = schemes) {
                drawn = MaterialTheme.colorScheme.primary
            }
        }
        waitForIdle()
        assertEquals(blue, drawn)
    }

    @Test
    fun `a host's destination sits beside the library's and opens its screen`() =
        runDesktopComposeUiTest(1400, 900) {
            lateinit var controller: NavHostController
            setContent {
                controller = rememberNavController()
                GizaTheme {
                    GizaNavigationSuite(
                        navController = controller,
                        breakpoint = Breakpoint.Large,
                        activeUserPublicKey = publicKey,
                        activeProfileNostrEventId = null,
                        hostDestinations = listOf(lists),
                    ) {
                        NavHost(controller, startDestination = HomeRoute(publicKey)) {
                            composable<HomeRoute> { Text("home screen") }
                            // GizaUiExtensions.destinations, as GizaNavHost adds them.
                            composable<ListsRoute> { Text("lists for ${it.toRoute<ListsRoute>().activeUserPublicKey.take(6)}") }
                        }
                    }
                }
            }

            onNodeWithText("Messages").assertIsSelected()
            onNodeWithText("Lists").assertIsDisplayed().assertIsEnabled().assertIsNotSelected()

            // Navigated through the controller, as NavigationSuiteRenderJvmTest does: a click runs
            // popUpTo with saveState, which the desktop test harness's lifecycle refuses.
            runOnIdle { controller.navigate(ListsRoute(publicKey)) }
            waitForIdle()

            onNodeWithText("lists for de1a1e").assertIsDisplayed()
            onNodeWithText("Lists").assertIsSelected()
            onNodeWithText("Messages").assertIsNotSelected()
        }
}
