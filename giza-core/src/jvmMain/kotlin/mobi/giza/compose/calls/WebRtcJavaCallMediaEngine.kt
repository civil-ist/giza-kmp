package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import dev.onvoid.webrtc.CreateSessionDescriptionObserver
import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.PeerConnectionObserver
import dev.onvoid.webrtc.RTCAnswerOptions
import dev.onvoid.webrtc.RTCConfiguration
import dev.onvoid.webrtc.RTCContinualGatheringPolicy
import dev.onvoid.webrtc.RTCIceCandidate
import dev.onvoid.webrtc.RTCIceServer
import dev.onvoid.webrtc.RTCOfferOptions
import dev.onvoid.webrtc.RTCPeerConnection
import dev.onvoid.webrtc.RTCPeerConnectionState
import dev.onvoid.webrtc.RTCSdpType
import dev.onvoid.webrtc.RTCSessionDescription
import dev.onvoid.webrtc.RTCStatsType
import dev.onvoid.webrtc.SetSessionDescriptionObserver
import dev.onvoid.webrtc.media.audio.AudioDeviceModuleBase
import dev.onvoid.webrtc.media.audio.AudioOptions
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.audio.AudioTrackSource
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.nostr.call.CallSignals

actual fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine? = WebRtcJavaCallMediaEngine()

/**
 * [CallMediaEngine] on desktop, over webrtc-java (`dev.onvoid.webrtc`, Apache-2.0, libwebrtc M158).
 * docs/p2p-voice-calls.md, D2.
 *
 * libwebrtc's own audio processing does the echo cancellation, noise suppression and gain control
 * a desktop's audio system does not. Sound goes to and comes from the system's default devices;
 * [setAudioRoute] has nothing to route on a desktop. [audioDeviceModule] is for a test, which
 * passes webrtc-java's headless module so no sound card is needed.
 */
