package mobi.giza.compose.ui.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import mobi.giza.compose.ui.audio.VoiceRecorder.Effect
import mobi.giza.compose.ui.audio.VoiceRecorder.Event
import mobi.giza.compose.ui.audio.VoiceRecorder.State
import mobi.giza.compose.ui.audio.VoiceRecorder.Transition

/** docs/voice-messages.md, D4: every gesture from every state. */
class VoiceRecorderJvmTest {

    private fun reduce(state: State, event: Event, elapsed: Long = 5_000) = VoiceRecorder.reduce(state, event, elapsed)

    @Test
    fun `hold to record - release to send`() {
        assertEquals(Transition(State.Holding(), Effect.Start), reduce(State.Idle, Event.Press))
        assertEquals(Transition(State.Idle, Effect.StopAndSend), reduce(State.Holding(), Event.Release))
    }

    @Test
    fun `a tap or a recording under a second is thrown away with the hint`() {
        assertEquals(Transition(State.Idle, Effect.StopAndHint), reduce(State.Holding(), Event.Release, elapsed = 200))
        assertEquals(Transition(State.Idle, Effect.StopAndHint), reduce(State.Holding(), Event.Release, elapsed = 999))
        assertEquals(Transition(State.Idle, Effect.StopAndSend), reduce(State.Holding(), Event.Release, elapsed = 1_000))
        assertEquals(Transition(State.Idle, Effect.StopAndHint), reduce(State.Locked, Event.Send, elapsed = 500))
    }

    @Test
    fun `sliding toward the start cancels - sliding up locks`() {
        assertEquals(Transition(State.Holding(0.5f, 0.2f)), reduce(State.Holding(), Event.Drag(0.5f, 0.2f)))
        assertEquals(Transition(State.Holding(0f, 0f)), reduce(State.Holding(), Event.Drag(-0.4f, -2f)))
        assertEquals(Transition(State.Idle, Effect.StopAndDiscard), reduce(State.Holding(), Event.Drag(1f, 0f)))
        assertEquals(Transition(State.Locked), reduce(State.Holding(), Event.Drag(0.1f, 1.2f)))
        // Once locked, lifting the finger sends nothing.
        assertEquals(Transition(State.Locked), reduce(State.Locked, Event.Release))
        assertEquals(Transition(State.Locked), reduce(State.Locked, Event.Drag(2f, 2f)))
    }

    @Test
    fun `a click records hands-free`() {
        assertEquals(Transition(State.Locked, Effect.Start), reduce(State.Idle, Event.Click))
    }

    @Test
    fun `locked - stop makes a draft - delete discards - send sends`() {
        assertEquals(Transition(State.Draft, Effect.StopToDraft), reduce(State.Locked, Event.Stop))
        assertEquals(Transition(State.Idle, Effect.StopAndDiscard), reduce(State.Locked, Event.Delete))
        assertEquals(Transition(State.Idle, Effect.StopAndSend), reduce(State.Locked, Event.Send))
        assertEquals(Transition(State.Idle, Effect.StopAndDiscard), reduce(State.Locked, Event.Stop, elapsed = 300))
    }

    @Test
    fun `a draft is sent or deleted - and nothing else changes it`() {
        assertEquals(Transition(State.Idle, Effect.SendDraft), reduce(State.Draft, Event.Send))
        assertEquals(Transition(State.Idle, Effect.DiscardDraft), reduce(State.Draft, Event.Delete))
        listOf(Event.Press, Event.Click, Event.Release, Event.Stop, Event.Interrupted, Event.Drag(1f, 1f)).forEach {
            assertEquals(Transition(State.Draft), reduce(State.Draft, it), "$it")
        }
    }

    @Test
    fun `an interruption keeps what was recorded as a draft - unless it is too short`() {
        assertEquals(Transition(State.Draft, Effect.StopToDraft), reduce(State.Holding(), Event.Interrupted))
        assertEquals(Transition(State.Draft, Effect.StopToDraft), reduce(State.Locked, Event.Interrupted))
        assertEquals(Transition(State.Idle, Effect.StopAndDiscard), reduce(State.Holding(), Event.Interrupted, elapsed = 400))
        assertEquals(Transition(State.Idle), reduce(State.Idle, Event.Interrupted))
    }

    @Test
    fun `idle ignores everything but a press or a click`() {
        listOf(Event.Release, Event.Stop, Event.Send, Event.Delete, Event.Drag(1f, 1f)).forEach {
            assertEquals(Transition(State.Idle), reduce(State.Idle, it), "$it")
        }
    }
}
