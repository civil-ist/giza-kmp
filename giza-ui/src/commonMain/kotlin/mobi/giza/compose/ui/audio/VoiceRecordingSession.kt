package mobi.giza.compose.ui.audio

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mobi.giza.compose.media.audio.RecordedVoice
import mobi.giza.compose.media.audio.VoiceRecording
import mobi.giza.compose.ui.platform.audio.AudioCapture
import mobi.giza.compose.ui.platform.audio.PlatformAudio

/**
 * One recording from the microphone: PCM from the capture thread into [VoiceRecording], with the
 * elapsed time and the level for the bar. docs/voice-messages.md, D4. Nothing is written to disk.
 */
class VoiceRecordingSession(private val audio: PlatformAudio) {
    data class Progress(
        val elapsedMillis: Long = 0,
        /** The last frame's peak, from 0 to 1. */
        val level: Float = 0f,
        /** The cap was reached: the recording takes nothing more and should stop (D4). */
        val full: Boolean = false,
        /** The encoder failed; what was recorded is lost. */
        val failed: Boolean = false,
        /** Something else took the microphone or the audio, a call say: stop where it is (D4). */
        val interrupted: Boolean = false,
    )

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private var capture: AudioCapture? = null
    private var recording: VoiceRecording? = null

    /** Opens the microphone and starts. False when no microphone could be opened. */
    fun start(): Boolean {
        check(capture == null) { "already recording" }
        val opened = audio.openCapture(onInterrupted = { _progress.value = _progress.value.copy(interrupted = true) }) ?: return false
        val started = runCatching { VoiceRecording(audio.codecs.encoder(opened.sampleRate)) }.getOrElse {
            opened.close()
            return false
        }
        capture = opened
        recording = started
        _progress.value = Progress()
        try {
            opened.start { pcm, count ->
                try {
                    started.write(pcm, count)
                    _progress.value = _progress.value.copy(elapsedMillis = started.elapsedMillis, level = started.level, full = started.isFull)
                } catch (e: Throwable) {
                    Logger.withTag("VoiceRecording").w("Encoding failed: ${e.message}")
                    _progress.value = _progress.value.copy(failed = true)
                }
            }
        } catch (e: Exception) {
            // A microphone another app holds can open and then refuse to start.
            Logger.withTag("VoiceRecording").w("The microphone would not start: ${e.message}")
            close()
            return false
        }
        return true
    }

    /** Stops and returns the recording, or null when there is none or it failed. */
    fun stop(): RecordedVoice? {
        val made = recording
        close()
        if (made == null || _progress.value.failed) return null
        return runCatching { made.finish() }.getOrNull()
    }

    /** Stops and throws the recording away. */
    fun cancel() {
        close()
    }

    private fun close() {
        capture?.let { runCatching { it.close() } }
        capture = null
        recording = null
    }
}
