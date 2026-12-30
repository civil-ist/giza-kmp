package mobi.giza.compose.calls

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import co.touchlab.kermit.Logger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.nostr.call.CallSignals
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

actual fun platformCallMediaEngine(context: PlatformContext): CallMediaEngine? =
    WebRtcSdkCallMediaEngine(context.applicationContext)

/**
 * [CallMediaEngine] on Android, over webrtc-sdk's prebuilt libwebrtc (`io.github.webrtc-sdk:android`,
 * BSD-3, M150). docs/p2p-voice-calls.md, D2 and Phase 0.
 *
 * The microphone is read with the platform's hardware echo canceller and noise suppressor where the
 * device has them, libwebrtc's own where it does not. While a call holds the engine the audio
 * system is in `MODE_IN_COMMUNICATION`, and goes back to normal when it is released (NIP-AC's
 * audio notes).
 */
class WebRtcSdkCallMediaEngine(context: Context) : CallMediaEngine {
    private val logger = Logger.withTag("WebRtcSdkCallMediaEngine")
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var muted = false
    private var held = false
    private val connections = mutableListOf<PeerConnection>()
    private var previousMode: Int? = null

    @Synchronized
    private fun audioTrack(): Pair<PeerConnectionFactory, AudioTrack> {
        val existing = factory
        val existingTrack = track
        if (existing != null && existingTrack != null) return existing to existingTrack
        ensureInitialized(appContext)
        val module = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        val made = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        val madeSource = made.createAudioSource(MediaConstraints())
        val madeTrack = made.createAudioTrack("giza-audio", madeSource)
        madeTrack.setEnabled(!muted && !held)
        previousMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        adm = module
        factory = made
        source = madeSource
        track = madeTrack
        return made to madeTrack
    }

    override suspend fun createPeer(iceServers: List<IceServer>, listener: RtcPeerListener): RtcPeer {
        val (made, audio) = audioTrack()
        val config = PeerConnection.RTCConfiguration(
            iceServers.map { server ->
                PeerConnection.IceServer.builder(server.url).apply {
                    server.username?.let { setUsername(it) }
                    server.credential?.let { setPassword(it) }
                }.createIceServer()
            },
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // NIP-AC: gather continually, so a network change finds new candidates.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = made.createPeerConnection(config, Observer(listener)) ?: error("libwebrtc made no peer connection")
        connection.addTrack(audio, listOf("giza"))
        synchronized(this) {
            connections += connection
            connection.setAudioPlayout(!held)
        }
        return WebRtcSdkPeer(connection) { synchronized(this) { connections.remove(connection) } }
    }

    @Synchronized
    override fun setMuted(muted: Boolean) {
        this.muted = muted
        track?.setEnabled(!muted && !held)
    }

    @Synchronized
    override fun setHeld(held: Boolean) {
        this.held = held
        track?.setEnabled(!muted && !held)
        connections.forEach { runCatching { it.setAudioPlayout(!held) } }
    }

    override fun setAudioRoute(route: AudioRoute) {
        // While Telecom holds the call, it owns the audio route: Bluetooth and all.
        if (mobi.giza.android.calls.TelecomCallBridge.requestRoute(route)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wanted = when (route) {
                AudioRoute.EARPIECE -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                AudioRoute.SPEAKER -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                AudioRoute.WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                AudioRoute.BLUETOOTH -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
            val device = audioManager.availableCommunicationDevices.firstOrNull { it.type == wanted }
            if (device != null) audioManager.setCommunicationDevice(device) else logger.i { "no $route to route to" }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = route == AudioRoute.SPEAKER
        }
    }

    @Synchronized
    override fun dispose() {
        runCatching { track?.dispose() }
        runCatching { source?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { audioManager.clearCommunicationDevice() }
        previousMode?.let { audioManager.mode = it }
        previousMode = null
        track = null
        source = null
        factory = null
        adm = null
        muted = false
        held = false
        connections.clear()
    }

    private class Observer(private val listener: RtcPeerListener) : PeerConnection.Observer {

        override fun onIceCandidate(candidate: IceCandidate) {
            listener.onIceCandidate(CallSignals.IceCandidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> listener.onConnected()
                PeerConnection.PeerConnectionState.FAILED -> listener.onFailed()
                PeerConnection.PeerConnectionState.DISCONNECTED -> listener.onDisconnected()
                else -> Unit
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private companion object {
        @Volatile
        private var initialized = false

        /** libwebrtc's process-wide initialisation, once. */
        @Synchronized
        fun ensureInitialized(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            initialized = true
        }
    }
}

private class WebRtcSdkPeer(private val connection: PeerConnection, private val onClose: () -> Unit) : RtcPeer {

    override suspend fun createOffer(): String {
        val offer = suspendCancellableCoroutine { cont -> connection.createOffer(cont.createObserver(), MediaConstraints()) }
        setLocal(offer)
        return offer.description
    }

    override suspend fun createAnswer(remoteOffer: String): String {
        setRemote(SessionDescription(SessionDescription.Type.OFFER, remoteOffer))
        val answer = suspendCancellableCoroutine { cont -> connection.createAnswer(cont.createObserver(), MediaConstraints()) }
        setLocal(answer)
        return answer.description
    }

    override suspend fun setRemoteAnswer(sdp: String) = setRemote(SessionDescription(SessionDescription.Type.ANSWER, sdp))

    override suspend fun addIceCandidate(candidate: CallSignals.IceCandidate) {
        connection.addIceCandidate(IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.candidate))
    }

    override suspend fun createIceRestartOffer(): String {
        val constraints = MediaConstraints().apply { mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true")) }
        val offer = suspendCancellableCoroutine { cont -> connection.createOffer(cont.createObserver(), constraints) }
        setLocal(offer)
        return offer.description
    }

    override fun setMaxBitrate(bitsPerSecond: Int?) {
        connection.senders.forEach { sender ->
            val parameters = sender.parameters
            parameters.encodings.forEach { it.maxBitrateBps = bitsPerSecond }
            sender.setParameters(parameters)
        }
    }

    override suspend fun audioLevel(): Double? = suspendCancellableCoroutine { cont ->
        connection.getStats { report ->
            val inbound = report.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
            if (cont.isActive) cont.resume((inbound?.members?.get("audioLevel") as? Number)?.toDouble())
        }
    }

    override fun close() {
        onClose()
        connection.close()
        connection.dispose()
    }

    private suspend fun setLocal(description: SessionDescription) =
        suspendCancellableCoroutine { cont -> connection.setLocalDescription(cont.setObserver(), description) }

    private suspend fun setRemote(description: SessionDescription) =
        suspendCancellableCoroutine { cont -> connection.setRemoteDescription(cont.setObserver(), description) }
}

private fun CancellableContinuation<SessionDescription>.createObserver() = object : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) {
        if (isActive) resume(description)
    }

    override fun onCreateFailure(error: String) {
        if (isActive) resumeWithException(IllegalStateException(error))
    }

    override fun onSetSuccess() = Unit
    override fun onSetFailure(error: String) = Unit
}

private fun CancellableContinuation<Unit>.setObserver() = object : SdpObserver {
    override fun onSetSuccess() {
        if (isActive) resume(Unit)
    }

    override fun onSetFailure(error: String) {
        if (isActive) resumeWithException(IllegalStateException(error))
    }

    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onCreateFailure(error: String) = Unit
}
