@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.nostr.call.CallSignals
import platform.AVFAudio.AVAudioSessionPortOverrideNone
import platform.AVFAudio.AVAudioSessionPortOverrideSpeaker
import platform.Foundation.NSError
import platform.darwin.NSObject
import WebRTC.RTCAudioSession
import WebRTC.RTCAudioSessionConfiguration
import WebRTC.RTCAudioSource
import WebRTC.RTCAudioTrack
import WebRTC.RTCConfiguration
import WebRTC.RTCContinualGatheringPolicyGatherContinually
import WebRTC.RTCDataChannel
import WebRTC.RTCIceCandidate
import WebRTC.RTCIceConnectionState
import WebRTC.RTCIceGatheringState
import WebRTC.RTCIceServer
import WebRTC.RTCInitializeSSL
import WebRTC.RTCMediaConstraints
import WebRTC.RTCMediaStream
import WebRTC.RTCPeerConnection
import WebRTC.RTCPeerConnectionDelegateProtocol
import WebRTC.RTCPeerConnectionFactory
import WebRTC.RTCPeerConnectionState
import WebRTC.RTCPeerConnectionStateConnected
import WebRTC.RTCPeerConnectionStateDisconnected
import WebRTC.RTCPeerConnectionStateFailed
import WebRTC.RTCRtpReceiver
import WebRTC.RTCSdpSemanticsUnifiedPlan
import WebRTC.RTCSdpTypeAnswer
import WebRTC.RTCSdpTypeOffer
import WebRTC.RTCSessionDescription
import WebRTC.RTCSignalingState

actual fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine? = IosWebRtcCallMediaEngine()

/**
 * [CallMediaEngine] on iOS, over stasel/WebRTC's xcframework (libwebrtc M159, BSD-3).
 * docs/p2p-voice-calls.md, iOS.
 *
 * Written against the M159 headers on a machine with no Mac: it has never been compiled. Built
 * only with `-Pgiza.ios.webrtc=true`.
 *
 * The audio session is CallKit's: WebRTC is put in manual audio, so it starts the microphone and
 * the speaker only when [IosCallRinger] hears that CallKit activated the session, and stops when
 * CallKit deactivates it -- the order Apple requires of a CallKit call.
 */
class IosWebRtcCallMediaEngine : CallMediaEngine {
    private val logger = Logger.withTag("IosWebRtcCallMediaEngine")

    private var factory: RTCPeerConnectionFactory? = null
    private var source: RTCAudioSource? = null
    private var track: RTCAudioTrack? = null
    private var muted = false
    private var held = false
    private val peers = mutableListOf<IosPeer>()

    private fun audioTrack(): Pair<RTCPeerConnectionFactory, RTCAudioTrack> {
        val existing = factory
        val existingTrack = track
        if (existing != null && existingTrack != null) return existing to existingTrack
        ensureInitialized()
        val made = RTCPeerConnectionFactory()
        val madeSource = made.audioSourceWithConstraints(RTCMediaConstraints(null, null))
        val madeTrack = made.audioTrackWithSource(madeSource, "giza-audio")
        madeTrack.isEnabled = !muted && !held
        factory = made
        source = madeSource
        track = madeTrack
        return made to madeTrack
    }

    override suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer {
        val (made, audio) = audioTrack()
        val configuration = RTCConfiguration().apply {
            this.iceServers = iceServers.map { RTCIceServer(listOf(it.url), it.username, it.credential) }
            sdpSemantics = RTCSdpSemanticsUnifiedPlan
            // NIP-AC: gather continually, so a network change finds new candidates.
            continualGatheringPolicy = RTCContinualGatheringPolicyGatherContinually
        }
        val delegate = PeerDelegate(listener)
        val connection = made.peerConnectionWithConfiguration(configuration, RTCMediaConstraints(null, null), delegate)
            ?: error("libwebrtc made no peer connection")
        connection.addTrack(audio, listOf("giza"))
        val peer = IosPeer(connection, delegate) { closed -> peers.remove(closed) }
        peers += peer
        peer.setPlayout(!held)
        return peer
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        track?.isEnabled = !muted && !held
    }

    override fun setAudioRoute(route: AudioRoute) {
        val session = RTCAudioSession.sharedInstance()
        session.lockForConfiguration()
        try {
            val port = if (route == AudioRoute.SPEAKER) AVAudioSessionPortOverrideSpeaker else AVAudioSessionPortOverrideNone
            if (!session.overrideOutputAudioPort(port, null)) logger.i { "could not route to $route" }
        } finally {
            session.unlockForConfiguration()
        }
    }

    override fun setHeld(held: Boolean) {
        this.held = held
        track?.isEnabled = !muted && !held
        peers.forEach { it.setPlayout(!held) }
    }

    override fun dispose() {
        peers.toList().forEach { it.close() }
        peers.clear()
        track = null
        source = null
        factory = null
        muted = false
        held = false
    }

