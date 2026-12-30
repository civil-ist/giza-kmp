package mobi.giza.compose.ui.extension

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.List
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.Serializable
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalNostrEvent
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.ActiveProfileScreen
import mobi.giza.compose.ui.composable.navigation.GizaNavigationSuite
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.GizaColorSchemes
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.ThemeContrast
import mobi.giza.compose.ui.view.state.ActiveProfileUIState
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

    @Serializable
    data class AssetsRoute(val activeUserPublicKey: String)

    @Serializable
    data class AboutRoute(val activeUserPublicKey: String)

    private val profileEventId = "aa11bb22cc33dd44ee55ff6600778899aabbccddeeff00112233445566778899"

    private val profileState = ActiveProfileUIState.Loaded(
        localNostrEvent = LocalNostrEvent(
            nostrEvent = NostrEvent(
                id = profileEventId,
                pubKey = publicKey,
                content = """{"name":"Owner"}""",
                tags = emptyArray(),
                sig = "",
                kind = 0,
            ),
            profile = Profile(
                publicKey = publicKey,
                nostrEventId = profileEventId,
                displayName = "Owner",
            ),
        ),
    )

    private val hostActions = listOf(
        HostProfileAction(
            key = "assets",
            icon = Icons.Default.Inventory2,
            label = { "Assets" },
            requiresSigning = true,
            route = { AssetsRoute(it) },
        ),
        HostProfileAction(
            key = "about",
            icon = Icons.Default.List,
            label = { "About host" },
            requiresSigning = false,
            route = { AboutRoute(it) },
        ),
    )

    @Test
    fun `host profile actions show for a signing identity and navigate on click`() =
        runDesktopComposeUiTest(400, 1400) {
            var navigated: Any? = null
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        CompositionLocalProvider(LocalCanSign provides true) {
                            ActiveProfileScreen(
                                initialActiveProfileUIState = profileState,
                                activeUserPublicKey = publicKey,
                                nostrEventId = profileEventId,
                                onNavigateBack = {},
                                onNavigateToRoute = {},
                                onNavigateToHostRoute = { navigated = it },
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                hostProfileActions = hostActions,
                            )
                        }
                    }
                }
            }
            onNodeWithTag("host_profile_action_assets").assertIsDisplayed().performClick()
            assertEquals(AssetsRoute(publicKey), navigated)
            onNodeWithTag("host_profile_action_about").assertIsDisplayed()
        }

    @Test
    fun `host profile actions respect requiresSigning for a read-only identity`() =
        runDesktopComposeUiTest(400, 1400) {
            var navigated: Any? = null
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        CompositionLocalProvider(LocalCanSign provides false) {
                            ActiveProfileScreen(
                                initialActiveProfileUIState = profileState,
                                activeUserPublicKey = publicKey,
                                nostrEventId = profileEventId,
                                onNavigateBack = {},
                                onNavigateToRoute = {},
                                onNavigateToHostRoute = { navigated = it },
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                hostProfileActions = hostActions,
                            )
                        }
                    }
                }
            }
            onNodeWithTag("host_profile_action_assets").assertDoesNotExist()
            onNodeWithTag("host_profile_action_about").assertIsDisplayed().performClick()
            assertEquals(AboutRoute(publicKey), navigated)
        }

    @Test
    fun `a host profile action shows its supporting text under the label, and none when it has none`() =
        runDesktopComposeUiTest(400, 1400) {
            val focus = MutableStateFlow<String?>("Run a marathon")
            var askedFor: String? = null
            val goals = HostProfileAction(
                key = "goals",
                icon = Icons.Default.List,
                label = { "Goals" },
                route = { AboutRoute(it) },
                supportingText = { key -> askedFor = key; focus },
            )
            val blank = HostProfileAction(
                key = "blank",
                icon = Icons.Default.List,
                label = { "Blank" },
                route = { AboutRoute(it) },
                supportingText = { flowOf(" ") },
            )
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        CompositionLocalProvider(LocalCanSign provides true) {
                            ActiveProfileScreen(
                                initialActiveProfileUIState = profileState,
                                activeUserPublicKey = publicKey,
                                nostrEventId = profileEventId,
                                onNavigateBack = {},
                                onNavigateToRoute = {},
                                onNavigateToHostRoute = {},
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                hostProfileActions = hostActions + goals + blank,
                            )
                        }
                    }
                }
            }
            onNodeWithText("Goals").assertIsDisplayed()
            onNodeWithTag("host_profile_action_goals_supporting", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("Run a marathon").assertIsDisplayed()
            onNodeWithTag("host_profile_action_blank_supporting", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("host_profile_action_assets_supporting", useUnmergedTree = true).assertDoesNotExist()

            assertEquals(publicKey, askedFor)

            // Collected: a new focus goal shows without the row being built again.
            runOnIdle { focus.value = "Learn to sail" }
            onNodeWithText("Learn to sail").assertIsDisplayed()
            onNodeWithText("Run a marathon").assertDoesNotExist()
        }

    @Test
    fun `a host's supporting text that throws shows its label alone, and the other rows still work`() =
        runDesktopComposeUiTest(400, 1400) {
            var navigated: Any? = null
            val asked = HostProfileAction(
                key = "asked",
                icon = Icons.Default.List,
                label = { "Asked" },
                route = { AboutRoute(it) },
                supportingText = { error("the host's store is closed") },
            )
            val running = HostProfileAction(
                key = "running",
                icon = Icons.Default.List,
                label = { "Running" },
                route = { AboutRoute(it) },
                supportingText = { flow { emit("Shown first"); error("the host's store failed") } },
            )
            val fine = HostProfileAction(
                key = "fine",
                icon = Icons.Default.List,
                label = { "Fine" },
                route = { AssetsRoute(it) },
                supportingText = { flowOf("Still here") },
            )
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        CompositionLocalProvider(LocalCanSign provides true) {
                            ActiveProfileScreen(
                                initialActiveProfileUIState = profileState,
                                activeUserPublicKey = publicKey,
                                nostrEventId = profileEventId,
                                onNavigateBack = {},
                                onNavigateToRoute = {},
                                onNavigateToHostRoute = { navigated = it },
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                hostProfileActions = listOf(asked, running, fine),
                            )
                        }
                    }
                }
            }
            onNodeWithText("Asked").assertIsDisplayed()
            onNodeWithTag("host_profile_action_asked_supporting", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Running").assertIsDisplayed()
            onNodeWithTag("host_profile_action_running_supporting", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Still here").assertIsDisplayed()

            onNodeWithTag("host_profile_action_asked").performClick()
            assertEquals(AboutRoute(publicKey), navigated)
            onNodeWithTag("host_profile_action_fine").performClick()
            assertEquals(AssetsRoute(publicKey), navigated)
        }
}
