package mobi.giza.compose.identity.remote

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

class Nip55AndroidBridgeTest {

    private class FakeOwner : LifecycleOwner {
        override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @AfterTest
    fun tearDown() {
        Nip55AndroidBridge.installStateForTest(owner = null, loginDeferred = null)
    }

    @Test
    fun `configuration change preserves pendingLogin while unbinding old Activity`() {
        val owner = FakeOwner()
        val deferred = CompletableDeferred<RemoteSignerConfig>()
        Nip55AndroidBridge.installStateForTest(owner = owner, loginDeferred = deferred)

        Nip55AndroidBridge.handleOwnerDestroyed(owner, isChangingConfigurations = true)

        assertNull(Nip55AndroidBridge.boundOwnerForTest())
        assertSame(deferred, Nip55AndroidBridge.pendingLoginForTest())
        assertFalse(deferred.isCompleted)
        assertFalse(deferred.isCancelled)
    }

    @Test
    fun `terminal Activity destroy cancels pendingLogin`() {
        val owner = FakeOwner()
        val deferred = CompletableDeferred<RemoteSignerConfig>()
        Nip55AndroidBridge.installStateForTest(owner = owner, loginDeferred = deferred)

        Nip55AndroidBridge.handleOwnerDestroyed(owner, isChangingConfigurations = false)

        assertNull(Nip55AndroidBridge.boundOwnerForTest())
        assertNull(Nip55AndroidBridge.pendingLoginForTest())
        assertTrue(deferred.isCancelled)
    }

    @Test
    fun `stale Activity destroy after rebind does not disturb new owner or pendingLogin`() {
        val oldOwner = FakeOwner()
        val newOwner = FakeOwner()
        val deferred = CompletableDeferred<RemoteSignerConfig>()
        Nip55AndroidBridge.installStateForTest(owner = newOwner, loginDeferred = deferred)

        Nip55AndroidBridge.handleOwnerDestroyed(oldOwner, isChangingConfigurations = false)

        assertSame(newOwner, Nip55AndroidBridge.boundOwnerForTest())
        assertSame(deferred, Nip55AndroidBridge.pendingLoginForTest())
        assertFalse(deferred.isCancelled)
    }

    @Test
    fun `single-flight queue serializes concurrent signing requests and advances on completion`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        queue.enqueue(req1)
        queue.enqueue(req2)

        val poll1 = queue.advanceAndPollNext(nowMs = 0L)
        assertTrue(poll1.expired.isEmpty())
        assertSame(req1, poll1.nextToLaunch)
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // While req1 is still live, polling does not launch req2.
        val pollBlocked = queue.advanceAndPollNext(nowMs = 10_000L)
        assertTrue(pollBlocked.expired.isEmpty())
        assertNull(pollBlocked.nextToLaunch)

        // Completing req1 with its exact ID clears inFlight and allows req2 to launch next.
        assertSame(req1, queue.completeInFlight(responseId = "req-1"))
        assertNull(queue.inFlight)
        val poll2 = queue.advanceAndPollNext(nowMs = 10_500L)
        assertTrue(poll2.expired.isEmpty())
        assertSame(req2, poll2.nextToLaunch)
        assertSame(req2, queue.inFlight)
        assertEquals(0, queue.pendingCount)
    }

    @Test
    fun `timed-out in-flight and expired queued entries are evicted so queue never wedges`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2Expired = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2", deadlineMs = 30_000L)
        val req3Live = Nip55AndroidBridge.QueuedSigningRequest("signer-C", "req-3", "intent-3", deadlineMs = 45_000L)
        queue.enqueue(req1)
        queue.enqueue(req2Expired)
        queue.enqueue(req3Live)

        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L).nextToLaunch)

        // At req1's 30s deadline: req1 AND already-expired req2 are evicted; live req3 launches immediately.
        val recovery = queue.advanceAndPollNext(nowMs = 30_000L)
        assertEquals(listOf(req1, req2Expired), recovery.expired)
        assertSame(req3Live, recovery.nextToLaunch)
        assertSame(req3Live, queue.inFlight)
        assertEquals(0, queue.pendingCount)

        // If req3 also times out with nothing queued, evictExpired clears inFlight cleanly.
        assertEquals(listOf(req3Live), queue.evictExpired(nowMs = 45_000L))
        assertNull(queue.inFlight)

        // Subsequent fresh request launches immediately (queue is unblocked).
        val req4 = Nip55AndroidBridge.QueuedSigningRequest("signer-D", "req-4", "intent-4", deadlineMs = 80_000L)
        queue.enqueue(req4)
        val poll4 = queue.advanceAndPollNext(nowMs = 50_000L)
        assertTrue(poll4.expired.isEmpty())
        assertSame(req4, poll4.nextToLaunch)
    }

    @Test
    fun `strict response ID and batch validation rejects unmatched IDs even when active requestId is null`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        queue.enqueue(req1)
        queue.enqueue(req2)
        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L).nextToLaunch)

        // Unmatched single IDs and batch payloads missing req-1 are rejected without disturbing queue.
        assertNull(queue.completeInFlight(responseId = "stale-999"))
        assertNull(queue.completeInFlight(responseId = "req-2"))
        assertNull(queue.completeInFlight(responseId = null, hasBatchPayload = true, batchResponseIds = emptySet()))
        assertNull(queue.completeInFlight(responseId = null, hasBatchPayload = true, batchResponseIds = setOf("req-2")))
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // Batch payload containing req-1 resolves req-1.
        assertSame(
            req1,
            queue.completeInFlight(responseId = null, hasBatchPayload = true, batchResponseIds = setOf("other", "req-1")),
        )

        // Active request with null requestId must reject any nonblank responseId and any batch payload,
        // accepting only an ID-less cancellation.
        val idLess = Nip55AndroidBridge.QueuedSigningRequest("signer-Z", null, "intent-z", deadlineMs = 60_000L)
        queue.drainAll()
        queue.enqueue(idLess)
        assertSame(idLess, queue.advanceAndPollNext(nowMs = 0L).nextToLaunch)
        assertNull(queue.completeInFlight(responseId = "unexpected-id"))
        assertNull(queue.completeInFlight(responseId = null, hasBatchPayload = true, batchResponseIds = setOf("any")))
        assertSame(idLess, queue.inFlight)
        assertSame(idLess, queue.completeInFlight(responseId = null, hasBatchPayload = false))
    }

    @Test
    fun `launch failure and terminal drainAll handle in-flight and queued requests cleanly`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        val req3 = Nip55AndroidBridge.QueuedSigningRequest("signer-C", "req-3", "intent-3", deadlineMs = 40_000L)
        queue.enqueue(req1)
        queue.enqueue(req2)
        queue.enqueue(req3)

        // Launch failure clears req1 and lets req2 launch immediately.
        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L).nextToLaunch)
        assertTrue(queue.clearFailedLaunch(req1))
        assertNull(queue.inFlight)
        assertSame(req2, queue.advanceAndPollNext(nowMs = 1_000L).nextToLaunch)

        // Terminal drain returns in-flight + remaining queued entries and empties the queue.
        assertEquals(listOf(req2, req3), queue.drainAll())
        assertNull(queue.inFlight)
        assertEquals(0, queue.pendingCount)
        assertNull(queue.completeInFlight(responseId = "req-2"))
    }
}
