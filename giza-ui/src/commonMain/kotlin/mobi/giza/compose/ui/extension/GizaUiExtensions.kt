package mobi.giza.compose.ui.extension

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.compose_multiplatform
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.theme.GizaColorSchemes
import mobi.giza.compose.ui.theme.LocalExtendedColors
import org.jetbrains.compose.resources.painterResource

/**
 * What a host adds to the screens (docs/giza-library.md, Phase 5): its colours, its own destinations,
 * items of its own in the navigation bar beside the library's three, and rows on the profile screen.
 *
 * The engine's half is `mobi.giza.compose.extension.GizaExtensions`: the kinds a host owns.
 */
class GizaUiExtensions(
    /** The host's six schemes and brand pair (D14). Spacing, type, shape and motion stay the library's. */
    val colorSchemes: GizaColorSchemes = GizaColorSchemes.Default,
    /** Items after Messages, Search and Profile in the navigation bar and rail. */
    val topLevelDestinations: List<HostTopLevelDestination> = emptyList(),
    /** Action rows rendered on the active profile screen. */
    val profileActions: List<HostProfileAction> = emptyList(),
    /** Rows on a group's detail screen, after the library's own (its profile, relays and posts). */
    val roomDetailRows: List<HostRoomDetailRow> = emptyList(),
    /** The host's screens, added to the library's graph. */
    val destinations: NavGraphBuilder.(NavHostController) -> Unit = {},
    /** The mark in the middle of the app's QR codes. Null draws them with none. */
    val qrLogo: HostQrLogo? = HostQrLogo.Default,
) {
    companion object {
        val NONE = GizaUiExtensions()
    }
}

/**
 * The mark a host puts in the middle of its QR codes, and the colour drawn behind it.
 *
 * A code still scans with a third of it covered, which is what the mark takes up; the modules around
 * it stay black on white whatever the mark is.
 */
class HostQrLogo(
    val painter: @Composable () -> Painter,
    /** Behind [painter], seen only where the mark is transparent. The brand pair's colour by default. */
    val background: @Composable () -> Color = { LocalExtendedColors.current.bluePill.color },
) {
    companion object {
        /** What the library has always drawn. */
        val Default = HostQrLogo(painter = { painterResource(Res.drawable.compose_multiplatform) })
    }
}

/** The QR mark [GizaUiExtensions.qrLogo] names, provided by `GizaApp`. */
val LocalQrLogo: ProvidableCompositionLocal<HostQrLogo?> = staticCompositionLocalOf { HostQrLogo.Default }

/**
 * One action row added by a host to the active profile screen.
 *
 * When [requiresSigning] is true, the row is hidden for read-only identities.
 */
class HostProfileAction(
    /** Stable and unique among the host's actions: used for list item key and test tag. */
    val key: String,
    val icon: ImageVector,
    val label: @Composable () -> String,
    val requiresSigning: Boolean = true,
    /** The route this action opens for the signed-in key. */
    val route: (activeUserPublicKey: String) -> Any,
)

/**
 * One of a host's top-level destinations: Curare's lists, Mantra's projects.
 *
 * Its screen should take the signed-in key the way the library's three do, so that the bar can keep
 * building routes while it is showing ([activeUserPublicKeyOf]).
 */
class HostTopLevelDestination(
    /** Stable and unique among the host's items: the item's test tag is built from it. */
    val key: String,
    val icon: ImageVector,
    val label: @Composable () -> String,
    /** Whether [destination] is this item's screen, so the item shows as selected there. */
    val isCurrent: (NavDestination) -> Boolean,
    /** The route this item opens for the signed-in key. */
    val route: (activeUserPublicKey: String) -> Any,
    /** The signed-in key this item's screen carries, read off its back-stack entry. */
    val activeUserPublicKeyOf: (NavBackStackEntry) -> String?,
)

/**
 * One row a host adds to a group's detail screen (docs/giza-library.md, Phase 8): Curare's curated
 * schemas and entries, under the group's posts, because they are more of what the group signs under
 * its own key for people outside the room.
 *
 * Drawn only for a group room, in the section the library's profile, relays and posts rows are in.
 */
class HostRoomDetailRow(
    /** Stable and unique among the host's rows: the row's test tag is built from it. */
    val key: String,
    val icon: ImageVector,
    val headline: @Composable () -> String,
    /** The line under the headline for the room [chatRoomId] -- a count, say -- or null for none. */
    val supporting: @Composable (chatRoomId: String) -> String? = { null },
    /** The route the row opens, for the signed-in key, the room, and the relay the room was found on. */
    val route: (activeUserPublicKey: String, chatRoomId: String, relayHint: String?) -> Route,
)

/** The rows [GizaUiExtensions.roomDetailRows] names, provided by `GizaApp`. */
val LocalHostRoomDetailRows: ProvidableCompositionLocal<List<HostRoomDetailRow>> = staticCompositionLocalOf { emptyList() }
