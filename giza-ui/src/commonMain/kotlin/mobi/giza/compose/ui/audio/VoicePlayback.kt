package mobi.giza.compose.ui.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import mobi.giza.compose.ui.platform.audio.platformAudio

/**
 * The one player for the app (docs/voice-messages.md, D6): starting one voice message pauses
 * whatever else was playing, the composer's draft included. It outlives any screen, so a message
 * keeps playing while its bubble scrolls away. Null where the platform cannot play (iOS, for now).
 */
object VoicePlayback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val player: VoicePlayer? by lazy { platformAudio?.let { VoicePlayer(it, scope) } }

    /** The key the composer's draft plays under. */
    const val DRAFT_KEY = "voice-draft"

    /** The key an attachment plays under: its message and its place in it. */
    fun keyOf(attachment: mobi.giza.compose.database.model.ChatAttachment): String =
        attachment.messageEventId + ":" + attachment.position

    /**
     * The voice messages whose bubbles are on screen now, so the chat can show a small player for
     * one that plays after its bubble has scrolled away (D6).
     */
    val visibleKeys = androidx.compose.runtime.mutableStateMapOf<String, Int>()

    fun shown(key: String) {
        visibleKeys[key] = (visibleKeys[key] ?: 0) + 1
    }

    fun hidden(key: String) {
        val count = (visibleKeys[key] ?: 1) - 1
        if (count <= 0) visibleKeys.remove(key) else visibleKeys[key] = count
    }

    /**
     * Waveforms worked out on this device, for audio that came without one, by key: decoding a
     * file is not something to do again each time its bubble scrolls back.
     */
    private val decodedWaveforms = LinkedHashMap<String, DecodedAudio>()

    class DecodedAudio(val waveform: List<Int>, val durationMillis: Long)

    fun decoded(key: String): DecodedAudio? = decodedWaveforms[key]

    fun remember(key: String, audio: DecodedAudio) {
        decodedWaveforms[key] = audio
        while (decodedWaveforms.size > 64) decodedWaveforms.remove(decodedWaveforms.keys.first())
    }
}
