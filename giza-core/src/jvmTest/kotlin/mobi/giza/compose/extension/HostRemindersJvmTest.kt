package mobi.giza.compose.extension

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import mobi.giza.compose.notifications.DesktopReminderScheduler
import mobi.giza.compose.notifications.HostReminderSync
import mobi.giza.compose.notifications.NotificationTap
import mobi.giza.compose.notifications.NotificationTaps
import mobi.giza.compose.notifications.ReminderScheduler

/**
 * A host's daily reminders (civil.ist's docs/harada-method.md, Phase 9): what a reminder may be,
 * when it next falls, how the declared list becomes the schedule, the desktop's timers, and the tap
 * that comes back as a host route.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostRemindersJvmTest {

    private val owner = "de1a1e64d1c4e0d6bd97b0e73d4dfd0e1ec1cdd1e6d8d0e2b9a7f3c5d0e1a2b3"

    private fun reminder(key: String = "routines", time: LocalTime = LocalTime(7, 30), text: String = "Time for your routines") =
        HostReminder(key = key, userPublicKey = owner, time = time, title = "Routines", text = text, routeKey = "goals/routines")

    @Test
    fun `a reminder has a plain key, words and a route`() {
        reminder()
        assertFailsWith<IllegalArgumentException> { reminder(key = "") }
        assertFailsWith<IllegalArgumentException> { reminder(key = "has space") }
        assertFailsWith<IllegalArgumentException> { reminder(key = "k".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { reminder(text = " ") }
        assertFailsWith<IllegalArgumentException> { reminder().copy(routeKey = "") }
        assertFailsWith<IllegalArgumentException> { reminder().copy(title = "") }
        assertFailsWith<IllegalArgumentException> { reminder(time = LocalTime(7, 30, 15)) }
        assertFailsWith<IllegalArgumentException> { reminder().copy(userPublicKey = owner.uppercase()) }
        assertFailsWith<IllegalArgumentException> { reminder().copy(userPublicKey = "npub1owner") }
    }

    @Test
    fun `the next occurrence is today's if it is still ahead, else tomorrow's`() {
        val zone = TimeZone.of("Africa/Johannesburg")
        val at = { text: String -> LocalDateTime.parse(text).toInstant(zone) }

        assertEquals(at("2027-01-04T07:30"), nextOccurrence(LocalTime(7, 30), at("2027-01-04T06:00"), zone))
        assertEquals(at("2027-01-05T07:30"), nextOccurrence(LocalTime(7, 30), at("2027-01-04T08:00"), zone))
        // The moment it fires is past: the next is tomorrow's, never the same one again.
        assertEquals(at("2027-01-05T07:30"), nextOccurrence(LocalTime(7, 30), at("2027-01-04T07:30"), zone))
    }

    @Test
    fun `a reminder keeps its local hour across a daylight-saving change`() {
        val berlin = TimeZone.of("Europe/Berlin")
        // Clocks go forward at 02:00 on 28 March 2027; 07:30 the next morning is 23 hours on.
        val fired = LocalDateTime.parse("2027-03-27T07:30").toInstant(berlin)
        val next = nextOccurrence(LocalTime(7, 30), fired, berlin)
        assertEquals(LocalDateTime.parse("2027-03-28T07:30"), next.toLocalDateTime(berlin))
        assertEquals(23.hours, next - fired)

        // A time inside the gap is shown when the gap ends rather than skipped.
        val gap = nextOccurrence(LocalTime(2, 30), LocalDateTime.parse("2027-03-28T00:00").toInstant(berlin), berlin)
        assertEquals(LocalDateTime.parse("2027-03-28T03:30"), gap.toLocalDateTime(berlin))
    }

    private class Recording : ReminderScheduler {
        val calls = mutableListOf<Pair<ReminderChannelNames, List<HostReminder>>>()

        override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
            calls += channel to reminders
        }
    }

    private class Declared(val list: MutableStateFlow<List<HostReminder>>) : HostReminders {
        var channelAsked = 0

        override suspend fun channel(): ReminderChannelNames {
            channelAsked++
            return ReminderChannelNames("Reminders", "Your routines and journal")
        }

        override fun declared(): Flow<List<HostReminder>> = list
    }

    @Test
    fun `the schedule follows what the host declares, a repeated key keeping its first`() = runTest {
        val list = MutableStateFlow(listOf(reminder()))
        val host = Declared(list)
        val scheduler = Recording()
        val sync = backgroundScope.launch { HostReminderSync(host, scheduler).run() }
        runCurrent()
        assertEquals(listOf(listOf(reminder())), scheduler.calls.map { it.second })

        val journal = reminder(key = "journal", time = LocalTime(21, 0), text = "Time to write in your journal")
        list.value = listOf(reminder(), journal, reminder(time = LocalTime(9, 0)))
        runCurrent()
        assertEquals(listOf(reminder(), journal), scheduler.calls.last().second)

        // Turned off: the host declares none, and the schedule is emptied.
        list.value = emptyList()
        runCurrent()
        assertEquals(emptyList(), scheduler.calls.last().second)

        assertEquals(3, scheduler.calls.size)
        assertEquals(1, host.channelAsked)
        assertTrue(scheduler.calls.all { it.first.name == "Reminders" })
        sync.cancel()
    }

    private class Flaky(var failures: Int) : ReminderScheduler {
        val applied = mutableListOf<List<HostReminder>>()
        var attempts = 0

        override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
            attempts++
            if (failures > 0) {
                failures--
                error("the platform refused")
            }
            applied += reminders
        }
    }

    @Test
    fun `a schedule the platform refuses is tried again, and a later list still applies`() = runTest {
        val list = MutableStateFlow(listOf(reminder()))
        val scheduler = Flaky(failures = 2)
        val sync = backgroundScope.launch { HostReminderSync(Declared(list), scheduler).run() }
        runCurrent()
        assertEquals(emptyList(), scheduler.applied)

        // One second, then two: the third attempt goes through.
        advanceTimeBy(1.seconds + 1.milliseconds)
        assertEquals(2, scheduler.attempts)
        assertEquals(emptyList(), scheduler.applied)
        advanceTimeBy(2.seconds)
        assertEquals(listOf(listOf(reminder())), scheduler.applied)

        // Turned off afterwards: still heard.
        list.value = emptyList()
        runCurrent()
        assertEquals(emptyList(), scheduler.applied.last())
        sync.cancel()
    }

    @Test
    fun `a newer list replaces one still being retried`() = runTest {
        val list = MutableStateFlow(listOf(reminder()))
        val scheduler = Flaky(failures = 1)
        val sync = backgroundScope.launch { HostReminderSync(Declared(list), scheduler).run() }
        runCurrent()
        list.value = emptyList()
        runCurrent()
        assertEquals(listOf(emptyList()), scheduler.applied)
        advanceTimeBy(10.minutes)
        assertEquals(listOf(emptyList()), scheduler.applied)
        sync.cancel()
    }

    @Test
    fun `a host whose reminders fail is read again, and a channel that fails is asked again`() = runTest {
        var reads = 0
        var channelFailures = 1
        val host = object : HostReminders {
            override suspend fun channel(): ReminderChannelNames {
                if (channelFailures-- > 0) error("no strings yet")
                return ReminderChannelNames("Reminders", "")
            }

            override fun declared(): Flow<List<HostReminder>> = kotlinx.coroutines.flow.flow {
                if (reads++ == 0) error("the database is not open")
                emit(listOf(reminder()))
            }
        }
        val scheduler = Recording()
        val sync = backgroundScope.launch { HostReminderSync(host, scheduler).run() }
        runCurrent()
        assertEquals(emptyList(), scheduler.calls)
        advanceTimeBy(1.seconds + 1.milliseconds)   // the channel again
        advanceTimeBy(1.seconds + 1.milliseconds)   // the flow again
        assertEquals(listOf(listOf(reminder())), scheduler.calls.map { it.second })
        assertEquals(2, reads)
        sync.cancel()
    }

    @Test
    fun `a declared() that throws is asked again, and an emptied list still clears the schedule`() = runTest {
        val list = MutableStateFlow(listOf(reminder()))
        var asked = 0
        val host = object : HostReminders {
            override suspend fun channel() = ReminderChannelNames("Reminders", "")

            override fun declared(): Flow<List<HostReminder>> {
                if (asked++ == 0) error("the host's store is not open")
                return list
            }
        }
        val scheduler = Recording()
        val sync = backgroundScope.launch { HostReminderSync(host, scheduler).run() }
        runCurrent()
        assertEquals(emptyList(), scheduler.calls)
        advanceTimeBy(1.seconds + 1.milliseconds)
        assertEquals(listOf(listOf(reminder())), scheduler.calls.map { it.second })

        list.value = emptyList()
        runCurrent()
        assertEquals(emptyList(), scheduler.calls.last().second)
        assertEquals(2, asked)
        sync.cancel()
    }

    /** A platform whose replaceAll waits on a native callback the test releases. */
    private class Gated : ReminderScheduler {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val begun = mutableListOf<List<String>>()
        val finished = mutableListOf<List<String>>()

        override suspend fun replaceAll(channel: ReminderChannelNames, reminders: List<HostReminder>) {
            val keys = reminders.map { it.key }
            begun += keys
            CompletableDeferred<Unit>().also { gates += it }.await()
            finished += keys
        }
    }

    @Test
    fun `a list being applied finishes before a newer one begins, so emptied stays empty`() = runTest {
        val list = MutableStateFlow(listOf(reminder()))
        val scheduler = Gated()
        val sync = backgroundScope.launch { HostReminderSync(Declared(list), scheduler).run() }
        runCurrent()
        assertEquals(listOf(listOf("routines")), scheduler.begun)

        // Turned off while the add is still with the platform: the clearing waits for it.
        list.value = emptyList()
        runCurrent()
        assertEquals(1, scheduler.begun.size)

        scheduler.gates[0].complete(Unit)
        runCurrent()
        assertEquals(listOf(listOf("routines"), emptyList()), scheduler.begun)
        scheduler.gates[1].complete(Unit)
        runCurrent()
        // The last word is the empty list's, not the cancelled add's.
        assertEquals(listOf(listOf("routines"), emptyList()), scheduler.finished)
        sync.cancel()
    }

    @Test
    fun `a list longer than the platforms hold keeps its first`() = runTest {
        // Pinned: iOS keeps 64 pending notifications for an app, and the library takes half.
        assertEquals(32, HostReminders.MAX)
        val many = (1..37).map { reminder(key = "r$it") }
        val scheduler = Recording()
        val sync = backgroundScope.launch { HostReminderSync(Declared(MutableStateFlow(many)), scheduler).run() }
        runCurrent()
        assertEquals(many.take(32), scheduler.calls.single().second)
        sync.cancel()
    }

    private fun TestScope.desktop(start: Instant, zone: TimeZone, posted: MutableList<String>) =
        DesktopReminderScheduler(
            scope = backgroundScope,
            post = { _, text -> posted += text },
            clock = object : Clock {
                override fun now() = start + testScheduler.currentTime.milliseconds
            },
            zone = { zone },
        )

    @Test
    fun `the desktop posts each reminder at its time every day, and stops when it is gone`() = runTest {
        val zone = TimeZone.UTC
        val start = LocalDateTime.parse("2027-01-04T07:00").toInstant(zone)
        val posted = mutableListOf<String>()
        val desktop = desktop(start, zone, posted)
        val channel = ReminderChannelNames("Reminders", "")

        desktop.replaceAll(channel, listOf(reminder()))
        advanceTimeBy(29.minutes)
        runCurrent()
        assertEquals(emptyList(), posted)
        advanceTimeBy(1.minutes + 1.milliseconds)
        assertEquals(listOf("Time for your routines"), posted)
        advanceTimeBy(24.hours)
        assertEquals(2, posted.size)

        // Moved to the evening: the morning timer is replaced, not added to.
        desktop.replaceAll(channel, listOf(reminder(time = LocalTime(20, 0), text = "Evening routines")))
        advanceTimeBy(24.hours)
        assertEquals(listOf("Time for your routines", "Time for your routines", "Evening routines"), posted)

        desktop.replaceAll(channel, emptyList())
        assertEquals(emptySet(), desktop.scheduled)
        advanceTimeBy(48.hours)
        assertEquals(3, posted.size)
    }

    @Test
    fun `a desktop reminder follows the zone when the laptop moves`() = runTest {
        var zone: TimeZone = TimeZone.UTC
        val start = LocalDateTime.parse("2027-01-04T05:00").toInstant(TimeZone.UTC)
        val posted = mutableListOf<Instant>()
        val clock = object : Clock {
            override fun now() = start + testScheduler.currentTime.milliseconds
        }
        val desktop = DesktopReminderScheduler(backgroundScope, { _, _ -> posted += clock.now() }, clock, { zone })
        desktop.replaceAll(ReminderChannelNames("Reminders", ""), listOf(reminder()))
        runCurrent()

        // Carried to Johannesburg (UTC+2) at 05:00 UTC: 07:30 there is 05:30 UTC, not 07:30 UTC.
        zone = TimeZone.of("Africa/Johannesburg")
        advanceTimeBy(31.minutes)
        assertEquals(listOf(LocalDateTime.parse("2027-01-04T05:30").toInstant(TimeZone.UTC)), posted)
        advanceTimeBy(3.hours)
        assertEquals(1, posted.size)
    }

    @Test
    fun `a desktop clock set forward shows a passed reminder once, and set back does not show it again`() = runTest {
        val zone = TimeZone.UTC
        val start = LocalDateTime.parse("2027-01-04T07:00").toInstant(zone)
        var jump = 0.hours
        val posted = mutableListOf<String>()
        val clock = object : Clock {
            override fun now() = start + testScheduler.currentTime.milliseconds + jump
        }
        val desktop = DesktopReminderScheduler(backgroundScope, { _, text -> posted += text }, clock, { zone })
        desktop.replaceAll(ReminderChannelNames("Reminders", ""), listOf(reminder()))
        runCurrent()

        // Set to 09:00 by hand, past 07:30: shown at the next look, once.
        jump = 2.hours
        advanceTimeBy(1.minutes + 1.milliseconds)
        assertEquals(1, posted.size)
        advanceTimeBy(10.minutes)
        assertEquals(1, posted.size)

        // Set back to before 07:30: today's was shown already.
        jump = 0.hours
        advanceTimeBy(1.hours)
        assertEquals(1, posted.size)
        // Tomorrow's still comes.
        advanceTimeBy(24.hours)
        assertEquals(2, posted.size)
    }

    @Test
    fun `a tapped reminder comes back as a host route, and a room's as a room`() {
        val extras = mapOf(
            NotificationTaps.EXTRA_USER_PUBLIC_KEY to owner,
            NotificationTaps.EXTRA_HOST_ROUTE to "goals/routines",
        )
        assertTrue(NotificationTaps.openedFrom { extras[it] })
        val tap = NotificationTaps.pending.value
        assertEquals(NotificationTap.HostRoute(owner, "goals/routines"), tap)
        NotificationTaps.consumed(tap!!)
        assertNull(NotificationTaps.pending.value)

        val room = mapOf(NotificationTaps.EXTRA_USER_PUBLIC_KEY to owner, NotificationTaps.EXTRA_CHAT_ROOM_ID to "room")
        assertTrue(NotificationTaps.openedFrom { room[it] })
        assertEquals(NotificationTap.Room(owner, "room"), NotificationTaps.pending.value)
        NotificationTaps.consumed(NotificationTaps.pending.value!!)

        // An intent that is no tap at all -- the launcher's own -- queues nothing.
        assertFalse(NotificationTaps.openedFrom { null })
        assertFalse(NotificationTaps.openedFrom { if (it == NotificationTaps.EXTRA_USER_PUBLIC_KEY) owner else null })
        assertNull(NotificationTaps.pending.value)
    }
}
