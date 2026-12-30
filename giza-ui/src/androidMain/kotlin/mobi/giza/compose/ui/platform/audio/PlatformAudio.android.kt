package mobi.giza.compose.ui.platform.audio

import android.annotation.SuppressLint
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

private object AndroidAudio : PlatformAudio {
    override val codecs: OpusCodecs = ConcentusCodecs

    @SuppressLint("MissingPermission") // Opened only after rememberMicrophonePermission grants it.
    override fun openCapture(): AudioCapture? {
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
            return AndroidCapture(record, rate)
        }
        return null
    }

    override fun openSink(): PcmSink? = runCatching {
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
        track.play()
        AndroidSink(track, rate)
    }.onFailure { Logger.withTag("PlatformAudio").w("No audio output: ${it.message}") }.getOrNull()
}

private class AndroidCapture(private val record: AudioRecord, override val sampleRate: Int) : AudioCapture {
    @Volatile private var running = false
    private var thread: Thread? = null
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
                if (read > 0) onPcm(buffer, read) else if (read < 0) break
            }
        }, "voice-capture").apply { start() }
    }

    override fun stop() {
        running = false
        runCatching { record.stop() }
        thread?.join(1_000)
        thread = null
    }

    override fun close() {
        stop()
        effects.forEach { runCatching { it.release() } }
        record.release()
    }
}

private class AndroidSink(private val track: AudioTrack, override val sampleRate: Int) : PcmSink {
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
    }
}
