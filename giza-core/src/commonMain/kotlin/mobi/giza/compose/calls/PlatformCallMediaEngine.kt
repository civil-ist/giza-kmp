package mobi.giza.compose.calls

import mobi.giza.compose.PlatformContext

/**
 * This platform's [CallMediaEngine] over its libwebrtc (docs/p2p-voice-calls.md, D2), or null
 * where the build carries none: iOS until the WebRTC binding is compiled on a Mac (Phase 0,
 * check 5). Null means the app offers no calls, not that a call fails.
 */
expect fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine?
