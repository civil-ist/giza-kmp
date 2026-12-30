package mobi.giza.compose.ui.audio

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.media.audio.OggOpusReader
import mobi.giza.compose.media.audio.OggOpusWriter
import mobi.giza.compose.media.audio.OpusCodecs
import mobi.giza.compose.media.audio.OpusPcmSource
import mobi.giza.compose.media.audio.RecordedVoice
import mobi.giza.compose.media.audio.TimeStretch
import mobi.giza.compose.media.audio.VoiceRecording
import mobi.giza.compose.ui.platform.audio.AudioCapture
import mobi.giza.compose.ui.platform.audio.ConcentusCodecs
import mobi.giza.compose.ui.platform.audio.PcmSink
import mobi.giza.compose.ui.platform.audio.PlatformAudio

/** docs/voice-messages.md, Phase 3: Opus through Concentus, the Ogg file, speed, and the player. */
class VoiceAudioJvmTest {

    private fun tone(seconds: Double, rate: Int, hz: Double = 220.0) =
        ShortArray((seconds * rate).toInt()) { (sin(2 * PI * hz * it / rate) * 12_000).toInt().toShort() }

    private fun record(pcm: ShortArray, rate: Int): RecordedVoice {
        val recording = VoiceRecording(ConcentusCodecs.encoder(rate))
        // In uneven chunks, as a microphone delivers them.
        var at = 0
        var step = 0
        while (at < pcm.size) {
            val count = minOf(intArrayOf(441, 960, 1700, 37)[step++ % 4], pcm.size - at)
            recording.write(pcm.copyOfRange(at, at + count))
            at += count
        }
        return recording.finish()
    }

    private fun decodeAll(bytes: ByteArray): ShortArray {
        val source = OpusPcmSource(OggOpusReader.read(bytes), ConcentusCodecs::decoder)
        val out = ArrayList<Short>()
        while (true) out += (source.read() ?: break).toList()
        return out.toShortArray()
    }

    /** Frequency from upward zero crossings in the middle of [pcm], away from the codec's ramp. */
    private fun frequency(pcm: ShortArray, rate: Int): Double {
        val from = pcm.size / 4
        val to = pcm.size * 3 / 4
        var crossings = 0
        for (i in from + 1 until to) if (pcm[i - 1] < 0 && pcm[i] >= 0) crossings++
        return crossings * rate.toDouble() / (to - from)
    }

    @Test
    fun `a recording at 48 kHz decodes to exactly its length - at its pitch`() {
        val voice = record(tone(2.0, 48_000), 48_000)
        assertEquals(2_000, voice.durationMillis)
        assertEquals(2, voice.meta.durationSeconds)
        assertTrue(voice.bytes.size in 3_000..12_000, "24 kbit/s for two seconds, was ${voice.bytes.size} bytes")

        val stream = OggOpusReader.read(voice.bytes)
        assertEquals(96_000, stream.playableSamples)
        val decoded = decodeAll(voice.bytes)
        assertEquals(96_000, decoded.size)
        assertTrue(abs(frequency(decoded, 48_000) - 220) < 5, "pitch was ${frequency(decoded, 48_000)}")
    }

    @Test
    fun `a recording from a 16 kHz microphone plays at 48 kHz for the same time`() {
        val voice = record(tone(1.5, 16_000), 16_000)
        assertEquals(1_500, voice.durationMillis)
        val decoded = decodeAll(voice.bytes)
        assertEquals(72_000, decoded.size)
        assertTrue(abs(frequency(decoded, 48_000) - 220) < 5, "pitch was ${frequency(decoded, 48_000)}")
    }

    @Test
    fun `twice the speed takes half the time - at the same pitch`() {
        val pcm = tone(3.0, 48_000, hz = 180.0)
        val stretch = TimeStretch(48_000, 2f)
        val out = ArrayList<Short>()
        pcm.asList().chunked(960).forEach { out += stretch.process(it.toShortArray()).toList() }
        out += stretch.flush().toList()
        val sped = out.toShortArray()
        assertTrue(abs(sped.size - pcm.size / 2) < pcm.size / 20, "${sped.size} samples from ${pcm.size}")
        assertTrue(abs(frequency(sped, 48_000) - 180) < 8, "pitch was ${frequency(sped, 48_000)}")

        val half = TimeStretch(48_000, 1.5f)
        val out2 = ArrayList<Short>()
        pcm.asList().chunked(960).forEach { out2 += half.process(it.toShortArray()).toList() }
        out2 += half.flush().toList()
        assertTrue(abs(out2.size - pcm.size / 1.5) < pcm.size / 20, "${out2.size} samples at 1.5x")
    }

