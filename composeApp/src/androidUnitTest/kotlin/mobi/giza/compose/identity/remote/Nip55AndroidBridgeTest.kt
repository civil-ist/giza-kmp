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
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1")
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2")
        queue.enqueue(req1)
        queue.enqueue(req2)

        // First poll dispatches req1; second poll blocks while req1 is in flight.
        assertSame(req1, queue.pollNextToLaunch())
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)
        assertNull(queue.pollNextToLaunch())

        // Completing req1 with its exact ID clears inFlight and allows req2 to launch next.
        assertSame(req1, queue.completeInFlight(responseId = "req-1"))
        assertNull(queue.inFlight)
        assertSame(req2, queue.pollNextToLaunch())
        assertSame(req2, queue.inFlight)
        assertEquals(0, queue.pendingCount)
    }

    @Test
    fun `unmatched nonblank responseId is rejected without consuming in-flight or queued requests`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1")
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2")
        queue.enqueue(req1)
        queue.enqueue(req2)
        assertSame(req1, queue.pollNextToLaunch())

        // Stale or unexpected nonblank ID must NOT fall back to FIFO or disrupt req1/req2.
        assertNull(queue.completeInFlight(responseId = "stale-999"))
        assertNull(queue.completeInFlight(responseId = "req-2"))
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // ID-less cancellation unambiguously resolves the sole in-flight request.
        assertSame(req1, queue.completeInFlight(responseId = null))
        assertSame(req2, queue.pollNextToLaunch())
    }

    @Test
    fun `launch failure, batch result, and terminal drainAll handle in-flight and queued requests cleanly`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = Nip55AndroidBridge.QueuedSigningRequest("signer-A", "req-1", "intent-1")
        val req2 = Nip55AndroidBridge.QueuedSigningRequest("signer-B", "req-2", "intent-2")
        val req3 = Nip55AndroidBridge.QueuedSigningRequest("signer-C", "req-3", "intent-3")
        queue.enqueue(req1)
        queue.enqueue(req2)
        queue.enqueue(req3)

        // Launch failure clears req1 and lets req2 launch immediately.
        assertSame(req1, queue.pollNextToLaunch())
        assertTrue(queue.clearFailedLaunch(req1))
        assertNull(queue.inFlight)
        assertSame(req2, queue.pollNextToLaunch())

        // Batch response (no top-level id, hasBatchResults=true) resolves in-flight req2.
        assertSame(req2, queue.completeInFlight(responseId = null, hasBatchResults = true))
        assertSame(req3, queue.pollNextToLaunch())

        // Terminal drain returns in-flight + remaining queued entries and empties the queue.
        val req4 = Nip55AndroidBridge.QueuedSigningRequest("signer-D", "req-4", "intent-4")
        queue.enqueue(req4)
        assertEquals(listOf(req3, req4), queue.drainAll())
        assertNull(queue.inFlight)
        assertEquals(0, queue.pendingCount)
        assertNull(queue.completeInFlight(responseId = "req-3"))
    }
}
