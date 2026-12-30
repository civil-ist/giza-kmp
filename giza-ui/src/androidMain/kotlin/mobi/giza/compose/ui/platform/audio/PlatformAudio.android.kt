package mobi.giza.compose.ui.platform.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import co.touchlab.kermit.Logger
import mobi.giza.compose.media.audio.OpusCodecs

/**
 * Android records through `AudioRecord` and plays through `AudioTrack`, with Concentus for Opus
 * (docs/voice-messages.md, D3): `MediaCodec`'s Opus encoder needs API 29, and Giza runs from 26.
 */
actual val platformAudio: PlatformAudio? = AndroidAudio

@Composable
actual fun rememberPlatformAudio(): PlatformAudio? {
    val context = LocalContext.current.applicationContext
    if (AndroidAudio.context == null) AndroidAudio.context = context
    return AndroidAudio
}

private object AndroidAudio : PlatformAudio {
    override val codecs: OpusCodecs = ConcentusCodecs

    /** The application's, for the audio focus and the headphones' broadcast; null until a screen hands it over. */
    @Volatile var context: Context? = null

    @SuppressLint("MissingPermission") // Opened only after rememberMicrophonePermission grants it.
    override fun openCapture(onInterrupted: () -> Unit): AudioCapture? {
        for (rate in intArrayOf(48_000, 16_000)) {
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) continue
            val record = runCatching {
                AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, rate / 5 * 2))
            }.getOrNull() ?: continue
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                continue
            }
            // Music pauses while a voice message is recorded; a call taking the audio stops it (D4).
            // Refused focus means something else, a call say, holds the audio: record nothing.
            val focus = context?.let { AudioFocus(it, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE, onInterrupted) }
            if (focus != null && !focus.request()) {
                Logger.withTag("PlatformAudio").w("Audio focus refused; not recording")
                record.release()
                return null
            }
            return AndroidCapture(record, rate, focus, onInterrupted)
        }
        return null
    }

    override fun openSink(onInterrupted: () -> Unit): PcmSink? = runCatching {
        val rate = 48_000
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimum, rate / 10 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val focus = context?.let { AudioFocus(it, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, onInterrupted) }
        if (focus != null && !focus.request()) {
            track.release()
            throw IllegalStateException("audio focus refused")
        }
        try {
            track.play()
        } catch (e: Exception) {
            // Focus taken and no output to use it: give both back.
            track.release()
            focus?.abandon()
            throw e
        }
        AndroidSink(track, rate, focus, context?.let { BecomingNoisy(it, onInterrupted) })
    }.onFailure { Logger.withTag("PlatformAudio").w("No audio output: ${it.message}") }.getOrNull()
}

private class AndroidCapture(
    private val record: AudioRecord,
    override val sampleRate: Int,
    private val focus: AudioFocus?,
    private val onInterrupted: () -> Unit,
) : AudioCapture {
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Held while [start]'s callback runs, so [stop] returns only once it can run no more. */
    private val delivering = Any()
    private val effects = listOfNotNull(
        if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull() else null,
        if (AutomaticGainControl.isAvailable()) runCatching { AutomaticGainControl.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull() else null,
    )

    override fun start(onPcm: (ShortArray, Int) -> Unit) {
        check(thread == null) { "already started" }
        running = true
        record.startRecording()
        thread = Thread({
            val buffer = ShortArray(sampleRate / 50)
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read < 0) break
                if (read > 0) synchronized(delivering) { if (running) onPcm(buffer, read) }
            }
            // The microphone failed under a recording nobody stopped: stop where it is (D4).
            if (running) onInterrupted()
        }, "voice-capture").apply { start() }
    }

    override fun stop() {
        synchronized(delivering) { running = false }
        runCatching { record.stop() }
        thread?.join(1_000)
        thread = null
    }

    override fun close() {
        stop()
        effects.forEach { runCatching { it.release() } }
        record.release()
        focus?.abandon()
    }
}

private class AndroidSink(
    private val track: AudioTrack,
    override val sampleRate: Int,
    private val focus: AudioFocus?,
    private val noisy: BecomingNoisy?,
) : PcmSink {
    override fun write(pcm: ShortArray, count: Int) {
        var at = 0
        while (at < count) {
            val written = track.write(pcm, at, count - at)
            if (written <= 0) return
            at += written
        }
    }

    override fun flush() {
        track.pause()
        track.flush()
        track.play()
    }

    override fun close() {
        runCatching { track.pause() }
        runCatching { track.flush() }
        track.release()
        focus?.abandon()
        noisy?.close()
    }
}

/** Speech's audio focus: [onLost] when another app or a call takes it, or asks us to duck. */
private class AudioFocus(context: Context, gain: Int, private val onLost: () -> Unit) {
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val request = AudioFocusRequest.Builder(gain)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        // Speech under someone else's sound is not heard; pause rather than duck.
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
            ) {
                onLost()
            }
        }
        .build()

    /** False when another app or a call holds the audio and will not let it go. */
    fun request(): Boolean = try {
        manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_FAILED
    } catch (e: Exception) {
        // No focus to be had is not something else holding it: go ahead, and say so.
        Logger.withTag("PlatformAudio").w("Audio focus could not be requested: ${e.message}")
        true
    }

    fun abandon() {
        runCatching { manager.abandonAudioFocusRequest(request) }
    }
}

/** The headphones came out: pause, so a voice message does not carry on out loud (D6). */
private class BecomingNoisy(private val context: Context, onNoisy: () -> Unit) {
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onNoisy()
        }
    }

    init {
        runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    fun close() {
        runCatching { context.unregisterReceiver(receiver) }
    }
}
