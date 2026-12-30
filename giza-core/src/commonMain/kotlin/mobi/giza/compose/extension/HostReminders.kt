package mobi.giza.compose.extension

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/**
 * A notification a host shows every day at a local time of day -- civil.ist's routines and journal.
 *
 * [title] and [text] are fixed words from the host's own strings, never anything a person wrote:
 * a reminder is shown on a locked screen and may outlive whatever it was about. "Time for your
 * routines" is a reminder; a goal's title is not.
 */
data class HostReminder(
    /** Stable and unique among the host's reminders: the platform's id for what it schedules. */
    val key: String,
    /** The identity a tap opens [routeKey] for. One for another profile waits for that profile. */
    val userPublicKey: HexKey,
    /**
     * When, to the minute, in the device's time zone; it follows the zone when the zone changes.
     * Seconds are refused rather than kept on one platform and dropped on another.
     */
    val time: LocalTime,
    val title: String,
    val text: String,
    /** What a tap opens, as the host's screens resolve it (`GizaUiExtensions.notificationRoute`). */
    val routeKey: String,
) {
    init {
        require(KEY.matches(key)) { "a reminder's key is 1-64 of [A-Za-z0-9._-]: '$key'" }
        // As the navigation host compares it: anything else would wait for an identity that never comes.
        require(PUBLIC_KEY.matches(userPublicKey)) { "reminder '$key' is for no identity: a public key is 64 lowercase hex" }
        require(routeKey.isNotBlank()) { "reminder '$key' opens no route" }
        require(time.second == 0 && time.nanosecond == 0) { "reminder '$key' is set to the minute: $time" }
        require(title.isNotBlank() && text.isNotBlank()) { "reminder '$key' needs a title and a text" }
    }

    companion object {
        private val KEY = Regex("[A-Za-z0-9._-]{1,64}")
        private val PUBLIC_KEY = Regex("[0-9a-f]{64}")
    }
}

/** The name and description of the channel a host's reminders are posted on, in the host's words. */
data class ReminderChannelNames(val name: String, val description: String)

/**
 * The reminders a host wants scheduled (`GizaExtensions.reminders`). The runtime keeps the platform's
 * schedule equal to the newest list [declared] emits: what is new is scheduled, what moved is moved,
 * and what is gone is cancelled. A person turning reminders off is the host's preference, which
 * declares fewer; forgetting a profile or wiping is the host's lifecycle hooks, which take away what
 * the list was built from.
 *
 * Android posts them on a channel of their own the person can turn off in the system's settings,
 * inexactly (no exact-alarm permission); iOS through a repeating calendar trigger; the desktop only
 * while the app is running.
 */
interface HostReminders {
    /** The channel's words, asked once before anything is scheduled. */
    suspend fun channel(): ReminderChannelNames

    /** Every reminder to schedule, for every identity, emitted again whenever it changes. */
    fun declared(): Flow<List<HostReminder>>

    companion object {
        /** The id of the Android channel reminders are posted on. */
        const val CHANNEL_ID = "host_reminders"

        /**
         * The most reminders scheduled at once; a longer list keeps its first this many. iOS holds
         * 64 pending notifications for an app and drops the rest without a word, so the library
         * keeps half of that, on every platform alike.
         */
        const val MAX = 32
    }
}

/** The next moment after [now] at which [time] falls in [zone]: today's, or else tomorrow's. */
fun nextOccurrence(time: LocalTime, now: Instant, zone: TimeZone): Instant {
    val today = now.toLocalDateTime(zone).date
    val candidate = today.atTime(time).toInstant(zone)
    if (candidate > now) return candidate
    // A day ahead in local terms, so a reminder keeps its hour across a daylight-saving change.
    return LocalDateTime(today.plus(1, DateTimeUnit.DAY), time).toInstant(zone)
}
