package mobi.giza.compose.calls

import mobi.giza.compose.nostr.call.CallSignals

/**
 * A platform's WebRTC stack, for voice calls. docs/p2p-voice-calls.md, D2.
 *
 * Each platform implements it over its own prebuilt libwebrtc -- webrtc-sdk on Android, stasel's
 * xcframework on iOS, webrtc-java on desktop -- and [CallManager] drives it without knowing
 * which. Everything a call needs that is not WebRTC (signalling, state, timeouts) stays above it,
 * where a fake engine tests it.
 */
interface CallMediaEngine {
    /**
     * A peer connection that sends this device's microphone, with [iceServers] for its candidates.
     * Opens the microphone the first time. Throws when the platform refuses (no permission, no
     * audio device).
     */
    suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer

    fun setMuted(muted: Boolean)

    fun setAudioRoute(route: AudioRoute)

    /**
     * Holds the call or takes it off hold: held, the microphone sends nothing and nothing the
     * other side sends is played, as Telecom requires when another call takes the device.
     */
    fun setHeld(held: Boolean)

    /** Releases the microphone and the factory, once no call needs them. */
    fun dispose()
}

/** One WebRTC peer connection, to one other device. */
interface RtcPeer {
    /** Creates an offer and sets it as the local description; returns its SDP. */
    suspend fun createOffer(): String

    /** Sets [remoteOffer], creates an answer and sets it as the local description; returns its SDP. */
    suspend fun createAnswer(remoteOffer: String): String

    /** Sets the answer to the offer this side made. */
    suspend fun setRemoteAnswer(sdp: String)

    /** Adds a candidate the other side found. Only after a remote description is set. */
    suspend fun addIceCandidate(candidate: CallSignals.IceCandidate)

    fun close()
}

/** What a [RtcPeer] reports, from whatever thread its stack reports on. */
interface RtcPeerListener {
    fun onIceCandidate(candidate: CallSignals.IceCandidate)

    /** ICE reached connected: audio flows. */
    fun onConnected()

    /** ICE failed, or the connection closed under the call. */
    fun onFailed()
}

/** A STUN or TURN server, as WebRTC takes one. */
data class IceServer(val url: String, val username: String? = null, val credential: String? = null) {
    val isTurn: Boolean get() = url.startsWith("turn:") || url.startsWith("turns:")

    companion object {
        /**
         * The STUN server calls use by default: the one libtorrent's WebTorrent uses, since Giza
         * passes it none (docs/p2p-media-webtorrent.md, D12), so a call tells no new server the
         * device's address. No TURN relay by default (docs/p2p-voice-calls.md, D4).
         */
        val DEFAULT_STUN: List<IceServer> = listOf(IceServer("stun:stun.l.google.com:19302"))
    }
}

enum class AudioRoute { EARPIECE, SPEAKER, WIRED_HEADSET, BLUETOOTH }
