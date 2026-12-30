package mobi.giza.compose.ui.platform.audio

/**
 * Not yet: iOS needs Opus through `AVAudioConverter`, which has not been tried on a device
 * (docs/voice-messages.md, Phase 0 check 3). Until then iOS neither records nor plays voice
 * messages; one that arrives shows as a file that can be saved.
 */
actual val platformAudio: PlatformAudio? = null

@androidx.compose.runtime.Composable
actual fun rememberPlatformAudio(): PlatformAudio? = null
