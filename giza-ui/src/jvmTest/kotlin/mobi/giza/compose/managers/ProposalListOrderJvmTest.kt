package mobi.giza.compose.managers

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * A room's proposal list is the same list on every member's device.
 *
 * The desktop round-robin run (docs/frost-round-robin-regression.md, F2) opened
 * Bob's list on #25, Carol's on #41 -- and on #13 from the same snapshot -- and
 * Dave's on #02. A receiver dated its session by when the proposal arrived, to
 * the second, and fifty arrive inside two; SQLite leaves ties in no particular
 * order. "The newest twenty" was a different twenty on every device.
 */
class ProposalListOrderJvmTest {
    private val group = OneOnlineGroup()

    @AfterTest
    fun close() = group.close()

    @Test
    fun `every member's list is the same list, whatever order the proposals arrived in`() = runBlocking {
        group.open()
        val (alice, bob, carol) = Triple(group[0], group[1], group[2])

        group.visit(alice) {
            group.proposeEach(alice, 1..50)
            emptyList()
        }
        group.visit(bob)
        // Newest first, as a relay hands a backlog back.
        group.visit(carol, deliver = { it.reversed() })

        suspend fun listOn(device: OneOnlineGroup.Device) = group.sessions(device).map { it.id }

        assertEquals(50, listOn(alice).size)
        assertEquals(listOn(alice), listOn(bob), "Bob's list")
        assertEquals(listOn(alice), listOn(carol), "Carol's list")
    }
}
