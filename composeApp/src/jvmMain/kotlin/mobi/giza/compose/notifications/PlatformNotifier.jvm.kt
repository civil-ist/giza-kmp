package mobi.giza.compose.notifications

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.concurrent.Volatile
import mobi.giza.compose.PlatformContext

actual fun platformNotifier(platformContext: PlatformContext): PlatformNotifier = DesktopNotifier

/**
 * The desktop's notifier. A desktop notification needs a tray icon to come from, and the tray is
 * built by `main()` (Phase 12), which hands this its [sink]. Until it does, nothing is shown.
 *
 * Because AWT tray notifications cannot be withdrawn once delivered ([supportsReliableWithdrawal]
 * is `false`), this notifier always posts generic text and never emits sender names, room titles,
 * or message/approval content that could outlive disappearing-message deletion in the OS
 * notification center.
 */
object DesktopNotifier : PlatformNotifier {
    /** Shows a title and a body. Set by the tray; null while there is none. */
    @Volatile
    var sink: ((title: String, body: String) -> Unit)? = null

    /** Generic title used for desktop tray alerts; set by `main()` from app resources. */
    @Volatile
    var appName: String = "Giza"

    @Volatile
    private var channelNames: NotificationChannelNames? = null

    override val supportsReliableWithdrawal: Boolean = false

    override suspend fun prepare(names: NotificationChannelNames) {
        channelNames = names
    }

    override fun canPost(): Boolean = sink != null

    override fun post(notification: RoomNotification) {
        if (notification.lines.isEmpty()) return
        val names = channelNames
        val genericBody = when (notification.category) {
            NotificationCategory.Messages -> names?.newMessage?.takeIf { it.isNotBlank() } ?: "New message"
            NotificationCategory.NeedsYou -> names?.needsYou?.takeIf { it.isNotBlank() } ?: "Needs you"
            NotificationCategory.GroupActivity -> names?.groupActivity?.takeIf { it.isNotBlank() } ?: "Group activity"
        }
        sink?.invoke(appName, genericBody)
    }

    /** A tray notification cannot be taken back once shown. */
    override fun cancel(key: String) = Unit
}

@Composable
actual fun rememberNotificationPermission(): NotificationPermission = remember {
    object : NotificationPermission {
        override val granted: Boolean = true
        override fun request() = Unit
    }
}
