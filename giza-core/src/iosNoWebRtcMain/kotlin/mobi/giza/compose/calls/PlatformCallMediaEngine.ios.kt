package mobi.giza.compose.calls

import mobi.giza.compose.PlatformContext

/**
 * No engine in an iOS build without WebRTC: the binding to stasel's xcframework is compiled only
 * with `-Pgiza.ios.webrtc=true` (docs/p2p-voice-calls.md, iOS), so the app offers no calls here.
 */
actual fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine? = null
