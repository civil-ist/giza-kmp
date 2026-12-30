package mobi.giza.compose.ui.composable.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import co.touchlab.kermit.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import mobi.giza.compose.notifications.NotificationTap
import mobi.giza.compose.notifications.NotificationTaps
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute

private val logger = Logger.withTag("OpenNotificationTaps")

/**
 * Opens a tapped notification -- a room's, or a host's route -- once the identity it is for is
 * signed in. One for another profile waits for that profile. docs/notifications-and-background-sync.md,
 * Phase 6.
 *
 * Signed in takes two things. [activeIdentity] is the runtime's, and says whose key the engine is
 * running as. The back stack's [HomeRoute] says the screens are that key's: every way in clears the
 * stack to it, and the navigation bar pops back to it, so it sits under every screen pushed for that
 * key and is gone while the gate, onboarding or the profile selector is up. Neither is enough alone:
 * switching profiles clears the identity before navigation replaces the old key's stack. Both are
 * looked at again as the tap is opened, not only when the effect starts. A tap that arrives on a
 * pushed screen opens over it, rather than waiting for Back to reach a top-level one.
 *
 * A tap is set aside once it has been dealt with: opened; for a route key the host no longer
 * knows, nothing opened; or, when resolving or navigating throws, logged. A tap that throws is not
 * kept, because it would only throw again, and the next tap still opens.
 */
@Composable
internal fun <I> OpenNotificationTaps(
    navController: NavHostController,
    activeIdentity: StateFlow<I>,
    publicKeyOf: (I) -> String?,
    notificationRoute: (routeKey: String, activeUserPublicKey: String) -> Any?,
) {
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val onStack = remember(currentBackStackEntry) { signedInUserPublicKey(navController) }
    val active by activeIdentity.collectAsState()
    val signedIn = onStack?.takeIf { it == publicKeyOf(active) }

    LaunchedEffect(signedIn) {
        val publicKey = signedIn ?: return@LaunchedEffect
        // Taps and the identity together, so a tap held while the identity moved is looked at again.
        combine(NotificationTaps.pending, activeIdentity) { tap, _ -> tap }.collect { tap ->
            if (tap == null || tap.userPublicKey != publicKey) return@collect
            // Read now rather than trusted from when the effect started: the next recomposition,
            // which would end this effect, may not have happened yet.
            if (publicKeyOf(activeIdentity.value) != publicKey) return@collect
            if (signedInUserPublicKey(navController) != publicKey) return@collect
            open(navController, tap, publicKey, notificationRoute)
            NotificationTaps.consumed(tap)
        }
    }
}

private fun open(
    navController: NavHostController,
    tap: NotificationTap,
    publicKey: String,
    notificationRoute: (routeKey: String, activeUserPublicKey: String) -> Any?,
) {
    try {
        val route = when (tap) {
            is NotificationTap.Room -> ChatRoomMessagingRoute(activeUserPublicKey = publicKey, chatRoomId = tap.chatRoomId, relayHint = null)
            // A key the host no longer knows opens nothing: the app stays where it was.
            is NotificationTap.HostRoute -> notificationRoute(tap.routeKey, publicKey) ?: return
        }
        navController.navigate(route)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.e(failure) { "Could not open a tapped notification; staying where the app was" }
    }
}

/** The key whose [HomeRoute] is on the back stack, or null while nobody is signed in. */
private fun signedInUserPublicKey(navController: NavHostController): String? =
    runCatching { navController.getBackStackEntry<HomeRoute>().toRoute<HomeRoute>().activeUserPublicKey }.getOrNull()
