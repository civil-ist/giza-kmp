package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType

/**
 * Where a call is: NIP-AC's state machine (nips#2301), for a call between two people.
 * docs/p2p-voice-calls.md, D6. Every state but [Idle] names the call and the other person.
 */
sealed interface CallState {
    data object Idle : CallState

    sealed interface Active : CallState {
        val callId: String
        val peer: HexKey
        val callType: CallType
    }

    /** This side sent an offer and is waiting for an answer. */
    data class Offering(override val callId: String, override val peer: HexKey, override val callType: CallType) : Active

    /** An offer arrived and this device is ringing. */
    data class Incoming(override val callId: String, override val peer: HexKey, override val callType: CallType) : Active

    /** Offer and answer are exchanged; ICE is finding a path. */
    data class Connecting(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        val outgoing: Boolean,
    ) : Active

    /** Audio flows. [connectedAt] is in epoch seconds. */
    data class Connected(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        val outgoing: Boolean,
        val connectedAt: Long,
    ) : Active

    /** The call is over; shown briefly, then [Idle]. */
    data class Ended(val callId: String, val peer: HexKey, val reason: EndReason) : CallState
}

enum class EndReason {
    /** This side hung up, or cancelled before an answer. */
    HANGUP,

    /** The other side hung up, or cancelled while this side rang. */
    PEER_HANGUP,

    /** This side declined. */
    REJECTED,

    /** The other side declined. */
    PEER_REJECTED,

    /** The other side was already in a call, and said so. */
    PEER_BUSY,

    /** Nobody answered within the ringing timeout; for the person called, a missed call. */
    TIMEOUT,

    /** Another of this person's devices answered. */
    ANSWERED_ELSEWHERE,

    /** Another of this person's devices declined. */
    REJECTED_ELSEWHERE,

    /** ICE found no path: with STUN only, the usual case is two carrier NATs (D4). */
    CONNECTION_FAILED,

    /** The platform refused the microphone, or WebRTC failed to make a description. */
    ERROR,
}

/**
 * What a finished call leaves behind: the line it puts in the chat, stored on this device only
 * (docs/p2p-voice-calls.md, D7). [durationSeconds] is null for a call that never connected.
 */
data class CallRecord(
    val callId: String,
    val peer: HexKey,
    val callType: CallType,
    val outgoing: Boolean,
    val startedAt: Long,
    val durationSeconds: Long?,
    val reason: EndReason,
)
