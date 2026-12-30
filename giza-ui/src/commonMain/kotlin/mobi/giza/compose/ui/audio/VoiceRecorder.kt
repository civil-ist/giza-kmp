package mobi.giza.compose.ui.audio

import mobi.giza.compose.media.audio.VoiceRecording

/**
 * The composer's recording gestures, as Signal has them, written as a pure reducer from what the
 * person does to what the recorder should do. docs/voice-messages.md, D4.
 *
 * Holding the microphone records; letting go sends; sliding toward the start edge cancels; sliding
 * up locks, so the finger can lift; stop, in lock mode, makes a draft to listen to before sending.
 * A recording under a second is thrown away with a hint, which is also what a tap shows.
 */
object VoiceRecorder {

    sealed interface State {
        /** Nothing is being recorded; the composer is as it was. */
        data object Idle : State

        /**
         * Recording with the finger down. [cancelProgress] and [lockProgress] run from 0 to 1 as
         * the finger slides toward cancelling or locking.
         */
        data class Holding(val cancelProgress: Float = 0f, val lockProgress: Float = 0f) : State

        /** Recording hands-free, after sliding up, a click on the desktop, or with a screen reader. */
        data object Locked : State

        /** Stopped, waiting to be heard, sent or deleted. */
        data object Draft : State
    }

    sealed interface Event {
        /** The finger went down on the microphone. */
        data object Press : Event

        /** A click with no gesture to follow: the desktop's pointer, or a screen reader's double tap. */
        data object Click : Event

        /** The finger moved: each fraction is how far toward its threshold it has gone, unbounded. */
        data class Drag(val towardCancel: Float, val towardLock: Float) : Event

        /** The finger came up. */
        data object Release : Event

        data object Stop : Event
        data object Send : Event
        data object Delete : Event

        /**
         * Something else needs the microphone or the screen: the app went to the background, a call
         * began, or the cap was reached. What was recorded becomes a draft (D4).
         */
        data object Interrupted : Event
    }

    /** What the recorder has to do to follow a transition. */
    enum class Effect {
        None,

        /** Open the microphone and begin. */
        Start,

        /** Stop, and send what was recorded. */
        StopAndSend,

        /** Stop and keep it as a draft. */
        StopToDraft,

        /** Stop and throw it away; the person cancelled. */
        StopAndDiscard,

        /** Stop and throw it away, and show "Hold to record, release to send". */
        StopAndHint,

        /** Send the draft. */
        SendDraft,

        /** Throw the draft away. */
        DiscardDraft,
    }

    data class Transition(val state: State, val effect: Effect = Effect.None)

    /** Past this much of the bar's width toward the start edge, the recording is cancelled. */
    const val CANCEL_FRACTION = 1f / 3f

    /**
     * The next state for [event] in [state], where [elapsedMillis] is how long the recording has
     * run. An event that means nothing in a state leaves it as it is.
     */
    fun reduce(state: State, event: Event, elapsedMillis: Long): Transition = when (state) {
        State.Idle -> when (event) {
            Event.Press -> Transition(State.Holding(), Effect.Start)
            Event.Click -> Transition(State.Locked, Effect.Start)
            else -> Transition(state)
        }
        is State.Holding -> when (event) {
            is Event.Drag -> when {
                event.towardCancel >= 1f -> Transition(State.Idle, Effect.StopAndDiscard)
                event.towardLock >= 1f -> Transition(State.Locked)
                else -> Transition(State.Holding(event.towardCancel.coerceIn(0f, 1f), event.towardLock.coerceIn(0f, 1f)))
            }
            Event.Release -> if (elapsedMillis < VoiceRecording.MIN_MILLIS) {
                Transition(State.Idle, Effect.StopAndHint)
            } else {
                Transition(State.Idle, Effect.StopAndSend)
            }
            Event.Interrupted -> afterInterruption(elapsedMillis)
            else -> Transition(state)
        }
        State.Locked -> when (event) {
            Event.Send -> if (elapsedMillis < VoiceRecording.MIN_MILLIS) {
                Transition(State.Idle, Effect.StopAndHint)
            } else {
                Transition(State.Idle, Effect.StopAndSend)
            }
            Event.Stop, Event.Interrupted -> afterInterruption(elapsedMillis)
            Event.Delete -> Transition(State.Idle, Effect.StopAndDiscard)
            else -> Transition(state)
        }
        State.Draft -> when (event) {
            Event.Send -> Transition(State.Idle, Effect.SendDraft)
            Event.Delete -> Transition(State.Idle, Effect.DiscardDraft)
            else -> Transition(state)
        }
    }

    private fun afterInterruption(elapsedMillis: Long): Transition =
        if (elapsedMillis < VoiceRecording.MIN_MILLIS) {
            Transition(State.Idle, Effect.StopAndDiscard)
        } else {
            Transition(State.Draft, Effect.StopToDraft)
        }
}
