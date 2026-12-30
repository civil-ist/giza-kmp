package mobi.giza.compose.notifications

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.extension.HostReminder
import mobi.giza.compose.extension.ReminderChannelNames
import platform.Foundation.NSDateComponents
import platform.Foundation.NSError
import platform.UserNotifications.UNCalendarNotificationTrigger
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import kotlin.coroutines.resume

actual fun platformReminderScheduler(platformContext: PlatformContext): ReminderScheduler = IosReminderScheduler()

/**
 * iOS's reminders: a pending request per reminder, its identifier prefixed so the schedule can be
 * told from everything else, on a calendar trigger that repeats at its hour and minute. The system
 * keeps them through a reboot and follows the time zone itself. A reminder is set to the minute
 * (`HostReminder` refuses seconds), which is all a trigger here needs. iOS has no channels:
 * turning them off is the host's preference, or the app's notifications as a whole.
 *
 * A native add or removal goes on after the coroutine that asked for it is cancelled, so a list is
 * applied whole and one at a time: under a lock, and not cancellable once begun. Otherwise an
 * emptied schedule could finish before an older list's add, which would put a reminder back.
 * HostReminderSync already never cancels one or runs two; this holds without it.
 *
 * A tap carries the identity and route key in the user info, which [notificationTapped] reads.
 * Not compiled on the linux host this was written on.
 */
class IosReminderScheduler : ReminderScheduler {
    private val center = UNUserNotificationCenter.currentNotificationCenter()
    private val applying = Mutex()

    override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>): Unit =
        withContext(NonCancellable) { applying.withLock { schedule(reminders) } }

    private suspend fun schedule(reminders: List<HostReminder>) {
        val wanted = reminders.map { PREFIX + it.key }.toSet()
        val gone = pendingIdentifiers().filter { it.startsWith(PREFIX) && it !in wanted }
        if (gone.isNotEmpty()) {
            center.removePendingNotificationRequestsWithIdentifiers(gone)
            center.removeDeliveredNotificationsWithIdentifiers(gone)
        }
        // Adding under an identifier already pending replaces it, which moves a changed one. Each
        // add is awaited, and a refusal is thrown once all have been tried, so HostReminderSync
        // tries the whole list again rather than leaving it half scheduled.
        val refused = reminders.mapNotNull { reminder ->
            val content = UNMutableNotificationContent().apply {
                setTitle(reminder.title)
                setBody(reminder.text)
                setSound(UNNotificationSound.defaultSound())
                setUserInfo(
                    mapOf(
                        NotificationTaps.EXTRA_USER_PUBLIC_KEY to reminder.userPublicKey,
                        NotificationTaps.EXTRA_HOST_ROUTE to reminder.routeKey,
                    )
                )
            }
            val at = NSDateComponents().apply {
                setHour(reminder.time.hour.toLong())
                setMinute(reminder.time.minute.toLong())
            }
            val trigger = UNCalendarNotificationTrigger.triggerWithDateMatchingComponents(at, repeats = true)
            add(UNNotificationRequest.requestWithIdentifier(PREFIX + reminder.key, content, trigger))
                ?.let { error -> reminder.key to error.localizedDescription }
        }
        check(refused.isEmpty()) { "iOS refused ${refused.size} reminder(s): $refused" }
    }

    /** Adds [request], and returns the error iOS gave, or null once it is scheduled. */
    private suspend fun add(request: UNNotificationRequest): NSError? = suspendCancellableCoroutine { continuation ->
        center.addNotificationRequest(request) { error: NSError? -> continuation.resume(error) }
    }

    private suspend fun pendingIdentifiers(): List<String> = suspendCancellableCoroutine { continuation ->
        center.getPendingNotificationRequestsWithCompletionHandler { requests ->
            continuation.resume(requests.orEmpty().mapNotNull { (it as? UNNotificationRequest)?.identifier })
        }
    }

    companion object {
        const val PREFIX = "mobi.giza.reminder."
    }
}
