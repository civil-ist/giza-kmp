package mobi.giza.compose.calls

import mobi.giza.compose.PlatformContext

/**
 * No engine on iOS yet: the binding to stasel's WebRTC xcframework needs a Mac to compile
 * (docs/p2p-voice-calls.md, Phase 0, check 5), so the app offers no calls there until it lands.
 */
actual fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine? = null
