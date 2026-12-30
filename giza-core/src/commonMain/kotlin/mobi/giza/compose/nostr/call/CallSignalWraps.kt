package mobi.giza.compose.nostr.call

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import mobi.giza.compose.nostr.DisappearingMessages

/**
 * NIP-AC events, signed and wrapped. docs/p2p-voice-calls.md, D1.
 *
 * NIP-AC signs each event with the sender's real key and wraps it straight in an ephemeral gift
 * wrap (kind 21059): there is no seal. The tags are the ones nips#2301 lists -- `p` per recipient,
 * `call-id`, `call-type` on an offer, `alt` -- plus the `expiration` Giza adds to both layers.
 * The wrap is built as [mobi.giza.compose.nostr.media.PeerSignalWraps] builds its own, by a key
 * made for that one event, with the true `created_at`: a call is only signalled while both
 * devices are online, so its timing is no secret, and a fuzzed time would read as stale.
 */
object CallSignalWraps {

    /** A signed NIP-AC event, for each recipient to get its own wrap of. */
    suspend fun sign(
        signer: NostrSigner,
        type: CallSignal.Type,
        recipients: Collection<HexKey>,
        callId: String,
        content: String,
        createdAt: Long,
        callType: CallType? = null,
        roomHint: String? = null,
    ): Event {
        require(recipients.isNotEmpty()) { "a NIP-AC event names at least one recipient" }
        require(CallSignals.isValidCallId(callId)) { "not a call id: $callId" }
        require(type != CallSignal.Type.OFFER || callType != null) { "an offer says whether it is voice or video" }
        require(content.encodeToByteArray().size <= CallSignals.MAX_CONTENT_BYTES) { "content too large" }
        require(roomHint == null || CallSignals.isValidRoomHint(roomHint)) { "not a room hint" }

        val tags = buildList {
            recipients.distinct().forEach { add(arrayOf("p", it)) }
            add(arrayOf(CallSignals.CALL_ID_TAG, callId))
            if (type == CallSignal.Type.OFFER) add(arrayOf(CallSignals.CALL_TYPE_TAG, callType!!.value))
            roomHint?.let { add(arrayOf(CallSignals.ROOM_TAG, it)) }
            add(arrayOf("alt", altFor(type)))
            add(arrayOf(DisappearingMessages.TAG, (createdAt + CallSignals.LIFETIME_SECONDS).toString()))
        }.toTypedArray()
        val event: Event = signer.sign(createdAt, type.kind, tags, content)
        require(event.verify() && event.pubKey == signer.pubKey) { "the signer returned an event it was not asked for" }
        return event
    }

    /** [event] in an ephemeral gift wrap to [recipient], signed by a key made for it alone. */
    fun wrap(event: Event, recipient: HexKey, createdAt: Long): Event {
        val wrapSigner = NostrSignerSync(KeyPair())
        val template = GiftWrapEvent.build(event, PTag(recipient), wrapSigner, createdAt = createdAt)
        return wrapSigner.sign<Event>(
            createdAt = createdAt,
            kind = CallSignals.WRAP_KIND,
            tags = template.tags + arrayOf(arrayOf(DisappearingMessages.TAG, (createdAt + CallSignals.LIFETIME_SECONDS).toString())),
            content = template.content,
        )
    }

    /**
     * The NIP-AC event in [wrap], opened for [me], or null when it is not one meant for this
     * identity: another kind of wrap, a file's peer signal (a seal), a bad signature, a malformed
     * call id, or an event that neither names [me] nor is [me]'s own (the copy another of
     * [me]'s devices sends so this one stops ringing). A decryption that fails for want of the
     * signer throws, so a caller can tell "not a call" from "could not look".
     */
    suspend fun open(wrap: Event, signer: NostrSigner, me: HexKey = signer.pubKey): CallSignal? {
        if (wrap.kind != CallSignals.WRAP_KIND) return null
        if (wrap.tags.none { it.size >= 2 && it[0] == "p" && it[1].equals(me, ignoreCase = true) }) return null
        if (wrap.content.length > MAX_WRAP_CONTENT_CHARS) return null

        val innerJson = signer.nip44Decrypt(wrap.content, wrap.pubKey)
        val inner = mobi.giza.compose.extensions.parseEventQuietlyOrNull(innerJson) ?: return null
        val type = CallSignal.Type.of(inner.kind) ?: return null
        if (!inner.verify()) return null
        if (inner.content.encodeToByteArray().size > CallSignals.MAX_CONTENT_BYTES) return null

        // One call id and at most one call type: an event naming two is ambiguous, and refused.
        val callId = inner.tags.singleOrNull { it.size >= 2 && it[0] == CallSignals.CALL_ID_TAG }?.get(1) ?: return null
        if (!CallSignals.isValidCallId(callId)) return null

        val recipients = inner.tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1].lowercase() }.toSet()
        if (recipients.isEmpty() || recipients.any { !isHexKey(it) }) return null
        val sender = inner.pubKey.lowercase()
        val self = me.lowercase()
        if (self !in recipients && sender != self) return null

        val callTypeTags = inner.tags.filter { it.size >= 2 && it[0] == CallSignals.CALL_TYPE_TAG }
        if (callTypeTags.size > 1) return null
        val callType = callTypeTags.firstOrNull()?.get(1)
            ?.let { value -> CallType.entries.firstOrNull { it.value == value } }
        if (type == CallSignal.Type.OFFER && callType == null) return null
        if (type == CallSignal.Type.ICE_CANDIDATE && CallSignals.decodeCandidate(inner.content) == null) return null

        // At most one room hint; one that is not a hash is no hint at all.
        val roomTags = inner.tags.filter { it.size >= 2 && it[0] == CallSignals.ROOM_TAG }
        if (roomTags.size > 1) return null
        val roomHint = roomTags.firstOrNull()?.get(1)?.lowercase()?.takeIf { CallSignals.isValidRoomHint(it) }

        return CallSignal(
            eventId = inner.id,
            type = type,
            sender = sender,
            recipients = recipients,
            callId = callId,
            callType = callType,
            content = inner.content,
            createdAt = inner.createdAt,
            roomHint = roomHint,
        )
    }

    private fun altFor(type: CallSignal.Type): String = when (type) {
        CallSignal.Type.OFFER -> "WebRTC call offer"
        CallSignal.Type.ANSWER -> "WebRTC call answer"
        CallSignal.Type.ICE_CANDIDATE -> "WebRTC ICE candidate"
        CallSignal.Type.HANGUP -> "WebRTC call hangup"
        CallSignal.Type.REJECT -> "WebRTC call rejection"
        CallSignal.Type.RENEGOTIATE -> "WebRTC call renegotiation"
    }

    private val HEX_KEY = Regex("^[0-9a-f]{64}$")

    private fun isHexKey(value: String) = HEX_KEY.matches(value)

    /** NIP-44's ceiling is 64 KiB of plaintext; its base64 is about a third longer, plus the event. */
    private const val MAX_WRAP_CONTENT_CHARS = 128 * 1024
}
