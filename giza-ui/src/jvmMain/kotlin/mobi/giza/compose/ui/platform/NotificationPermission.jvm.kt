package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import mobi.giza.compose.notifications.*

@Composable
actual fun rememberNotificationPermission(): NotificationPermission = remember {
    object : NotificationPermission {
        override val granted: Boolean = true
        override fun request() = Unit
    }
}
