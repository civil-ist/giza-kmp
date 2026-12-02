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
    fun `dequeuePending matches by requestId across identity switch and falls back to FIFO on cancel`() {
        val queue = ArrayDeque(
            listOf(
                Nip55AndroidBridge.PendingSigningRequest(target = "signer-A", requestId = "req-1"),
                Nip55AndroidBridge.PendingSigningRequest(target = "signer-B", requestId = "req-2"),
            )
        )

        // Exact requestId match routes to the initiating signer even if out of order.
        val second = Nip55AndroidBridge.dequeuePending(queue, responseId = "req-2")
        assertEquals("signer-B", second?.target)
        assertEquals("req-2", second?.requestId)

        // Missing responseId (e.g. cancelled foreground Activity) falls back to oldest pending request.
        val first = Nip55AndroidBridge.dequeuePending(queue, responseId = null)
        assertEquals("signer-A", first?.target)
        assertEquals("req-1", first?.requestId)
        assertNull(Nip55AndroidBridge.dequeuePending(queue, responseId = null))
    }
}
