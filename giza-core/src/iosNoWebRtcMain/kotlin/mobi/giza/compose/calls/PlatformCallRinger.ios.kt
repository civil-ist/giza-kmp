package mobi.giza.compose.calls

import mobi.giza.compose.PlatformContext

/** Nothing rings on iOS until it has an engine (docs/p2p-voice-calls.md, Phase 0, check 5). */
actual fun platformCallRinger(context: PlatformContext): CallRinger = object : CallRinger {
    override suspend fun follow(calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings) = Unit
}
