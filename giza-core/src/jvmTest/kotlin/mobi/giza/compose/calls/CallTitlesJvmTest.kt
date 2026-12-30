package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/** docs/p2p-group-calls.md, Phase 4: how a call is named where it rings. */
class CallTitlesJvmTest {

    private val alice = "a".repeat(64)
    private val names = mapOf(alice to "Alice")
    private val titles = mapOf("room-1" to "{Team}")

    private suspend fun titleOf(call: CallState.Active) = CallTitles.of(call, { titles[it] }, { names[it] ?: it.take(8) })

    @Test
    fun `a one-to-one call is named by the other person`() = runTest {
        assertEquals(CallTitle("Alice"), titleOf(CallState.Incoming("c", alice, CallType.VOICE)))
    }

    @Test
    fun `a group call ringing is named by the group, with who is calling`() = runTest {
        assertEquals(CallTitle("{Team}", caller = "Alice"), titleOf(CallState.Incoming("c", alice, CallType.VOICE, roomId = "room-1", group = true)))
        assertEquals(CallTitle("{Team}"), titleOf(CallState.Connected("c", alice, CallType.VOICE, outgoing = true, connectedAt = 1, roomId = "room-1", group = true)))
    }

    @Test
    fun `a group with no name is named by its caller`() = runTest {
        assertEquals(CallTitle("Alice"), titleOf(CallState.Incoming("c", alice, CallType.VOICE, roomId = "room-2", group = true)))
    }

    @Test
    fun `the group line of a call's notification has the caller in it`() {
        assertEquals("Alice is calling", CallStrings("", "", "", "", "", "").incomingGroupFrom("Alice"))
    }
}
