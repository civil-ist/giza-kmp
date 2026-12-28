package mobi.giza.compose.notifications

import kotlinx.coroutines.suspendCancellableCoroutine
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.extension.HostReminder
import mobi.giza.compose.extension.ReminderChannelNames
import platform.Foundation.NSDateComponents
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
 * keeps them through a reboot and follows the time zone itself. iOS has no channels: turning them
 * off is the host's preference, or the app's notifications as a whole.
 *
 * A tap carries the identity and route key in the user info, which [notificationTapped] reads.
 * Not compiled on the linux host this was written on.
 */
class IosReminderScheduler : ReminderScheduler {
    private val center = UNUserNotificationCenter.currentNotificationCenter()

    override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
        val wanted = reminders.map { PREFIX + it.key }.toSet()
        val gone = pendingIdentifiers().filter { it.startsWith(PREFIX) && it !in wanted }
        if (gone.isNotEmpty()) {
            center.removePendingNotificationRequestsWithIdentifiers(gone)
            center.removeDeliveredNotificationsWithIdentifiers(gone)
        }
        // Adding under an identifier already pending replaces it, which moves a changed one.
        reminders.forEach { reminder ->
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
            center.addNotificationRequest(
                UNNotificationRequest.requestWithIdentifier(PREFIX + reminder.key, content, trigger),
                withCompletionHandler = null,
            )
        }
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
