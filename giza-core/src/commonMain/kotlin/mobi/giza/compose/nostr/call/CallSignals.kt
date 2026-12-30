package mobi.giza.compose.nostr.call

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallAnswerEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallHangupEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallIceCandidateEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallOfferEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallRejectEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallRenegotiateEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.nostr.media.PeerSignals

/**
 * Voice calls' signalling: NIP-AC (nips#2301), as quartz writes it. docs/p2p-voice-calls.md, D1.
 *
 * The kinds are NIP-AC's and the constants quartz's; the library declares none of its own, so a
 * Giza user and an Amethyst user can call each other.
 */
object CallSignals {
    val KINDS: Set<Kind> = setOf(
        CallOfferEvent.KIND,
        CallAnswerEvent.KIND,
        CallIceCandidateEvent.KIND,
        CallHangupEvent.KIND,
        CallRejectEvent.KIND,
        CallRenegotiateEvent.KIND,
    )

    /** Every NIP-AC event travels in an ephemeral gift wrap, the kind file signals use. */
    const val WRAP_KIND: Kind = PeerSignals.WRAP_KIND

    /**
     * The `expiration` Giza adds to both layers, though NIP-AC asks for none: a relay that stores
     * the ephemeral kind anyway drops the wrap, and the inner event, with its network addresses,
     * says it is worth nothing after this. A reader that does not know the tag ignores it.
     */
    const val LIFETIME_SECONDS: Long = PeerSignals.LIFETIME_SECONDS

    /** NIP-AC: an event older than this MUST be discarded, so a reconnect cannot ring a dead call. */
    const val MAX_AGE_SECONDS: Long = 20

    /** How far ahead of this device's clock an event may say it was made. */
    const val CLOCK_SLACK_SECONDS: Long = 60

    /** A session description is a few kilobytes; anything past this is not one. */
    const val MAX_CONTENT_BYTES: Int = 64 * 1024

    /** NIP-AC's `call-id` is a UUID; this admits any short token and nothing that could be a payload. */
    private val CALL_ID = Regex("^[A-Za-z0-9-]{1,64}$")

    fun isValidCallId(callId: String): Boolean = CALL_ID.matches(callId)

    const val CALL_ID_TAG = "call-id"
    const val CALL_TYPE_TAG = "call-type"

    /**
     * The tag Giza adds to a group call's events to say which conversation it is
     * (docs/p2p-group-calls.md, G4): a hash of the room's id, never the id. NIP-AC readers ignore it.
     */
    const val ROOM_TAG = "room"

    private val ROOM_HINT = Regex("^[0-9a-f]{64}$")

    fun isValidRoomHint(hint: String): Boolean = ROOM_HINT.matches(hint)

    /** NIP-AC's content for an automatic reject while another call is under way. */
    const val BUSY = "busy"

    private val json = Json { ignoreUnknownKeys = true }

    /** An ICE candidate as NIP-AC carries it in kind 25052's content. */
    @Serializable
    data class IceCandidate(val candidate: String, val sdpMid: String? = null, val sdpMLineIndex: Int = 0)

    fun encodeCandidate(candidate: IceCandidate): String = json.encodeToString(IceCandidate.serializer(), candidate)

    fun decodeCandidate(content: String): IceCandidate? =
        runCatching { json.decodeFromString(IceCandidate.serializer(), content) }.getOrNull()
            ?.takeIf { it.candidate.isNotEmpty() && it.sdpMLineIndex >= 0 }
}

/**
 * One opened NIP-AC event: who signed it, who it names, which call, and what it carries.
 * [content] is the session description for an offer, an answer or a renegotiation, the candidate's
 * JSON for kind 25052, and a reason (`busy`, say) or nothing for a hangup or a reject.
 */
data class CallSignal(
    val eventId: HexKey,
    val type: Type,
    val sender: HexKey,
    val recipients: Set<HexKey>,
    val callId: String,
    val callType: CallType?,
    val content: String,
    val createdAt: Long,
    /** The conversation the sender says the call is in, as [mobi.giza.compose.calls.CallRooms.hintOf] makes it, or null. */
    val roomHint: String? = null,
) {
    enum class Type(val kind: Kind) {
        OFFER(CallOfferEvent.KIND),
        ANSWER(CallAnswerEvent.KIND),
        ICE_CANDIDATE(CallIceCandidateEvent.KIND),
        HANGUP(CallHangupEvent.KIND),
        REJECT(CallRejectEvent.KIND),
        RENEGOTIATE(CallRenegotiateEvent.KIND),
        ;

        companion object {
            fun of(kind: Kind): Type? = entries.firstOrNull { it.kind == kind }
        }
    }

    /** NIP-AC: more than one `p` tag on an offer makes it a group call. */
    val isGroup: Boolean get() = recipients.size > 1

    /** NIP-AC: the group is every `p`-tagged key and the author. */
    val groupMembers: Set<HexKey> get() = recipients + sender

    /** The candidate kind 25052 carries, or null for any other kind or a malformed one. */
    fun iceCandidate(): CallSignals.IceCandidate? =
        if (type == Type.ICE_CANDIDATE) CallSignals.decodeCandidate(content) else null
}
