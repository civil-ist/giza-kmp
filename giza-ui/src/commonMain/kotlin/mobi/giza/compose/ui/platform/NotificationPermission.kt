package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import mobi.giza.compose.notifications.*

/** Asking the platform for permission to notify, from a screen. */
interface NotificationPermission {
    val granted: Boolean

    /** Asks, where the platform asks; does nothing where it does not. */
    fun request()
}

@Composable
expect fun rememberNotificationPermission(): NotificationPermission
