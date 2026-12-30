package mobi.giza.compose.notifications

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.datetime.LocalTime
import mobi.giza.compose.extension.HostReminder
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A reminder's tap is its own pending intent. "Aa" and "BB" hash alike, so with only a request
 * code to tell them apart the second would update the first's extras, and tapping one would open
 * the other's route for the other's identity.
 */
@RunWith(AndroidJUnit4::class)
class ReminderOpenIntentDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun reminder(key: String, owner: String, route: String) = HostReminder(
        key = key, userPublicKey = owner, time = LocalTime(7, 30), title = "Title", text = "Text", routeKey = route,
    )

    @Test
    fun reminders_whose_keys_hash_alike_keep_their_own_taps() {
        assertEquals("reminder:Aa".hashCode(), "reminder:BB".hashCode())
        val a = ReminderAlarms.openPendingIntent(context, reminder("Aa", "aa".repeat(32), "goals/a"))
        val b = ReminderAlarms.openPendingIntent(context, reminder("BB", "bb".repeat(32), "goals/b"))
        try {
            assertNotEquals(a, b)
            // The same key again is the same token, updated in place.
            assertEquals(a, ReminderAlarms.openPendingIntent(context, reminder("Aa", "aa".repeat(32), "goals/a2")))
        } finally {
            a.cancel()
            b.cancel()
        }
    }
}
