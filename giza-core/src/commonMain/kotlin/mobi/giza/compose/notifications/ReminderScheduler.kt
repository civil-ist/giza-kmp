package mobi.giza.compose.notifications

import co.touchlab.kermit.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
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
     *
     * [HostReminderSync] never cancels a call partway and never makes two at once, so a platform
     * whose native calls outlive a coroutine (iOS's) cannot have an older list land after a newer.
     */
    suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>)
}

/** The scheduler for this platform. */
expect fun platformReminderScheduler(platformContext: PlatformContext): ReminderScheduler

/**
 * Keeps [scheduler] equal to what [reminders] declares, for as long as it is collected. A key
 * declared twice keeps its first, and a list longer than [HostReminders.MAX] keeps its first
 * that many; the rest are dropped and logged rather than taking the schedule down with them.
 *
 * Nothing here gives up: a channel that cannot be read, a `declared()` that throws or a flow that
 * fails, or a schedule the platform refuses is tried again after a backoff that doubles to
 * [maxBackoff], and a newer list replaces one still being retried. Otherwise one failure would
 * leave the schedule as it was until the process restarts -- reminders a person turned off still
 * showing.
 *
 * A [ReminderScheduler.replaceAll] that has begun runs to its end even when a newer list arrives:
 * the newer one waits for it, then replaces it. Cancelling it halfway would leave native requests
 * already made to land after the newer list's, and an emptied schedule could get one back.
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
        // Inside the flow, so a declared() that throws is retried like a flow that fails.
        flow { emitAll(reminders.declared()) }
            .retryWhen { cause, attempt ->
                logger.e(cause) { "The host's reminders failed; reading them again" }
                delay(backoff(attempt))
                true
            }
            .distinctUntilChanged()
            .collectLatest { declared ->
                val wanted = bounded(unique(declared))
                retrying("schedule the host's reminders") {
                    withContext(NonCancellable) { scheduler.replaceAll(channel, wanted) }
                }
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

    private fun bounded(declared: List<HostReminder>): List<HostReminder> {
        if (declared.size <= HostReminders.MAX) return declared
        logger.w { "${declared.size} reminders declared, the first ${HostReminders.MAX} kept" }
        return declared.take(HostReminders.MAX)
    }
}
