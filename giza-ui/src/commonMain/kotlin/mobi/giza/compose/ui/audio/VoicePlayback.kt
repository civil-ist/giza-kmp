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
}
