package mobi.giza.compose.mesh.engine

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The radio's hand-off to the engine: control is never lost, data is bounded, old sessions are fenced (review of #223). */
class RadioEventQueueJvmTest {
    @Test
    fun `a flood of frames before a slow collector loses no link event, and keeps their order`() = runTest {
        val q = RadioEventQueue(maxPendingData = 16)
        val expected = ArrayList<RadioEvent>()
        repeat(50) { i ->
            val up = RadioEvent.LinkUp("l$i", device = "d$i")
            q.control(up)
            expected += up
            repeat(100) { q.offerIfRoom(RadioEvent.Received("l$i", byteArrayOf(i.toByte()))) }
            val down = RadioEvent.LinkDown("l$i")
            q.control(down)
            expected += down
        }
        // Only now does anyone read: 100 control events and the 16 frames that were admitted.
        val got = q.events.take(expected.size + 16).toList()
        assertEquals(expected, got.filter { it !is RadioEvent.Received })
        assertEquals(16, got.count { it is RadioEvent.Received })
        assertEquals(0, q.pendingData)
    }

    @Test
    fun `room is counted from admission, so frames held elsewhere count too, and come back on release`() {
        val q = RadioEventQueue(maxPendingData = 2)
        assertTrue(q.admit())
        assertTrue(q.admit())
        assertFalse(q.admit(), "two frames on their way already")
        q.release()
        assertTrue(q.admit())
    }

    @Test
    fun `nothing from the session before reaches the next one`() = runTest {
        val q = RadioEventQueue()
        q.control(RadioEvent.LinkUp("old", device = "a"))
        q.offerIfRoom(RadioEvent.Received("old", byteArrayOf(1)))
        q.newGeneration()
        val fresh = RadioEvent.LinkUp("old", device = "a") // the same handle, reused
        q.control(fresh)
        assertEquals(listOf<RadioEvent>(fresh), q.events.take(1).toList())
        assertEquals(0, q.pendingData, "the stale frame's room came back")
    }
}