    companion object {
        private val logger = Logger.withTag("IosWebRtcCallMediaEngine")
        private var initialized = false

        /** Whether the call under way runs its audio without CallKit, which refused it. */
        private var withoutCallKit = false

        /**
         * libwebrtc's TLS, once; and manual audio, so CallKit decides when audio runs. A call
         * CallKit refused before the engine started keeps its audio on: initializing must not undo it.
         */
        private fun ensureInitialized() {
            if (initialized) return
            RTCInitializeSSL()
            RTCAudioSession.sharedInstance().apply {
                useManualAudio = true
                isAudioEnabled = withoutCallKit
            }
            initialized = true
        }

        /** CallKit activated the audio session: WebRTC may start its audio unit. */
        fun audioActivated(session: platform.AVFAudio.AVAudioSession) {
            RTCAudioSession.sharedInstance().apply {
                audioSessionDidActivate(session)
                isAudioEnabled = true
            }
        }

        /** CallKit deactivated it: WebRTC stops. */
        fun audioDeactivated(session: platform.AVFAudio.AVAudioSession) {
            RTCAudioSession.sharedInstance().apply {
                audioSessionDidDeactivate(session)
                isAudioEnabled = false
            }
        }

        /**
         * No CallKit for this call (it refused, under Do Not Disturb or a Focus): no activation
         * will come from CallKit, so the session is configured for a voice call and activated
         * here, and deactivated when the call ends. Safe before the engine's first call.
         */
        fun audioWithoutCallKit(enabled: Boolean) {
            if (!enabled && !withoutCallKit) return
            withoutCallKit = enabled
            ensureInitialized()
            val session = RTCAudioSession.sharedInstance()
            session.lockForConfiguration()
            try {
                if (!session.setConfiguration(RTCAudioSessionConfiguration.webRTCConfiguration(), active = enabled, error = null)) {
                    logger.w { "the audio session could not be ${if (enabled) "activated" else "deactivated"} without CallKit" }
                }
            } finally {
                session.unlockForConfiguration()
            }
            session.isAudioEnabled = enabled
        }
    }
}

/** The peer connection's delegate, held strongly here: the connection holds it weakly. */
private class PeerDelegate(private val listener: RtcPeerListener) : NSObject(), RTCPeerConnectionDelegateProtocol {

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didGenerateIceCandidate: RTCIceCandidate) {
        listener.onIceCandidate(
            CallSignals.IceCandidate(didGenerateIceCandidate.sdp, didGenerateIceCandidate.sdpMid, didGenerateIceCandidate.sdpMLineIndex),
        )
    }

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didChangeConnectionState: RTCPeerConnectionState) {
        when (didChangeConnectionState) {
            RTCPeerConnectionStateConnected -> listener.onConnected()
            RTCPeerConnectionStateFailed -> listener.onFailed()
            RTCPeerConnectionStateDisconnected -> listener.onDisconnected()
            else -> Unit
        }
    }

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didChangeSignalingState: RTCSignalingState) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didAddStream: RTCMediaStream) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didRemoveStream: RTCMediaStream) = Unit

    override fun peerConnectionShouldNegotiate(peerConnection: RTCPeerConnection) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didChangeIceConnectionState: RTCIceConnectionState) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didChangeIceGatheringState: RTCIceGatheringState) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didRemoveIceCandidates: List<*>) = Unit

    @ObjCSignatureOverride
    override fun peerConnection(peerConnection: RTCPeerConnection, didOpenDataChannel: RTCDataChannel) = Unit
}

private class IosPeer(
    private val connection: RTCPeerConnection,
    @Suppress("unused") private val delegate: PeerDelegate,
    private val onClose: (IosPeer) -> Unit,
) : RtcPeer {

    override suspend fun createOffer(): String {
        val offer = suspendCancellableCoroutine { cont ->
            connection.offerForConstraints(RTCMediaConstraints(null, null)) { sdp, error -> cont.resumeWith(sdp, error) }
        }
        setLocal(offer)
        return offer.sdp
    }

    override suspend fun createAnswer(remoteOffer: String): String {
        setRemote(RTCSessionDescription(RTCSdpTypeOffer, remoteOffer))
        val answer = suspendCancellableCoroutine { cont ->
            connection.answerForConstraints(RTCMediaConstraints(null, null)) { sdp, error -> cont.resumeWith(sdp, error) }
        }
        setLocal(answer)
        return answer.sdp
    }

    override suspend fun setRemoteAnswer(sdp: String) = setRemote(RTCSessionDescription(RTCSdpTypeAnswer, sdp))

    override suspend fun addIceCandidate(candidate: CallSignals.IceCandidate) {
        suspendCancellableCoroutine { cont ->
            connection.addIceCandidate(RTCIceCandidate(candidate.candidate, candidate.sdpMLineIndex, candidate.sdpMid)) { error ->
                cont.resumeWith(Unit, error)
            }
        }
    }

    /** Plays what the other side sends, or not: the remote audio tracks, enabled or disabled. */
    fun setPlayout(on: Boolean) {
        connection.receivers.forEach { (it as? RTCRtpReceiver)?.track?.isEnabled = on }
    }

    override fun close() {
        onClose(this)
        connection.close()
    }

    private suspend fun setLocal(description: RTCSessionDescription) = suspendCancellableCoroutine { cont ->
        connection.setLocalDescription(description) { error -> cont.resumeWith(Unit, error) }
    }

    private suspend fun setRemote(description: RTCSessionDescription) = suspendCancellableCoroutine { cont ->
        connection.setRemoteDescription(description) { error -> cont.resumeWith(Unit, error) }
    }
}

private fun <T> CancellableContinuation<T>.resumeWith(value: T?, error: NSError?) {
    if (!isActive) return
    when {
        error != null -> resumeWithException(IllegalStateException(error.localizedDescription))
        value != null -> resume(value)
        else -> resumeWithException(IllegalStateException("libwebrtc gave neither a result nor an error"))
    }
}
