package mobi.giza.compose.media.audio

import mobi.giza.compose.nostr.media.voice.VoiceNoteMeta

/** A finished recording: the Ogg Opus file and what its message says about it. */
class RecordedVoice(val bytes: ByteArray, val durationMillis: Long, val meta: VoiceNoteMeta)

/**
 * A recording being made: PCM in, Opus packets into Ogg pages, a peak per frame for the waveform.
 * docs/voice-messages.md, D3 and D4. Nothing here touches the disk; the whole file is held in
 * memory, under 3 MB at the cap.
 *
 * Not thread-safe: feed it from the one thread the microphone delivers on, and finish it there or
 * after that thread has stopped.
 */
class VoiceRecording(private val encoder: OpusEncoder) {
    val sampleRate: Int = encoder.sampleRate
    private val frameSize = sampleRate / FRAMES_PER_SECOND
    private val preSkip = (encoder.lookahead.toLong() * OggOpus.GRANULE_RATE / sampleRate).toInt()
    private val writer = OggOpusWriter(preSkip = preSkip, inputSampleRate = sampleRate)
    private var encodedSamples = 0L
    private val frame = ShortArray(frameSize)
    private var filled = 0
    private val peaks = ArrayList<Float>()
    private var finished = false

    /** Samples recorded so far, at [sampleRate]. */
    var recordedSamples: Long = 0
        private set

    val elapsedMillis: Long get() = recordedSamples * 1000 / sampleRate

    /** Whether the recording has reached the cap (D4) and takes nothing more. */
    val isFull: Boolean get() = recordedSamples >= CAP_SECONDS * sampleRate

    /** The peak of the last whole frame, from 0 to 1, for the live level. */
    var level: Float = 0f
        private set

    init {
        require(sampleRate == 48_000 || sampleRate == 24_000 || sampleRate == 16_000 || sampleRate == 12_000 || sampleRate == 8_000) {
            "Opus takes 8, 12, 16, 24 or 48 kHz, not $sampleRate"
        }
    }

    /** Adds [count] mono samples. Past the cap they are dropped. */
    fun write(pcm: ShortArray, count: Int = pcm.size) {
        check(!finished) { "this recording is finished" }
        var at = 0
        while (at < count && !isFull) {
            val take = minOf(frameSize - filled, count - at)
            pcm.copyInto(frame, filled, at, at + take)
            filled += take
            at += take
            recordedSamples += take
            if (filled == frameSize) encodeFrame()
        }
    }

    private fun encodeFrame() {
        val peak = Waveform.peakOf(frame)
        peaks += peak
        level = peak
        writer.add(encoder.encode(frame), PACKET_SAMPLES)
        encodedSamples += PACKET_SAMPLES
        filled = 0
    }

    /** The file, with the last partial frame padded with silence and trimmed off again by the granule. */
    fun finish(): RecordedVoice {
        check(!finished) { "this recording is finished" }
        if (filled > 0) {
            frame.fill(0, filled)
            encodeFrame()
        }
        // The encoder runs its lookahead behind the input, so the last of the recording is still
        // inside it: silence pushes it out, and the granule trims the silence off again.
        val recorded48k = recordedSamples * OggOpus.GRANULE_RATE / sampleRate
        frame.fill(0)
        while (encodedSamples < recorded48k + preSkip) {
            writer.add(encoder.encode(frame), PACKET_SAMPLES)
            encodedSamples += PACKET_SAMPLES
        }
        finished = true
        val bytes = writer.finish(recordedSamples = recorded48k)
        val durationMillis = elapsedMillis
        return RecordedVoice(bytes, durationMillis, VoiceNoteMeta.of(durationMillis, Waveform.fromPeaks(peaks, VoiceNoteMeta.WAVEFORM_SLICES)))
    }

    companion object {
        const val FRAMES_PER_SECOND = 50

        /** A 20 ms packet's length at 48 kHz, whatever rate the encoder was fed. */
        private const val PACKET_SAMPLES = OggOpus.GRANULE_RATE / FRAMES_PER_SECOND

        /** Shorter than this is thrown away, as in Signal (D4). */
        const val MIN_MILLIS = 1_000L

        private const val CAP_SECONDS = VoiceNoteMeta.MAX_RECORDING_SECONDS.toLong()
    }
}