class WebRtcJavaCallMediaEngine(
    private val audioDeviceModule: (() -> AudioDeviceModuleBase)? = null,
) : CallMediaEngine {
    private val logger = Logger.withTag("WebRtcJavaCallMediaEngine")

    private var adm: AudioDeviceModuleBase? = null
    private var factory: PeerConnectionFactory? = null
    private var source: AudioTrackSource? = null
    private var track: AudioTrack? = null
    private var muted = false
    private var held = false
    private val connections = mutableListOf<RTCPeerConnection>()

    @Synchronized
    private fun audioTrack(): Pair<PeerConnectionFactory, AudioTrack> {
        val existing = factory
        val existingTrack = track
        if (existing != null && existingTrack != null) return existing to existingTrack
        val module = audioDeviceModule?.invoke()
        val made = if (module != null) PeerConnectionFactory(module) else PeerConnectionFactory()
        val options = AudioOptions().apply {
            echoCancellation = true
            autoGainControl = true
            noiseSuppression = true
            highpassFilter = true
        }
        val madeSource = made.createAudioSource(options)
        val madeTrack = made.createAudioTrack("giza-audio", madeSource)
        madeTrack.isEnabled = !muted && !held
        adm = module
        factory = made
        source = madeSource
        track = madeTrack
        return made to madeTrack
    }

    override suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer {
        val (made, audio) = audioTrack()
        val config = RTCConfiguration().apply {
            this.iceServers = iceServers.map { server ->
                RTCIceServer().apply {
                    urls = listOf(server.url)
                    username = server.username
                    password = server.credential
                }
            }
            // NIP-AC: gather continually, so a network change finds new candidates.
            continualGatheringPolicy = RTCContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val observer = Observer(listener)
        val connection = made.createPeerConnection(config, observer)
            ?: error("libwebrtc made no peer connection")
        connection.addTrack(audio, listOf("giza"))
        synchronized(this) {
            connections += connection
            connection.setAudioPlayout(!held)
        }
        return WebRtcJavaPeer(connection) { synchronized(this) { connections.remove(connection) } }
    }

    @Synchronized
    override fun setMuted(muted: Boolean) {
        this.muted = muted
        track?.isEnabled = !muted && !held
    }

    @Synchronized
    override fun setHeld(held: Boolean) {
        this.held = held
        track?.isEnabled = !muted && !held
        connections.forEach { runCatching { it.setAudioPlayout(!held) } }
    }

    override fun setAudioRoute(route: AudioRoute) = Unit

    @Synchronized
    override fun dispose() {
        runCatching { track?.dispose() }.onFailure { logger.d(throwable = it) { "track dispose" } }
        runCatching { source?.dispose() }.onFailure { logger.d(throwable = it) { "source dispose" } }
        runCatching { factory?.dispose() }.onFailure { logger.d(throwable = it) { "factory dispose" } }
        runCatching { adm?.dispose() }.onFailure { logger.d(throwable = it) { "audio module dispose" } }
        track = null
        source = null
        factory = null
        adm = null
        muted = false
        held = false
        connections.clear()
    }

    private class Observer(private val listener: RtcPeerListener) : PeerConnectionObserver {

        override fun onIceCandidate(candidate: RTCIceCandidate) {
            listener.onIceCandidate(CallSignals.IceCandidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
        }

        override fun onConnectionChange(state: RTCPeerConnectionState) {
            when (state) {
                RTCPeerConnectionState.CONNECTED -> listener.onConnected()
                RTCPeerConnectionState.FAILED -> listener.onFailed()
                RTCPeerConnectionState.DISCONNECTED -> listener.onDisconnected()
                else -> Unit
            }
        }
    }
}

private class WebRtcJavaPeer(private val connection: RTCPeerConnection, private val onClose: () -> Unit) : RtcPeer {

    override suspend fun createOffer(): String {
        val offer = suspendCancellableCoroutine { cont ->
            connection.createOffer(RTCOfferOptions(), cont.descriptionObserver())
        }
        setLocal(offer)
        return offer.sdp
    }

    override suspend fun createAnswer(remoteOffer: String): String {
        setRemote(RTCSessionDescription(RTCSdpType.OFFER, remoteOffer))
        val answer = suspendCancellableCoroutine { cont ->
            connection.createAnswer(RTCAnswerOptions(), cont.descriptionObserver())
        }
        setLocal(answer)
        return answer.sdp
    }

    override suspend fun setRemoteAnswer(sdp: String) = setRemote(RTCSessionDescription(RTCSdpType.ANSWER, sdp))

    override suspend fun addIceCandidate(candidate: CallSignals.IceCandidate) {
        connection.addIceCandidate(RTCIceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.candidate))
    }

    override suspend fun createIceRestartOffer(): String {
        val offer = suspendCancellableCoroutine { cont ->
            connection.createOffer(RTCOfferOptions().apply { iceRestart = true }, cont.descriptionObserver())
        }
        setLocal(offer)
        return offer.sdp
    }

    override fun setMaxBitrate(bitsPerSecond: Int?) {
        connection.senders.forEach { sender ->
            val parameters = sender.parameters
            parameters.encodings?.forEach { it.maxBitrate = bitsPerSecond }
            sender.parameters = parameters
        }
    }

    override suspend fun audioLevel(): Double? = suspendCancellableCoroutine { cont ->
        connection.getStats { report ->
            val inbound = report.stats.values.firstOrNull { it.type == RTCStatsType.INBOUND_RTP && it.attributes["kind"] == "audio" }
            if (cont.isActive) cont.resume((inbound?.attributes?.get("audioLevel") as? Number)?.toDouble())
        }
    }

    override fun close() {
        onClose()
        connection.close()
    }

    private suspend fun setLocal(description: RTCSessionDescription) = suspendCancellableCoroutine { cont ->
        connection.setLocalDescription(description, cont.setObserver())
    }

    private suspend fun setRemote(description: RTCSessionDescription) = suspendCancellableCoroutine { cont ->
        connection.setRemoteDescription(description, cont.setObserver())
    }
}

private fun kotlinx.coroutines.CancellableContinuation<RTCSessionDescription>.descriptionObserver() =
    object : CreateSessionDescriptionObserver {
        override fun onSuccess(description: RTCSessionDescription) {
            if (isActive) resume(description)
        }

        override fun onFailure(error: String) {
            if (isActive) resumeWithException(IllegalStateException(error))
        }
    }

private fun kotlinx.coroutines.CancellableContinuation<Unit>.setObserver() = object : SetSessionDescriptionObserver {
    override fun onSuccess() {
        if (isActive) resume(Unit)
    }

    override fun onFailure(error: String) {
        if (isActive) resumeWithException(IllegalStateException(error))
    }
}