    @Test
    fun `a seek lands where it was asked`() {
        val voice = record(tone(3.0, 48_000), 48_000)
        val source = OpusPcmSource(OggOpusReader.read(voice.bytes), ConcentusCodecs::decoder)
        source.seek(48_000)
        var rest = 0
        while (true) rest += (source.read() ?: break).size
        assertEquals(96_000, rest)
        assertEquals(144_000, source.position)
    }

    private class CollectingSink : PcmSink {
        val written = CopyOnWriteArrayList<Short>()
        override val sampleRate = 48_000
        override fun write(pcm: ShortArray, count: Int) { for (i in 0 until count) written += pcm[i] }
        override fun flush() = Unit
        override fun close() = Unit
    }

    private class FakeAudio(val sink: PcmSink) : PlatformAudio {
        override val codecs: OpusCodecs = ConcentusCodecs
        override fun openCapture(onInterrupted: () -> Unit): AudioCapture? = null
        override fun openSink(onInterrupted: () -> Unit): PcmSink = sink
    }

    @Test
    fun `the player plays a file to its end - and says so`() = runBlocking {
        val voice = record(tone(1.0, 48_000), 48_000)
        val sink = CollectingSink()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val player = VoicePlayer(FakeAudio(sink), scope)
            val finished = CompletableDeferred<String>()
            player.onFinished = { finished.complete(it) }
            player.play("a") { voice.bytes }
            assertEquals("a", withTimeout(10_000) { finished.await() })
            assertEquals(48_000, sink.written.size)
            val state = player.state.first { !it.playing }
            assertEquals(1_000, state.durationMillis)
            assertEquals(1_000, state.positionMillis)

            // Played to its end, a tap plays it again from the start, here at twice the speed.
            sink.written.clear()
            player.speed = 2f
            val again = CompletableDeferred<String>()
            player.onFinished = { again.complete(it) }
            player.play("a") { error("already loaded") }
            withTimeout(10_000) { again.await() }
            assertTrue(abs(sink.written.size - 24_000) < 2_400, "${sink.written.size} samples at 2x")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a file that is not Ogg Opus fails without playing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val player = VoicePlayer(FakeAudio(CollectingSink()), scope)
            player.play("bad") { "not audio".encodeToByteArray() }
            assertTrue(withTimeout(10_000) { player.state.first { it.failed } }.failed)
        } finally {
            scope.cancel()
        }
    }

    /** A scope like the app's, which records what would otherwise reach the thread's handler. */
    private class WatchedScope {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped += e })
    }

    @Test
    fun `a packet the decoder refuses fails the playback - nothing escapes the scope`() = runBlocking {
        // A valid table of contents (two 2.5 ms frames) over a body Concentus calls corrupt: it
        // passes the container and the packet's sample count, and fails only when decoded.
        val file = OggOpusWriter(preSkip = 0).apply { repeat(10) { add(byteArrayOf(0x81.toByte(), 0x00), 240) } }.finish()
        val source = OpusPcmSource(OggOpusReader.read(file), ConcentusCodecs::decoder)
        assertFailsWith<OggOpusReader.Malformed> { source.read() }

        val watched = WatchedScope()
        try {
            val player = VoicePlayer(FakeAudio(CollectingSink()), watched.scope)
            player.play("corrupt") { file }
            val state = withTimeout(10_000) { player.state.first { it.failed } }
            assertEquals(false, state.playing)
            assertEquals(emptyList(), watched.escaped.toList())
        } finally {
            watched.scope.cancel()
        }
    }

    @Test
    fun `an output that fails mid-file fails the playback - nothing escapes the scope`() = runBlocking {
        val voice = record(tone(1.0, 48_000), 48_000)
        val failing = object : PcmSink {
            override val sampleRate = 48_000
            override fun write(pcm: ShortArray, count: Int) = throw IllegalStateException("the output went away")
            override fun flush() = Unit
            override fun close() = Unit
        }
        val watched = WatchedScope()
        try {
            val player = VoicePlayer(FakeAudio(failing), watched.scope)
            player.play("a") { voice.bytes }
            val state = withTimeout(10_000) { player.state.first { it.failed } }
            assertEquals(false, state.playing)
            assertEquals(emptyList(), watched.escaped.toList())
        } finally {
            watched.scope.cancel()
        }
    }
}
