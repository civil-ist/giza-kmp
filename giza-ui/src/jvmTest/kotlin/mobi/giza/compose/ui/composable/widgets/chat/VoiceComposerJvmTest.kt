package mobi.giza.compose.ui.composable.widgets.chat

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import mobi.giza.compose.media.audio.OpusCodecs
import mobi.giza.compose.media.audio.RecordedVoice
import mobi.giza.compose.ui.audio.VoiceRecorder.Event
import mobi.giza.compose.ui.audio.VoiceRecorder.State
import mobi.giza.compose.ui.platform.audio.AudioCapture
import mobi.giza.compose.ui.platform.audio.ConcentusCodecs
import mobi.giza.compose.ui.platform.audio.PcmSink
import mobi.giza.compose.ui.platform.audio.PlatformAudio

/**
 * docs/voice-messages.md, D4: what [VoiceComposer] does with a recording that is not sent. The
 * reducer's transitions are [mobi.giza.compose.ui.audio.VoiceRecorderJvmTest]'s; these are the
 * effects carried out around a send that fails.
 */
class VoiceComposerJvmTest {

    /** A microphone that delivers a second and a half of tone the moment it starts. */
    private class InstantCapture : AudioCapture {
        override val sampleRate = 48_000

        override fun start(onPcm: (pcm: ShortArray, count: Int) -> Unit) {
            val pcm = ShortArray(960) { 0 }
            repeat(75) { frame ->
                for (i in pcm.indices) pcm[i] = (sin(2 * PI * 220 * (frame * 960 + i) / 48_000) * 8_000).toInt().toShort()
                onPcm(pcm, pcm.size)
            }
        }

        override fun stop() = Unit
        override fun close() = Unit
    }

    private object Audio : PlatformAudio {
        override val codecs: OpusCodecs = ConcentusCodecs
        override fun openCapture(onInterrupted: () -> Unit): AudioCapture = InstantCapture()
        override fun openSink(onInterrupted: () -> Unit): PcmSink? = null
    }

    private val problems = mutableListOf<VoiceComposer.Problem>()

    private fun composer(
        busy: () -> Boolean = { false },
        send: (RecordedVoice, (String?) -> Unit) -> Unit,
    ) = VoiceComposer(
        audio = Audio,
        // Unconfined, so the progress the recording reports is the composer's before the next line.
        scope = CoroutineScope(Dispatchers.Unconfined),
        send = send,
        isBusy = busy,
        onProblem = { problems += it },
        onFeedback = {},
    )

    @Test
    fun `a send refused at once brings the recording back as a draft - released or locked`() {
        val sent = mutableListOf<RecordedVoice>()
        val voice = composer { recorded, done ->
            sent += recorded
            done("no one to send it to")
        }

        voice.dispatch(Event.Press)
        assertTrue(voice.state is State.Holding)
        voice.dispatch(Event.Release)
        assertEquals(State.Draft, voice.state)
        assertSame(sent.single(), voice.draft)
        assertTrue(problems.single() is VoiceComposer.Problem.NotSent)

        // Sending the draft, refused again: the same recording, still a draft.
        voice.dispatch(Event.Send)
        assertEquals(State.Draft, voice.state)
        assertEquals(2, sent.size)
        assertSame(sent[0], sent[1])
        assertSame(sent[1], voice.draft)
    }

    @Test
    fun `a send refused during the next recording comes back once that one is done`() {
        val callbacks = mutableListOf<Pair<RecordedVoice, (String?) -> Unit>>()
        val voice = composer { recorded, done -> callbacks += recorded to done }

        voice.dispatch(Event.Press)
        voice.dispatch(Event.Release)
        assertEquals(State.Idle, voice.state)
        val (first, refuse) = callbacks.single()

        // A second recording is under way when the first is refused: it waits.
        voice.dispatch(Event.Press)
        refuse("the relay said no")
        assertTrue(voice.state is State.Holding)
        assertNull(voice.draft)

        // The second is let go; the first comes back.
        voice.dispatch(Event.Release)
        assertEquals(2, callbacks.size)
        assertEquals(State.Draft, voice.state)
        assertSame(first, voice.draft)
    }
}
