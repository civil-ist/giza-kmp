package mobi.giza.compose.nostr.media

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.nostr.DisappearingMessages

/**
 * The WebRTC offers and answers that connect two devices for a torrent, carried over Nostr.
 * docs/p2p-media-webtorrent.md, D4.
 *
 * The rumor is kind [KIND], sealed by the sender's real key, and wrapped in an ephemeral
 * [WRAP_KIND] that relays forward and do not store; a stored kind-1059 wrap is the fallback. The
 * rumor carries its own `expiration`, [LIFETIME_SECONDS] after it was made, which
 * `DisappearingMessages.stamp` keeps: an offer is useful for a few seconds, not for the sender's
 * disappearing-message policy.
 */
object PeerSignals {
    /** The registry of kinds lists 21059 as "Ephemeral Gift Wrap": kind 1059 that relays do not store. */
    const val WRAP_KIND = 21059

    /** The rumor's kind. Not in the registry, and apart from the call-signalling kinds 25050 to 25055. */
    const val KIND = 25100

    /** How long an offer or answer lives, on a relay or in a queue. */
    const val LIFETIME_SECONDS: Long = 5 * DisappearingMessages.MINUTE

    /** WebRTC session descriptions are a few kilobytes; anything past this is not one. */
    const val MAX_SDP_BYTES = 64 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The live subscription for ephemeral wraps to [publicKey]. A `since` is safe here, unlike
     * for stored gift wraps: an ephemeral wrap carries the true time, and a relay stores none to
     * send from before it, so this only keeps a relay that does store them from replaying old
     * offers on every reconnect.
     */
    fun liveFilter(publicKey: String, since: Long) = com.vitorpamplona.quartz.nip01Core.relay.filters.Filter(
        kinds = listOf(WRAP_KIND),
        tags = mapOf("p" to listOf(publicKey)),
        since = since,
    )

    /** The rumor's tags: its own expiry, which a later stamp keeps. */
    fun rumorTags(createdAt: Long): Array<Array<String>> =
        arrayOf(arrayOf(DisappearingMessages.TAG, (createdAt + LIFETIME_SECONDS).toString()))

    fun encode(signal: PeerSignal): String {
        require(signal.isValid()) { "not a valid peer signal" }
        return json.encodeToString(PeerSignal.serializer(), signal)
    }

    /** The signal in a rumor's content, or null when it is not a well-formed one. */
    fun decode(content: String): PeerSignal? =
        runCatching { json.decodeFromString(PeerSignal.serializer(), content) }.getOrNull()?.takeIf { it.isValid() }
}

/**
 * One half of a WebRTC negotiation for one torrent, as libtorrent's WebSocket tracker client
 * sends and expects it. [offerIdHex] is the tracker protocol's `offer_id` and [peerIdHex] the
 * sending libtorrent's `peer_id`, 20 bytes each, carried here in hex. The receiving side hands an
 * offer to its libtorrent with the offerer's `peer_id`, and its answer names that `peer_id` back
 * as `to_peer_id`, so the id has to travel with the signal.
 */
@Serializable
data class PeerSignal(
    val type: Type,
    @SerialName("info_hash") val infoHashHex: String,
    @SerialName("offer_id") val offerIdHex: String,
    @SerialName("peer_id") val peerIdHex: String,
    val sdp: String,
) {
    @Serializable
    enum class Type {
        @SerialName("offer") OFFER,
        @SerialName("answer") ANSWER,
    }

    fun isValid(): Boolean =
        isHex(infoHashHex, Torrents.INFO_HASH_LENGTH) &&
            isHex(offerIdHex, OFFER_ID_LENGTH) &&
            isHex(peerIdHex, PEER_ID_LENGTH) &&
            sdp.isNotEmpty() && sdp.encodeToByteArray().size <= PeerSignals.MAX_SDP_BYTES

    companion object {
        /** The WebTorrent tracker protocol's `offer_id` and `peer_id` are 20 bytes. */
        const val OFFER_ID_LENGTH = 20
        const val PEER_ID_LENGTH = 20

        private fun isHex(value: String, bytes: Int) =
            value.length == bytes * 2 && value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
