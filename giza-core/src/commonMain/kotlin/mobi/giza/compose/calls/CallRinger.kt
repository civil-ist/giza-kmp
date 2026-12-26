package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.PlatformContext

/**
 * The words a call's notifications are made of, from the layer that draws the app
 * (PresentationServices; the engine reads no catalogue). docs/p2p-voice-calls.md, D5 and D8.
 */
data class CallStrings(
    val channelName: String,
    val incoming: String,
    val ongoing: String,
    val answer: String,
    val decline: String,
    val hangUp: String,
)

/**
 * How this platform rings and keeps a call alive outside the app's own screens
 * (docs/p2p-voice-calls.md, D5): Android's call notification, ringtone and foreground service;
 * a sound on desktop; nothing on iOS until it has an engine. It follows [Calls.state] until cancelled.
 */
interface CallRinger {
    suspend fun follow(calls: Calls, nameOf: suspend (HexKey) -> String, strings: suspend () -> CallStrings)
}

expect fun platformCallRinger(context: PlatformContext): CallRinger
