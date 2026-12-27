package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable

/** Asking the platform for the microphone, before a voice call (docs/p2p-voice-calls.md, D5). */
interface MicrophonePermission {
    /** Calls [then] with whether the microphone may be used, asking first where the platform asks. */
    fun request(then: (Boolean) -> Unit)
}

@Composable
expect fun rememberMicrophonePermission(): MicrophonePermission

/** Whether a call can choose between earpiece and speaker here: a phone can, a desktop cannot. */
expect val callAudioRoutesAvailable: Boolean
