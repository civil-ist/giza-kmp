package mobi.giza.compose.notifications

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.distinctUntilChanged
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.extension.HostReminder
import mobi.giza.compose.extension.HostReminders
import mobi.giza.compose.extension.ReminderChannelNames

/**
 * Where a host's reminders are scheduled. One per platform: Android's alarms, iOS's calendar
 * triggers, the desktop's timers while it runs.
 */
interface ReminderScheduler {
    /**
     * Makes [reminders] the whole of what is scheduled: a new key is scheduled, a changed one is
     * moved, and a key no longer listed is cancelled. Idempotent.
     */
    suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>)
}

/** The scheduler for this platform. */
expect fun platformReminderScheduler(platformContext: PlatformContext): ReminderScheduler

/**
 * Keeps [scheduler] equal to what [reminders] declares, for as long as it is collected. A key
 * declared twice keeps its first; the rest are dropped and logged rather than taking the
 * schedule down with them.
 */
class HostReminderSync(
    private val reminders: HostReminders,
    private val scheduler: ReminderScheduler,
) {
    private val logger = Logger.withTag("HostReminderSync")

    suspend fun run() {
        val channel = reminders.channel()
        reminders.declared()
            .distinctUntilChanged()
            .collect { declared -> scheduler.replaceAll(channel, unique(declared)) }
    }

    private fun unique(declared: List<HostReminder>): List<HostReminder> {
        val kept = declared.distinctBy { it.key }
        if (kept.size != declared.size) {
            val repeated = declared.groupBy { it.key }.filterValues { it.size > 1 }.keys
            logger.w { "reminder keys declared twice, first kept: $repeated" }
        }
        return kept
    }
}
