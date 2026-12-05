package mobi.giza.compose.nostr

import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import kotlin.test.Test
import kotlin.test.assertEquals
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

        // At 30s: selected despite trailing slash difference.
        assertEquals(
            listOf(1L),
            tracker.selectIdsToRequeue(
                failedRequests = listOf(req),
                connectedRelays = setOf("wss://relay.twentyone.ist"),
                now = t0 + 30.seconds,
            )
        )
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

            // At backoff boundary: selected.
            assertEquals(
                listOf(42L),
                tracker.selectIdsToRequeue(
                    failedRequests = listOf(req),
                    connectedRelays = connected,
                    now = failTime + delaySecs.seconds,
                ),
                "attempt ${idx + 1} did not fire at ${delaySecs}s",
            )

            // Intermediate sweep while row is in-flight (`pending`/`processing`) must not wipe attempt count.
            assertTrue(
                tracker.selectIdsToRequeue(
                    failedRequests = emptyList(),
                    connectedRelays = connected,
                    now = failTime + (delaySecs + 10).seconds,
                ).isEmpty()
            )
            assertEquals(idx + 1, tracker.attemptCount(42L))

            failTime += (delaySecs + 30).seconds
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
}
