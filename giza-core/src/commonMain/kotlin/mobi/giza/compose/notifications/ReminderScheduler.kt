package mobi.giza.compose.notifications

import co.touchlab.kermit.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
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
 *
 * Nothing here gives up: a channel that cannot be read, a flow that fails, or a schedule the
 * platform refuses is tried again after a backoff that doubles to [maxBackoff], and a newer list
 * replaces one still being retried. Otherwise one failure would leave the schedule as it was
 * until the process restarts -- reminders a person turned off still showing.
 */
class HostReminderSync(
    private val reminders: HostReminders,
    private val scheduler: ReminderScheduler,
    private val firstBackoff: Duration = 1.seconds,
    private val maxBackoff: Duration = 5.minutes,
) {
    private val logger = Logger.withTag("HostReminderSync")

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() {
        val channel = retrying("read the reminder channel") { reminders.channel() }
        reminders.declared()
            .retryWhen { cause, attempt ->
                logger.e(cause) { "The host's reminders failed; reading them again" }
                delay(backoff(attempt))
                true
            }
            .distinctUntilChanged()
            .collectLatest { declared ->
                retrying("schedule the host's reminders") { scheduler.replaceAll(channel, unique(declared)) }
            }
    }

    private suspend fun <T> retrying(what: String, block: suspend () -> T): T {
        var attempt = 0L
        while (true) {
            try {
                return block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.e(failure) { "Could not $what; trying again" }
                delay(backoff(attempt++))
            }
        }
    }

    private fun backoff(attempt: Long): Duration =
        if (attempt >= 20) maxBackoff else (firstBackoff * (1L shl attempt.toInt()).toDouble()).coerceAtMost(maxBackoff)

    private fun unique(declared: List<HostReminder>): List<HostReminder> {
        val kept = declared.distinctBy { it.key }
        if (kept.size != declared.size) {
            val repeated = declared.groupBy { it.key }.filterValues { it.size > 1 }.keys
            logger.w { "reminder keys declared twice, first kept: $repeated" }
        }
        return kept
    }
}
