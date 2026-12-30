package mobi.giza.compose.ui.platform.audio

import mobi.giza.compose.media.audio.OpusCodecs

/**
 * A microphone delivering mono 16-bit PCM in 20 ms-ish chunks, from its own thread.
 * docs/voice-messages.md, D3.
 */
interface AudioCapture : AutoCloseable {
    /** 48 kHz, or 16 kHz where the microphone offers nothing better. */
    val sampleRate: Int

    /** Starts delivering; [onPcm] is called on the capture thread with a buffer it may not keep. */
    fun start(onPcm: (pcm: ShortArray, count: Int) -> Unit)

    /** Stops delivering and returns once the capture thread will call [start]'s callback no more. */
    fun stop()
}

/** Where decoded PCM goes to be heard: mono, 16-bit, at [sampleRate]. */
interface PcmSink : AutoCloseable {
    val sampleRate: Int

    /** Blocks until [count] samples are queued to play. */
    fun write(pcm: ShortArray, count: Int = pcm.size)

    /** Drops what is queued and not yet heard. */
    fun flush()
}

/** What a platform offers for voice messages; null where it offers nothing yet (iOS, D3). */
interface PlatformAudio {
    val codecs: OpusCodecs

    /**
     * A microphone, once the permission is granted; null when none can be opened. [onInterrupted]
     * is called when something else takes the microphone or the audio, a phone call say (D4).
     */
    fun openCapture(onInterrupted: () -> Unit = {}): AudioCapture?

    /**
     * The speaker or headphones at 48 kHz; null when no output can be opened. [onInterrupted] is
     * called when playback should pause: the audio focus went elsewhere, or the headphones came
     * out (D6).
     */
    fun openSink(onInterrupted: () -> Unit = {}): PcmSink?
}

/** This platform's audio for voice messages, or null where it cannot record or play them. */
expect val platformAudio: PlatformAudio?

/**
 * [platformAudio], from a composition: on Android this hands it the application's context, which
 * the audio focus and the headphones' broadcast need.
 */
@androidx.compose.runtime.Composable
expect fun rememberPlatformAudio(): PlatformAudio?
