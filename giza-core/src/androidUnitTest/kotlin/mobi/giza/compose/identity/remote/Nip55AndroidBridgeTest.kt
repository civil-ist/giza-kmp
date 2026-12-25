package mobi.giza.compose.identity.remote

import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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
    fun `SingleFlightLoginSlot enforces foreground single-flight and generation-isolated completion`() {
        val slot = Nip55AndroidBridge.SingleFlightLoginSlot()

        // Requires a foreground (STARTED) Activity at dispatch time.
        assertFailsWith<IllegalStateException> {
            slot.tryStart(hasForegroundActivity = false)
        }
        assertNull(slot.active)

        val first = slot.tryStart(hasForegroundActivity = true)
        assertSame(first, slot.active)

        // Overlapping connect() must be rejected without overwriting or cancelling the active login.
        assertFailsWith<IllegalStateException> {
            slot.tryStart(hasForegroundActivity = true)
        }
        assertSame(first, slot.active)
        assertFalse(first.deferred.isCancelled)

        // Stale/wrong generation result cannot complete the active login.
        assertNull(slot.complete(generation = first.generation + 99L))
        assertSame(first, slot.active)

        // Matching generation resolves and frees the slot; next login gets a distinct generation + key.
        assertSame(first, slot.complete(generation = first.generation))
        assertNull(slot.active)

        val second = slot.tryStart(hasForegroundActivity = true)
        assertNotEquals(first.generation, second.generation)
        assertNotEquals(first.registryKey, second.registryKey)

        // Late result from generation 1 cannot resolve generation 2.
        assertNull(slot.complete(generation = first.generation))
        assertSame(second, slot.active)

        // clearIfMatching only clears the matching request and frees the slot cleanly.
        assertFalse(slot.clearIfMatching(first))
        assertSame(second, slot.active)
        assertTrue(slot.clearIfMatching(second))
        assertNull(slot.active)
    }

    @Test
    fun `cancelPendingLogin clears matching login and dispatches launcher unregister without touching stale generations`() {
        val fakeLauncher = object : ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: ActivityOptionsCompat?) = Unit
            override fun unregister() = Unit
            override val contract: ActivityResultContract<Intent, *> = ActivityResultContracts.StartActivityForResult()
        }
        val deferred = CompletableDeferred<RemoteSignerConfig>()
        val active = requireNotNull(
            Nip55AndroidBridge.installStateForTest(
                owner = FakeOwner(),
                loginDeferred = deferred,
                loginLauncher = fakeLauncher,
            )
        )

        val unregistered = mutableListOf<ActivityResultLauncher<Intent>>()
        val stale = Nip55AndroidBridge.PendingLoginRequest(
            generation = active.generation + 10L,
            deferred = CompletableDeferred(),
        )

        // Cancelling a stale/non-matching request must leave the active login and launcher intact.
        assertFalse(Nip55AndroidBridge.cancelPendingLogin(stale, unregister = { unregistered += it }))
        assertTrue(unregistered.isEmpty())
        assertSame(deferred, Nip55AndroidBridge.pendingLoginForTest())

        // Cancelling the matching active login clears the slot and invokes the unregister callback once.
        assertTrue(Nip55AndroidBridge.cancelPendingLogin(active, unregister = { unregistered += it }))
        assertEquals(listOf<ActivityResultLauncher<Intent>>(fakeLauncher), unregistered)
        assertNull(Nip55AndroidBridge.pendingLoginForTest())

        // Second cancellation is a no-op.
        assertFalse(Nip55AndroidBridge.cancelPendingLogin(active, unregister = { unregistered += it }))
        assertEquals(1, unregistered.size)
    }

    @Test
    fun `single-flight queue serializes concurrent signing requests with distinct generations`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = queue.enqueue("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = queue.enqueue("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        assertNotEquals(req1.generation, req2.generation)
        assertNotEquals(req1.registryKey, req2.registryKey)

        val poll1 = queue.advanceAndPollNext(nowMs = 0L, canLaunch = true)
        assertTrue(poll1.expired.isEmpty())
        assertSame(req1, poll1.nextToLaunch)
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // While req1 is still live, polling does not launch req2.
        val pollBlocked = queue.advanceAndPollNext(nowMs = 10_000L, canLaunch = true)
        assertTrue(pollBlocked.expired.isEmpty())
        assertNull(pollBlocked.nextToLaunch)

        // Completing req1 with its exact generation + ID clears inFlight and allows req2 to launch next.
        assertSame(req1, queue.completeInFlight(generation = req1.generation, responseId = "req-1"))
        assertNull(queue.inFlight)
        val poll2 = queue.advanceAndPollNext(nowMs = 10_500L, canLaunch = true)
        assertTrue(poll2.expired.isEmpty())
        assertSame(req2, poll2.nextToLaunch)
        assertSame(req2, queue.inFlight)
        assertEquals(0, queue.pendingCount)
    }

    @Test
    fun `watchdog eviction isolates late ID-less cancellations and defers next launch until foreground`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = queue.enqueue("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2Expired = queue.enqueue("signer-B", "req-2", "intent-2", deadlineMs = 30_000L)
        val req3Live = queue.enqueue("signer-C", "req-3", "intent-3", deadlineMs = 45_000L)

        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L, canLaunch = true).nextToLaunch)

        // At req1's 30s deadline while external signer is still covering Giza (canLaunch = false):
        // req1 AND already-expired req2 are evicted, while live req3 waits safely instead of colliding.
        val bgEviction = queue.advanceAndPollNext(nowMs = 30_000L, canLaunch = false)
        assertEquals(listOf(req1, req2Expired), bgEviction.expired)
        assertNull(bgEviction.nextToLaunch)
        assertNull(queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // Giza returns to foreground (onStart -> canLaunch = true): req3 launches on its own generation.
        val fgPoll = queue.advanceAndPollNext(nowMs = 31_000L, canLaunch = true)
        assertTrue(fgPoll.expired.isEmpty())
        assertSame(req3Live, fgPoll.nextToLaunch)
        assertSame(req3Live, queue.inFlight)

        // A late ID-less cancellation or late response from evicted req1's generation MUST NOT affect req3!
        assertNull(queue.completeInFlight(generation = req1.generation, responseId = null))
        assertNull(queue.completeInFlight(generation = req1.generation, responseId = "req-1"))
        assertNull(queue.completeInFlight(generation = req1.generation, responseId = "req-3"))
        assertSame(req3Live, queue.inFlight)

        // Only req3's own generation can complete req3.
        assertSame(req3Live, queue.completeInFlight(generation = req3Live.generation, responseId = "req-3"))
        assertNull(queue.inFlight)

        // Fresh request launches immediately (queue is unblocked).
        val req4 = queue.enqueue("signer-D", "req-4", "intent-4", deadlineMs = 80_000L)
        val poll4 = queue.advanceAndPollNext(nowMs = 50_000L, canLaunch = true)
        assertTrue(poll4.expired.isEmpty())
        assertSame(req4, poll4.nextToLaunch)
    }

    @Test
    fun `strict response ID and batch validation rejects unmatched IDs even when active requestId is null`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = queue.enqueue("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = queue.enqueue("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L, canLaunch = true).nextToLaunch)

        // Unmatched single IDs and batch payloads missing req-1 are rejected without disturbing queue.
        assertNull(queue.completeInFlight(generation = req1.generation, responseId = "stale-999"))
        assertNull(queue.completeInFlight(generation = req1.generation, responseId = "req-2"))
        assertNull(
            queue.completeInFlight(
                generation = req1.generation,
                responseId = null,
                hasBatchPayload = true,
                batchResponseIds = emptySet(),
            )
        )
        assertNull(
            queue.completeInFlight(
                generation = req1.generation,
                responseId = null,
                hasBatchPayload = true,
                batchResponseIds = setOf("req-2"),
            )
        )
        assertSame(req1, queue.inFlight)
        assertEquals(1, queue.pendingCount)

        // Batch payload containing req-1 resolves req-1 on matching generation.
        assertSame(
            req1,
            queue.completeInFlight(
                generation = req1.generation,
                responseId = null,
                hasBatchPayload = true,
                batchResponseIds = setOf("other", "req-1"),
            ),
        )

        // Active request with null requestId must reject any nonblank responseId and any batch payload,
        // accepting only an ID-less cancellation on its own generation.
        queue.drainAll()
        val idLess = queue.enqueue("signer-Z", null, "intent-z", deadlineMs = 60_000L)
        assertSame(idLess, queue.advanceAndPollNext(nowMs = 0L, canLaunch = true).nextToLaunch)
        assertNull(queue.completeInFlight(generation = idLess.generation, responseId = "unexpected-id"))
        assertNull(
            queue.completeInFlight(
                generation = idLess.generation,
                responseId = null,
                hasBatchPayload = true,
                batchResponseIds = setOf("any"),
            )
        )
        assertSame(idLess, queue.inFlight)
        assertSame(idLess, queue.completeInFlight(generation = idLess.generation, responseId = null, hasBatchPayload = false))
    }

    @Test
    fun `launch failure and terminal drainAll handle in-flight and queued requests cleanly`() {
        val queue = Nip55AndroidBridge.SingleFlightSigningQueue<String, String>()
        val req1 = queue.enqueue("signer-A", "req-1", "intent-1", deadlineMs = 30_000L)
        val req2 = queue.enqueue("signer-B", "req-2", "intent-2", deadlineMs = 35_000L)
        val req3 = queue.enqueue("signer-C", "req-3", "intent-3", deadlineMs = 40_000L)

        // Launch failure clears req1 and lets req2 launch immediately.
        assertSame(req1, queue.advanceAndPollNext(nowMs = 0L, canLaunch = true).nextToLaunch)
        assertTrue(queue.clearFailedLaunch(req1))
        assertNull(queue.inFlight)
        assertSame(req2, queue.advanceAndPollNext(nowMs = 1_000L, canLaunch = true).nextToLaunch)

        // Terminal drain returns in-flight + remaining queued entries and empties the queue.
        assertEquals(listOf(req2, req3), queue.drainAll())
        assertNull(queue.inFlight)
        assertEquals(0, queue.pendingCount)
        assertNull(queue.completeInFlight(generation = req2.generation, responseId = "req-2"))
    }
}
