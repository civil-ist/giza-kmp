package mobi.giza.compose.calls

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
    /** A group call ringing: `%1$s` is who is calling (docs/p2p-group-calls.md, Phase 4). */
    val incomingGroup: String = "%1\$s is calling",
    /** A group call under way. */
    val ongoingGroup: String = "Group call",
    /** Answering a group call that is shown quietly (G6). */
    val join: String = "Join",
) {
    /** [incomingGroup] with [caller] in it. */
    fun incomingGroupFrom(caller: String): String = incomingGroup.replace("%1\$s", caller)
}

/**
 * How a call is named where it rings and runs: the other person, or a group's name with who is
 * calling it (docs/p2p-group-calls.md, Phase 4).
 */
data class CallTitle(val title: String, val caller: String? = null)

/**
 * How this platform rings and keeps a call alive outside the app's own screens
 * (docs/p2p-voice-calls.md, D5): Android's call notification, ringtone and foreground service;
 * a sound on desktop; nothing on iOS until it has an engine. It follows [Calls.state] until cancelled.
 * A call shown quietly ([CallState.Incoming.quiet], docs/p2p-group-calls.md, G6) is shown and
 * never rung.
 */
interface CallRinger {
    suspend fun follow(calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings)
}

expect fun platformCallRinger(context: PlatformContext): CallRinger
