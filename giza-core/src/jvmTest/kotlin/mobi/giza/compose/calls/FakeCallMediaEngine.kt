package mobi.giza.compose.calls

import kotlinx.coroutines.CompletableDeferred
import mobi.giza.compose.nostr.call.CallSignals

/** A [CallMediaEngine] with no WebRTC under it: it records what [CallManager] asks of it. */
class FakeCallMediaEngine(private val failToCreate: Boolean = false) : CallMediaEngine {
    val peers = mutableListOf<FakeRtcPeer>()
    var disposed = 0
    var mutedNow = false
    var route: AudioRoute? = null
    var heldNow = false

    /** When set, making a description waits for it: a test cancels the caller meanwhile. */
    var describeGate: CompletableDeferred<Unit>? = null

    /** When set, applying a candidate waits for it. */
    var candidateGate: CompletableDeferred<Unit>? = null

    val last: FakeRtcPeer get() = peers.last()

    override suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer {
        if (failToCreate) error("no microphone")
        return FakeRtcPeer(peers.size, iceServers, listener, describeGate, candidateGate).also { peers += it }
    }

    override fun setMuted(muted: Boolean) {
        mutedNow = muted
    }

    override fun setAudioRoute(route: AudioRoute) {
        this.route = route
    }

    override fun setHeld(held: Boolean) {
        heldNow = held
    }

    override fun dispose() {
        disposed++
    }
}

class FakeRtcPeer(
    private val index: Int,
    val iceServers: List<IceServer>,
    val listener: RtcPeerListener,
    private val describeGate: CompletableDeferred<Unit>? = null,
    private val candidateGate: CompletableDeferred<Unit>? = null,
) : RtcPeer {
    var remoteOffer: String? = null
    var remoteAnswer: String? = null
    val added = mutableListOf<CallSignals.IceCandidate>()
    var closed = false
    var restarts = 0
    var sendCap: Int? = null
    var level: Double? = null

    private val hasRemote get() = remoteOffer != null || remoteAnswer != null

    override suspend fun createOffer(): String {
        describeGate?.await()
        return "offer-$index"
    }

    override suspend fun createAnswer(remoteOffer: String): String {
        describeGate?.await()
        this.remoteOffer = remoteOffer
        return "answer-$index"
    }

    override suspend fun setRemoteAnswer(sdp: String) {
        remoteAnswer = sdp
    }

    override suspend fun addIceCandidate(candidate: CallSignals.IceCandidate) {
        check(hasRemote) { "WebRTC refuses a candidate before a remote description" }
        candidateGate?.await()
        added += candidate
    }

    override suspend fun createIceRestartOffer(): String {
        restarts++
        return "restart-$index"
    }

    override fun setMaxBitrate(bitsPerSecond: Int?) {
        sendCap = bitsPerSecond
    }

    override suspend fun audioLevel(): Double? = level

    override fun close() {
        closed = true
    }
}
