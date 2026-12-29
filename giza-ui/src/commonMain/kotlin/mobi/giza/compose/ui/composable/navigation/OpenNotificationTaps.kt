package mobi.giza.compose.ui.composable.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import mobi.giza.compose.notifications.NotificationTap
import mobi.giza.compose.notifications.NotificationTaps
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute

/**
 * Opens a tapped notification -- a room's, or a host's route -- once the identity it is for is
 * signed in. One for another profile waits for that profile. docs/notifications-and-background-sync.md,
 * Phase 6.
 *
 * Signed in is read off the back stack rather than the screen showing: every way in clears the stack
 * to [HomeRoute], and the navigation bar pops back to it, so it sits under every screen pushed for
 * that key and is gone while the gate, onboarding or the profile selector is up. A tap that arrives
 * on a pushed screen opens over it, rather than waiting for Back to reach a top-level one.
 */
@Composable
internal fun OpenNotificationTaps(
    navController: NavHostController,
    notificationRoute: (routeKey: String, activeUserPublicKey: String) -> Any?,
) {
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val signedInUserPublicKey = remember(currentBackStackEntry) { signedInUserPublicKey(navController) }

    LaunchedEffect(signedInUserPublicKey) {
        val publicKey = signedInUserPublicKey ?: return@LaunchedEffect
        NotificationTaps.pending.collect { tap ->
            if (tap == null || tap.userPublicKey != publicKey) return@collect
            NotificationTaps.consumed(tap)
            when (tap) {
                is NotificationTap.Room -> navController.navigate(
                    ChatRoomMessagingRoute(activeUserPublicKey = publicKey, chatRoomId = tap.chatRoomId, relayHint = null)
                )
                // A key the host no longer knows opens nothing: the app stays where it was.
                is NotificationTap.HostRoute ->
                    notificationRoute(tap.routeKey, publicKey)?.let { route -> navController.navigate(route) }
            }
        }
    }
}

/** The key whose [HomeRoute] is on the back stack, or null while nobody is signed in. */
private fun signedInUserPublicKey(navController: NavHostController): String? =
    runCatching { navController.getBackStackEntry<HomeRoute>().toRoute<HomeRoute>().activeUserPublicKey }.getOrNull()
