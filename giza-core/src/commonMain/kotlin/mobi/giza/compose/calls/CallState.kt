package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType

/**
 * Where a call is: NIP-AC's state machine (nips#2301), for a call between two people or a group
 * call's mesh. docs/p2p-voice-calls.md, D6, and docs/p2p-group-calls.md, G2. Every state but
 * [Idle] names the call and the person it is with.
 */
sealed interface CallState {
    data object Idle : CallState

    sealed interface Active : CallState {
        val callId: String

        /**
         * The person the call is with: in a one-to-one call, the other person; in a group call,
         * the caller of one that rang here, or the first person this side called.
         */
        val peer: HexKey
        val callType: CallType

        /** Everyone in the call but this person, and where each of them is (G2). */
        val participants: Map<HexKey, ParticipantState>

        /** The conversation the call belongs to, when one is known. */
        val roomId: String?

        /** Whether this is a group call: a mesh, shown with the group's title (G2). */
        val group: Boolean
    }

    /** This side sent an offer and is waiting for an answer. */
    data class Offering(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        override val participants: Map<HexKey, ParticipantState> = mapOf(peer to ParticipantState.RINGING),
        override val roomId: String? = null,
        override val group: Boolean = false,
    ) : Active

    /**
     * An offer arrived and this device is ringing. [quiet] is a call shown without a ringtone: a
     * group call in a muted room, or with group calls set not to ring (G6).
     */
    data class Incoming(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        override val participants: Map<HexKey, ParticipantState> = mapOf(peer to ParticipantState.RINGING),
        override val roomId: String? = null,
        override val group: Boolean = false,
        val quiet: Boolean = false,
    ) : Active

    /** Offer and answer are exchanged; ICE is finding a path. */
    data class Connecting(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        val outgoing: Boolean,
        override val participants: Map<HexKey, ParticipantState> = mapOf(peer to ParticipantState.CONNECTING),
        override val roomId: String? = null,
        override val group: Boolean = false,
    ) : Active

    /** Audio flows, with at least one person. [connectedAt] is in epoch seconds. */
    data class Connected(
        override val callId: String,
        override val peer: HexKey,
        override val callType: CallType,
        val outgoing: Boolean,
        val connectedAt: Long,
        override val participants: Map<HexKey, ParticipantState> = mapOf(peer to ParticipantState.CONNECTED),
        override val roomId: String? = null,
        override val group: Boolean = false,
    ) : Active

    /** The call is over; shown briefly, then [Idle]. */
    data class Ended(
        val callId: String,
        val peer: HexKey,
        val reason: EndReason,
        val roomId: String? = null,
        val group: Boolean = false,
    ) : CallState
}

/** Where one person in a call is, as this device sees it (docs/p2p-group-calls.md, G2). */
enum class ParticipantState {
    /** Named in the call; nothing heard from them yet. */
    INVITED,

    /** An offer between this device and them waits for an answer: either side's. */
    RINGING,

    /** They answered the call; this device has no connection with them yet. */
    JOINED,

    /** Offer and answer are exchanged with them; ICE is finding a path. */
    CONNECTING,

    /** Audio flows with them. */
    CONNECTED,

    /** They declined. */
    DECLINED,

    /** They were in another call. */
    BUSY,

    /** They did not answer in time. */
    NO_ANSWER,

    /** They hung up, or left the group. */
    LEFT,

    /** ICE found no path to them. */
    UNREACHABLE,
    ;

    /** Whether they are still, or may yet be, in the call. */
    val live: Boolean get() = this == INVITED || this == RINGING || this == JOINED || this == CONNECTING || this == CONNECTED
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
 * [joined] is who audio flowed with, in a group call (docs/p2p-group-calls.md, G8).
 */
data class CallRecord(
    val callId: String,
    val peer: HexKey,
    val callType: CallType,
    val outgoing: Boolean,
    val startedAt: Long,
    val durationSeconds: Long?,
    val reason: EndReason,
    val roomId: String? = null,
    val group: Boolean = false,
    val caller: HexKey? = null,
    val joined: Set<HexKey> = emptySet(),
)
