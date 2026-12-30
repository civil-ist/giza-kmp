package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.Crypto
import mobi.giza.compose.extensions.toHex

/**
 * Who a call is placed to, from the conversation it is placed in (docs/p2p-group-calls.md, G2).
 *
 * - [Direct]: the other person of a one-to-one conversation.
 * - [Group]: some or all of a group's people, as a mesh. [roomMembers] is everyone in the room
 *   but this person -- who may be invited in later, or let in when someone else invites them
 *   (G5) -- and [invitees] is who is rung now, at most [CallRooms.MAX_MESH] − 1 of them (G3).
 */
sealed interface CallTarget {
    data class Direct(val peer: HexKey) : CallTarget

    data class Group(
        val roomId: String,
        val invitees: Set<HexKey>,
        val roomMembers: Set<HexKey> = invitees,
    ) : CallTarget
}

/**
 * The room a call belongs to, as an offer arrives (docs/p2p-group-calls.md, G4 and G6): which
 * conversation, who is in it, whether it rings or is shown quietly, and whether a call there is a
 * group call -- false for a one-to-one conversation, whose call is the call of the voice doc.
 */
data class CallRoom(
    val roomId: String,
    val members: Set<HexKey>,
    val quiet: Boolean = false,
    val group: Boolean = true,
)

/** A group call's limits and its room hint (docs/p2p-group-calls.md, G3 and G4). */
object CallRooms {
    /**
     * The most people a call holds, this person included: every one of them sends and receives
     * a stream per other person, so the mesh grows as the square (G3).
     */
    const val MAX_MESH: Int = 8

    /** A protocol constant: changing it would stop two versions agreeing on a room. */
    private const val HINT_PREFIX = "nip-ac/room-hint/v1:"

    /**
     * The `room` tag's value for [roomId]: a hash, so a reader learns nothing it did not know
     * already, and every member's device computes the same one.
     */
    fun hintOf(roomId: String): String = Crypto.sha256((HINT_PREFIX + roomId).encodeToByteArray()).toHex()
}
