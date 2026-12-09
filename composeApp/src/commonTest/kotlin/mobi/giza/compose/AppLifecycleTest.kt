package mobi.giza.compose

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Visible and connected are two answers now. docs/notifications-and-background-sync.md, Phase 8. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLifecycleTest {

    @AfterTest
    fun reset() = AppLifecycle.reset()

    @Test
    fun `a phone off screen is neither visible nor connected`() {
        AppLifecycle.enteredBackground()
        assertFalse(AppLifecycle.isVisible.value)
        assertFalse(AppLifecycle.holdConnections.value)
        AppLifecycle.enteredForeground()
        assertTrue(AppLifecycle.holdConnections.value)
    }

    /** The bug Phase 0, check 1 found: minimising the desktop window closed its subscriptions. */
    @Test
    fun `a minimised desktop is not visible and stays connected`() {
        AppLifecycle.keepConnected(AppLifecycle.KEEP_DESKTOP)
        AppLifecycle.enteredBackground()
        assertFalse(AppLifecycle.isVisible.value)
        assertTrue(AppLifecycle.holdConnections.value)
    }

    @Test
    fun `a grace holds the connections until it is released`() {
        AppLifecycle.enteredBackground()
        AppLifecycle.keepConnected(AppLifecycle.KEEP_GRACE)
        assertTrue(AppLifecycle.holdConnections.value)
        AppLifecycle.release(AppLifecycle.KEEP_GRACE)
        assertFalse(AppLifecycle.holdConnections.value)
    }

    @Test
    fun `background grace holds connections continuously without flapping on background and foreground`() = runTest {
        val observed = mutableListOf<Boolean>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            AppLifecycle.holdConnections.collect { observed += it }
        }
        val coordinator = BackgroundGraceCoordinator(
            scope = this,
            graceDuration = { 25.seconds },
            runInBackgroundTask = { _, block -> block() },
        )

        // Entering background while grace applies must NOT drop holdConnections to false first.
        coordinator.enteredBackground()
        runCurrent()
        assertFalse(AppLifecycle.isVisible.value)
        assertTrue(AppLifecycle.holdConnections.value)
        assertEquals(listOf(true), observed, "enteredBackground must not flap holdConnections false -> true")

        // Quick return to foreground during grace must also keep holdConnections continuously true.
        advanceTimeBy(5.seconds)
        coordinator.enteredForeground()
        runCurrent()
        assertTrue(AppLifecycle.isVisible.value)
        assertTrue(AppLifecycle.holdConnections.value)
        assertEquals(listOf(true), observed, "quick enteredForeground must not flap holdConnections")

        // Re-entering background holds for full 25s, then drops cleanly to false once grace expires.
        coordinator.enteredBackground()
        runCurrent()
        advanceTimeBy(24.seconds)
        runCurrent()
        assertTrue(AppLifecycle.holdConnections.value)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertFalse(AppLifecycle.holdConnections.value)

        collectJob.cancel()
    }

    @Test
    fun `repeated enteredBackground does not let an earlier cancelled grace job release the newer hold`() = runTest {
        val coordinator = BackgroundGraceCoordinator(
            scope = this,
            graceDuration = { 10.seconds },
            runInBackgroundTask = { _, block -> block() },
        )

        coordinator.enteredBackground()
        advanceTimeBy(5.seconds)
        runCurrent()
        // Re-entered background refreshes the grace window without the cancelled gen-1 releasing KEEP_GRACE.
        coordinator.enteredBackground()
        runCurrent()
        assertTrue(AppLifecycle.holdConnections.value)

        advanceTimeBy(9.seconds)
        runCurrent()
        assertTrue(AppLifecycle.holdConnections.value, "newer 10s grace must still be held")

        advanceTimeBy(2.seconds)
        runCurrent()
        assertFalse(AppLifecycle.holdConnections.value)
    }
}
