package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** No runtime prompt here: the system asks, if at all, when the microphone first opens. */
@Composable
actual fun rememberMicrophonePermission(): MicrophonePermission = remember {
    object : MicrophonePermission {
        override fun request(then: (Boolean) -> Unit) = then(true)
    }
}

actual val callAudioRoutesAvailable: Boolean = false
