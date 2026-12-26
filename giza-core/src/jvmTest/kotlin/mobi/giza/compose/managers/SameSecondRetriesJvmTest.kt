package mobi.giza.compose.managers

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.nostr.GroupBackfill
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A crowded second's reconciliation cut off part-way goes back to pending within the run, after a
 * pause that grows with each try, and is left for the next launch after its last. Not at once: a
 * relay that timed out or asked us to ease off is not answered by asking again straight away, and
 * the reset row, the oldest in the queue, would be picked up again ahead of everything else.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SameSecondRetriesJvmTest {

    private val request = NegentropySynchronizeRequest(
        id = "second-1",
        purpose = GroupBackfill.SAME_SECOND_PURPOSE,
        status = "sent",
        relayURL = "wss://relay.example",
        level = 0,
        synchronizationFilter = SynchronizationFilter(
            kinds = arrayOf(GroupEvent.KIND),
            tags = mapOf("h" to listOf("a".repeat(64))),
            since = Instant.fromEpochSeconds(1_700_000_000),
            until = Instant.fromEpochSeconds(1_700_000_000),
        ),
    )

    private class Resets(private val failFirst: Int = 0) {
        var calls = 0
        suspend fun reset(@Suppress("UNUSED_PARAMETER") request: NegentropySynchronizeRequest): Boolean {
            calls++
            if (calls <= failFirst) error("disk full")
            return true
        }
    }

    @Test
    fun `an interrupted crowded second goes back to pending after its pause, not before`() = runTest {
        val resets = Resets()
        val retries = SameSecondRetries(resets::reset, delayFor = { 10.seconds * it })

        val retried = async { retries.retry(request) }
        advanceTimeBy(9.seconds)
        runCurrent()
        assertEquals(0, resets.calls, "not straight away")
        advanceTimeBy(2.seconds)
        runCurrent()

        assertTrue(retried.await())
        assertEquals(1, resets.calls)
    }

    @Test
    fun `after its last try it is left for the next launch`() = runTest {
        val resets = Resets()
        val retries = SameSecondRetries(resets::reset, delayFor = { 1.seconds }, maxAttempts = 3)

        repeat(3) { assertTrue(retries.retry(request)) }
        assertFalse(retries.retry(request))

        assertEquals(3, resets.calls)
    }

    @Test
    fun `a pause cut short by the run ending puts it back at once`() = runTest {
        val resets = Resets()
        val retries = SameSecondRetries(resets::reset, delayFor = { 60.seconds })

        val retried = async { retries.retry(request) }
        runCurrent()
        retried.cancel()
        runCurrent()

        assertEquals(1, resets.calls)
    }

    @Test
    fun `a reset that fails is tried again`() = runTest {
        val resets = Resets(failFirst = 1)
        val retries = SameSecondRetries(resets::reset, delayFor = { 1.seconds })

        assertTrue(retries.retry(request))
        assertEquals(2, resets.calls)
    }

    @Test
    fun `a worker cancelled before it ran puts its request back at once, without spending a try`() = runTest {
        val resets = Resets()
        val retries = SameSecondRetries(resets::reset, delayFor = { 1.seconds }, maxAttempts = 1)

        assertTrue(retries.releaseNow(request))
        assertTrue(retries.retry(request), "its one try is still there")

        assertEquals(2, resets.calls)
    }
}
