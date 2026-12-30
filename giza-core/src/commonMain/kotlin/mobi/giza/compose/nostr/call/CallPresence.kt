package mobi.giza.compose.nostr.call

import com.vitorpamplona.quartz.nip01Core.core.Kind

/**
 * Who is in a Marmot group's call, said to the group (docs/p2p-group-calls.md, Phase 7).
 *
 * NIP-AC lets someone already in a call invite a member; it has no way for a member who was not
 * rung, or who declined, to see the call and join it. So each Giza device in a group call says, as
 * an application message in the group's room, that it joined -- and later that it left. A member
 * who sees a call with people in it can join it: their device offers to each of them, and each
 * lets in a member of the call's room (G5). Marmot rooms only: in a NIP-17 room it would be a
 * stored, written message to everyone. Other clients never see it as anything.
 */
object CallPresence {
    /** The first free kind after the device group's block, in the library's band (docs/kind-registry.md). */
    const val KIND: Kind = 30436

    const val STATUS_TAG = "status"
    const val JOINED = "joined"
    const val LEFT = "left"

    /** A presence older than this says nothing about a call now: the device may have died in it. */
    const val MAX_AGE_SECONDS: Long = 4 * 60 * 60

    /** One device's word about one call. */
    data class Notice(val callId: String, val joined: Boolean)

    fun tagsFor(notice: Notice): Array<Array<String>> {
        require(CallSignals.isValidCallId(notice.callId)) { "not a call id: ${notice.callId}" }
        return arrayOf(
            arrayOf(CallSignals.CALL_ID_TAG, notice.callId),
            arrayOf(STATUS_TAG, if (notice.joined) JOINED else LEFT),
        )
    }

    /** The notice [tags] carry, or null for one with no single well-formed call id and status. */
    fun parse(tags: Array<Array<String>>): Notice? {
        val callId = tags.singleOrNull { it.size >= 2 && it[0] == CallSignals.CALL_ID_TAG }?.get(1) ?: return null
        if (!CallSignals.isValidCallId(callId)) return null
        val status = tags.singleOrNull { it.size >= 2 && it[0] == STATUS_TAG }?.get(1) ?: return null
        return when (status) {
            JOINED -> Notice(callId, joined = true)
            LEFT -> Notice(callId, joined = false)
            else -> null
        }
    }
}
