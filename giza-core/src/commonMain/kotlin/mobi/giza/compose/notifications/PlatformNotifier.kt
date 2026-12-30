package mobi.giza.compose.notifications

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import mobi.giza.compose.PlatformContext

/** The names a platform shows for each category, where it shows them (Android's channels). */
data class NotificationChannelNames(
    val messages: String,
    val messagesDescription: String,
    val needsYou: String,
    val needsYouDescription: String,
    val groupActivity: String,
    val groupActivityDescription: String,
    /** How the user is named in a conversation's own lines. */
    val you: String,
    /** What a locked screen shows in place of a message. */
    val newMessage: String,
    /** The actions on a message notification (Phase 13). */
    val markRead: String = "",
    val reply: String = "",
    val replyHint: String = "",
)

/**
 * Where a [RoomNotification] goes to be shown. One per platform; the dispatcher decides what to
 * post and this only knows how. docs/notifications-and-background-sync.md, Phase 6.
 */
interface PlatformNotifier {
    /** Creates whatever the platform needs before a first post -- Android's channels. Idempotent. */
    suspend fun prepare(names: NotificationChannelNames) {}

    /** Shows [notification], replacing any already showing under the same key. */
    fun post(notification: RoomNotification)

    /** Takes away the notification under [key], if one is showing. */
    fun cancel(key: String)

    /** Whether the platform will show what is posted at all. */
    fun canPost(): Boolean

    /**
     * Whether [cancel] reliably withdraws a delivered notification from the OS notification
     * center. Platforms without reliable withdrawal must not display sensitive or disappearing
     * message text in notifications.
     */
    val supportsReliableWithdrawal: Boolean get() = true
}

/** The notifier for this platform. */
expect fun platformNotifier(platformContext: PlatformContext): PlatformNotifier

/**
 * A notification somebody tapped, for the identity it was posted for: a room's, or a host's
 * reminder, which opens a route the host's screens resolve by its key.
 */
sealed interface NotificationTap {
    val userPublicKey: String

    data class Room(override val userPublicKey: String, val chatRoomId: String) : NotificationTap

    data class HostRoute(override val userPublicKey: String, val routeKey: String) : NotificationTap
}

/**
 * Taps waiting to be turned into navigation. A platform puts one here -- from an intent, from a
 * notification centre delegate -- and the navigation host takes it once the identity it is for is
 * the one running. A singleton, because a tap can arrive before there is a host to hand it to.
 */
object NotificationTaps {
    private val _pending = MutableStateFlow<NotificationTap?>(null)

    val pending: StateFlow<NotificationTap?> = _pending.asStateFlow()

    fun opened(userPublicKey: String, chatRoomId: String) {
        _pending.value = NotificationTap.Room(userPublicKey, chatRoomId)
    }

    fun openedHostRoute(userPublicKey: String, routeKey: String) {
        _pending.value = NotificationTap.HostRoute(userPublicKey, routeKey)
    }

    /**
     * Reads a tap out of whatever a platform carried it in -- an intent's extras, a notification's
     * user info -- and queues it. False when [extra] holds no tap. A launcher calls this rather
     * than reading the extras itself, so a new kind of tap needs no change there.
     */
    fun openedFrom(extra: (String) -> String?): Boolean {
        val userPublicKey = extra(EXTRA_USER_PUBLIC_KEY) ?: return false
        extra(EXTRA_CHAT_ROOM_ID)?.let { opened(userPublicKey, it); return true }
        extra(EXTRA_HOST_ROUTE)?.let { openedHostRoute(userPublicKey, it); return true }
        return false
    }

    fun consumed(tap: NotificationTap) {
        _pending.update { if (it == tap) null else it }
    }

    /** The extras a platform carries a tap in. */
    const val EXTRA_USER_PUBLIC_KEY = "mobi.giza.notification.userPublicKey"
    const val EXTRA_CHAT_ROOM_ID = "mobi.giza.notification.chatRoomId"
    const val EXTRA_HOST_ROUTE = "mobi.giza.notification.hostRoute"
}
