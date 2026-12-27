package mobi.giza.compose.ui.composable.navigation

import androidx.navigation.NavController
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.navigation.routes.SocialPreconditionRoute

/**
 * The invite screen's *Skip for now*: Home takes the invite screen's place rather than going on
 * top of it. Home is a top-level destination, and back from it used to land on the invite screen
 * again. Whether the screen should come back on every launch is a separate, product question.
 */
internal fun NavController.skipInviteForNow(activeUserPublicKey: String) {
    navigate(route = HomeRoute(activeUserPublicKey = activeUserPublicKey)) {
        popUpTo<SocialPreconditionRoute> { inclusive = true }
    }
}
