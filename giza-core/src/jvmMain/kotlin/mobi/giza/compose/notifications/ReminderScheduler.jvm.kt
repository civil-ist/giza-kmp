package mobi.giza.compose.notifications

import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.extension.HostReminder
import mobi.giza.compose.extension.ReminderChannelNames
import mobi.giza.compose.extension.nextOccurrence

actual fun platformReminderScheduler(platformContext: PlatformContext): ReminderScheduler = DesktopReminders.scheduler

/** The desktop's one scheduler, posting through the tray [DesktopNotifier] hands its sink to. */
object DesktopReminders {
    val scheduler = DesktopReminderScheduler(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        post = { title, text -> DesktopNotifier.sink?.invoke(title, text) },
    )
}

/**
 * Reminders on the desktop: a timer per reminder, for as long as the process runs. There is no
 * system scheduler to hand them to, so one that falls due while the app is closed is not shown.
 *
 * A reminder's words are the host's fixed text, so unlike a room's they are shown as they are: a
 * tray notification cannot be withdrawn, and there is nothing in one to withdraw.
 */
class DesktopReminderScheduler(
    private val scope: CoroutineScope,
    private val post: (title: String, text: String) -> Unit,
    private val clock: Clock = Clock.System,
    private val zone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) : ReminderScheduler {
    private val running = mutableMapOf<String, Pair<HostReminder, Job>>()

    override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
        synchronized(running) {
            val wanted = reminders.associateBy { it.key }
            running.keys.toList().forEach { key ->
                if (running[key]?.first != wanted[key]) running.remove(key)?.second?.cancel()
            }
            wanted.values.forEach { reminder ->
                if (reminder.key !in running) running[reminder.key] = reminder to start(reminder)
            }
        }
    }

    /** The keys scheduled now. */
    val scheduled: Set<String> get() = synchronized(running) { running.keys.toSet() }

    private fun start(reminder: HostReminder): Job = scope.launch {
        while (isActive) {
            val now = clock.now()
            delay(nextOccurrence(reminder.time, now, zone()) - now)
            post(reminder.title, reminder.text)
        }
    }
}
