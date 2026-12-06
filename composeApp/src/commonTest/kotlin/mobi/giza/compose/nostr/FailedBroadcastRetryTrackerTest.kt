package mobi.giza.compose.nostr

import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class FailedBroadcastRetryTrackerTest {

    private val t0 = Instant.fromEpochSeconds(1_700_000_000)

    private fun request(
        id: Long,
        status: String = BroadcastStatus.FAILED,
        relayURL: String = "wss://relay.twentyone.ist/",
        updatedAt: Instant = t0,
    ) = BroadcastNostrEventRequest(
        id = id,
        nostrEventId = id.toString().padStart(64, '0'),
        status = status,
        relayURL = relayURL,
        createdAt = t0,
        updatedAt = updatedAt,
    )

    @Test
    fun `matches connected relays across trailing slash differences and enforces base backoff`() {
        val tracker = FailedBroadcastRetryTracker()
        val req = request(id = 1, relayURL = "wss://relay.twentyone.ist/", updatedAt = t0)

        // Before 30s base delay elapses: not yet eligible.
        assertTrue(
            tracker.selectIdsToRequeue(
                failedRequests = listOf(req),
                connectedRelays = setOf("wss://relay.twentyone.ist"),
                now = t0 + 29.seconds,
            ).isEmpty()
        )

        // At 30s: selected despite trailing slash difference; attempt count increments on recordRequeued.
        val at30 = t0 + 30.seconds
        val selected = tracker.selectIdsToRequeue(
            failedRequests = listOf(req),
            connectedRelays = setOf("wss://relay.twentyone.ist"),
            now = at30,
        )
        assertEquals(listOf(1L), selected)
        assertEquals(0, tracker.attemptCount(1L), "selection alone must not consume attempts before DB requeue")

        tracker.recordRequeued(selected, at30)
        assertEquals(1, tracker.attemptCount(1L))
    }

    @Test
    fun `skips disconnected relays and non-failed statuses`() {
        val tracker = FailedBroadcastRetryTracker()
        val requests = listOf(
            request(id = 1, status = BroadcastStatus.FAILED, relayURL = "wss://offline.example/"),
            request(id = 2, status = BroadcastStatus.PROCESSING, relayURL = "wss://online.example/"),
            request(id = 3, status = BroadcastStatus.REJECTED, relayURL = "wss://online.example/"),
            request(id = 4, status = BroadcastStatus.PUBLISHED, relayURL = "wss://online.example/"),
            request(id = 5, status = BroadcastStatus.PENDING, relayURL = "wss://online.example/"),
        )

        val selected = tracker.selectIdsToRequeue(
            failedRequests = requests,
            connectedRelays = setOf("wss://online.example"),
            now = t0 + 120.seconds,
        )

        assertTrue(selected.isEmpty())
    }

    @Test
    fun `applies exponential backoff, preserves attempt count while in flight, and caps at maxAttempts`() {
        val tracker = FailedBroadcastRetryTracker(maxAttempts = 6)
        val connected = setOf("wss://relay.twentyone.ist")
        val expectedDelays = listOf(30L, 60L, 120L, 240L, 480L, 600L)
        var failTime = t0

        expectedDelays.forEachIndexed { idx, delaySecs ->
            val req = request(id = 42, updatedAt = failTime)

            // One second before backoff expires: not selected.
            assertTrue(
                tracker.selectIdsToRequeue(
                    failedRequests = listOf(req),
                    connectedRelays = connected,
                    now = failTime + (delaySecs - 1).seconds,
                ).isEmpty(),
                "attempt ${idx + 1} fired too early",
            )

            // At backoff boundary: selected and recorded.
            val retryTime = failTime + delaySecs.seconds
            val selected = tracker.selectIdsToRequeue(
                failedRequests = listOf(req),
                connectedRelays = connected,
                now = retryTime,
            )
            assertEquals(listOf(42L), selected, "attempt ${idx + 1} did not fire at ${delaySecs}s")
            tracker.recordRequeued(selected, retryTime)

            // Intermediate sweep while row is in-flight (`pending`/`processing`) must not wipe attempt count.
            assertTrue(
                tracker.selectIdsToRequeue(
                    failedRequests = emptyList(),
                    connectedRelays = connected,
                    now = retryTime + 10.seconds,
                ).isEmpty()
            )
            assertEquals(idx + 1, tracker.attemptCount(42L))

            failTime = retryTime + 30.seconds
        }

        // 7th retry is suppressed once maxAttempts is reached.
        val exhausted = request(id = 42, updatedAt = failTime)
        assertTrue(
            tracker.selectIdsToRequeue(
                failedRequests = listOf(exhausted),
                connectedRelays = connected,
                reconnectedRelays = connected,
                now = failTime + 3_600.seconds,
            ).isEmpty(),
            "exhausted row must not exceed maxAttempts even on reconnect",
        )

        // Clearing on terminal outcome resets tracking cleanly.
        tracker.clear(42L)
        assertEquals(0, tracker.attemptCount(42L))
    }

    @Test
    fun `reconnect retries after short cooldown instead of waiting for full backoff`() {
        val tracker = FailedBroadcastRetryTracker()
        val req = request(id = 7, relayURL = "wss://relay.twentyone.ist/", updatedAt = t0)

        // Immediately after failure (< 5s reconnect cooldown): suppressed.
        assertTrue(
            tracker.selectIdsToRequeue(
                failedRequests = listOf(req),
                connectedRelays = setOf("wss://relay.twentyone.ist"),
                reconnectedRelays = setOf("wss://relay.twentyone.ist"),
                now = t0 + 4.seconds,
            ).isEmpty()
        )

        // At 5s reconnect cooldown: selected without waiting 30s.
        assertEquals(
            listOf(7L),
            tracker.selectIdsToRequeue(
                failedRequests = listOf(req),
                connectedRelays = setOf("wss://relay.twentyone.ist"),
                reconnectedRelays = setOf("wss://relay.twentyone.ist"),
                now = t0 + 5.seconds,
            )
        )
    }

    @Test
    fun `exhausted rows are never evicted or restarted when maxTrackedIds capacity is reached`() {
        val tracker = FailedBroadcastRetryTracker(
            maxAttempts = 1,
            maxTrackedIds = 2,
            staleEntryTtl = 120.seconds,
        )
        val connected = setOf("wss://relay.twentyone.ist")
        val r1 = request(id = 1, updatedAt = t0)
        val r2 = request(id = 2, updatedAt = t0)
        val r3 = request(id = 3, updatedAt = t0)

        val t1 = t0 + 30.seconds
        val firstBatch = tracker.selectIdsToRequeue(
            failedRequests = listOf(r1, r2, r3),
            connectedRelays = connected,
            now = t1,
        )
        // Capacity is 2, so r1 and r2 are tracked; r3 fails closed.
        assertEquals(listOf(1L, 2L), firstBatch)
        tracker.recordRequeued(firstBatch, t1)

        // Even well past staleEntryTtl, active exhausted rows r1 and r2 stay pinned and are never restarted.
        val t2 = t1 + 300.seconds
        val secondBatch = tracker.selectIdsToRequeue(
            failedRequests = listOf(r1, r2, r3),
            connectedRelays = connected,
            reconnectedRelays = connected,
            now = t2,
        )
        assertTrue(secondBatch.isEmpty(), "exhausted rows must never be evicted to restart their budget")
        assertEquals(1, tracker.attemptCount(1L))
        assertEquals(1, tracker.attemptCount(2L))

        // Once r2 leaves the failed set (e.g. reconciled via echo) and ages past staleEntryTtl, its slot frees up for r3.
        val t3 = t2 + 120.seconds
        val thirdBatch = tracker.selectIdsToRequeue(
            failedRequests = listOf(r1, r3),
            connectedRelays = connected,
            now = t3,
        )
        assertEquals(listOf(3L), thirdBatch)
        assertEquals(1, tracker.attemptCount(1L), "r1 remains exhausted while still failed")
    }

    @Test
    fun `Low-3 - normalizedRelayComparisonKey preserves ws vs wss scheme and normalizes case and slashes`() {
        assertEquals(
            "wss://relay.twentyone.ist",
            normalizedRelayComparisonKey("WSS://Relay.TwentyOne.IST///"),
        )
        assertEquals(
            "wss://relay.twentyone.ist",
            normalizedRelayComparisonKey("https://Relay.TwentyOne.IST/"),
        )
        assertEquals(
            "ws://relay.twentyone.ist",
            normalizedRelayComparisonKey("WS://Relay.TwentyOne.IST/"),
        )
        assertNotEquals(
            normalizedRelayComparisonKey("ws://relay.twentyone.ist/"),
            normalizedRelayComparisonKey("wss://relay.twentyone.ist/"),
            "ws:// and wss:// must never collide onto the same comparison key",
        )

        // Failed request targeting ws:// must not match a connected wss:// relay of the same host.
        val tracker = FailedBroadcastRetryTracker()
        val wsReq = request(id = 10, relayURL = "ws://relay.twentyone.ist/", updatedAt = t0)
        val wssReq = request(id = 11, relayURL = "WSS://Relay.TwentyOne.IST///", updatedAt = t0)
        val selected = tracker.selectIdsToRequeue(
            failedRequests = listOf(wsReq, wssReq),
            connectedRelays = setOf("wss://relay.twentyone.ist"),
            now = t0 + 30.seconds,
        )
        assertEquals(listOf(11L), selected)
    }

    @Test
    fun `Low-4 - inFlightRequestIds prevents staleEntryTtl from resetting attempt counts for long-running retries`() {
        val tracker = FailedBroadcastRetryTracker(
            maxAttempts = 2,
            staleEntryTtl = 120.seconds,
        )
        val connected = setOf("wss://relay.twentyone.ist")
        val req = request(id = 99, updatedAt = t0)

        val t1 = t0 + 30.seconds
        val first = tracker.selectIdsToRequeue(
            failedRequests = listOf(req),
            connectedRelays = connected,
            now = t1,
        )
        assertEquals(listOf(99L), first)
        tracker.recordRequeued(first, t1)
        assertEquals(1, tracker.attemptCount(99L))

        // Row remains pending/processing beyond staleEntryTtl (e.g. backlog or OS suspension).
        val t2 = t1 + 180.seconds
        assertTrue(
            tracker.selectIdsToRequeue(
                failedRequests = emptyList(),
                connectedRelays = connected,
                now = t2,
                inFlightRequestIds = setOf(99L),
            ).isEmpty()
        )
        assertEquals(1, tracker.attemptCount(99L), "in-flight row must keep its attempt count past staleEntryTtl")

        // Even another 180s later while still in-flight, attempt count is still preserved.
        val t3 = t2 + 180.seconds
        tracker.selectIdsToRequeue(
            failedRequests = emptyList(),
            connectedRelays = connected,
            now = t3,
            inFlightRequestIds = setOf(99L),
        )
        assertEquals(1, tracker.attemptCount(99L))

        // Explicit clear (as delivered via terminalBroadcastRequestIds on echo/publish) frees immediately.
        tracker.clear(99L)
        assertEquals(0, tracker.attemptCount(99L))
    }
}
