@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import mobi.giza.compose.PlatformContext
import platform.AVFAudio.AVAudioSession
import platform.CallKit.CXAnswerCallAction
import platform.CallKit.CXCallController
import platform.CallKit.CXCallEndedReasonAnsweredElsewhere
import platform.CallKit.CXCallEndedReasonDeclinedElsewhere
import platform.CallKit.CXCallEndedReasonFailed
import platform.CallKit.CXCallEndedReasonRemoteEnded
import platform.CallKit.CXCallEndedReasonUnanswered
import platform.CallKit.CXCallUpdate
import platform.CallKit.CXEndCallAction
import platform.CallKit.CXHandle
import platform.CallKit.CXHandleTypeGeneric
import platform.CallKit.CXProvider
import platform.CallKit.CXProviderConfiguration
import platform.CallKit.CXProviderDelegateProtocol
import platform.CallKit.CXSetHeldCallAction
import platform.CallKit.CXSetMutedCallAction
import platform.CallKit.CXStartCallAction
import platform.CallKit.CXTransaction
import platform.Foundation.NSDate
import platform.Foundation.NSUUID
import platform.darwin.NSObject

actual fun platformCallRinger(context: PlatformContext): CallRinger = IosCallRinger()

/**
 * Rings on iOS through CallKit (docs/p2p-voice-calls.md, D5 and iOS): the system's call screen,
 * the lock screen, the ringtone, a headset or a car, and the audio session, which CallKit owns
 * and hands to WebRTC ([IosWebRtcCallMediaEngine.audioActivated]).
 *
 * Calls ring only while the app runs: there is no PushKit (open question 4). Calls are not added
 * to the phone's Recents, which would put a Nostr key's name into the system's call history.
 * Written on a machine with no Mac: it has never been compiled.
 */
class IosCallRinger : CallRinger {
    private val logger = Logger.withTag("IosCallRinger")

    override suspend fun follow(calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val configuration = CXProviderConfiguration().apply {
            supportsVideo = false
            maximumCallGroups = 1u
            maximumCallsPerCallGroup = 1u
            includesCallsInRecents = false
            supportedHandleTypes = setOf(CXHandleTypeGeneric)
        }
        val provider = CXProvider(configuration)
        val controller = CXCallController()
        val delegate = ProviderDelegate(calls, scope)
        provider.setDelegate(delegate, queue = null)

        var current: Pair<String, NSUUID>? = null
        var connectedReported = false

        try {
            calls.state.collect { state ->
                when (state) {
                    is CallState.Incoming -> if (current?.first != state.callId && state.quiet) {
                        // A call shown quietly never goes to CallKit, which would ring it: the
                        // app's own screen shows it, and WebRTC runs the audio session (G6).
                        current = state.callId to uuidFor(state.callId)
                        connectedReported = false
                        audioWithoutCallKitIfStill(calls, state.callId)
                    } else if (current?.first != state.callId) {
                        val uuid = uuidFor(state.callId)
                        current = state.callId to uuid
                        connectedReported = false
                        val name = titleOf(state).title
                        val update = CXCallUpdate().apply {
                            remoteHandle = CXHandle(CXHandleTypeGeneric, name)
                            localizedCallerName = name
                            hasVideo = false
                            supportsHolding = true
                            supportsGrouping = false
                            supportsUngrouping = false
                            supportsDTMF = false
                        }
                        provider.reportNewIncomingCallWithUUID(uuid, update) { error ->
                            if (error != null) {
                                // Do Not Disturb or Focus refused it: the app's own screen still rings.
                                logger.i { "CallKit refused the incoming call: ${error.localizedDescription}" }
                                audioWithoutCallKitIfStill(calls, state.callId)
                            }
                        }
                    }
                    is CallState.Offering -> if (current?.first != state.callId) {
                        val uuid = uuidFor(state.callId)
                        current = state.callId to uuid
                        connectedReported = false
                        val handle = CXHandle(CXHandleTypeGeneric, titleOf(state).title)
                        val start = CXStartCallAction(uuid, handle).apply { video = false }
                        controller.requestTransaction(CXTransaction(start)) { error ->
                            if (error != null) {
                                logger.i { "CallKit refused the outgoing call: ${error.localizedDescription}" }
                                audioWithoutCallKitIfStill(calls, state.callId)
                            }
                        }
                        provider.reportOutgoingCallWithUUID(uuid, startedConnectingAtDate = NSDate())
                    }
                    is CallState.Connected -> {
                        val (callId, uuid) = current ?: return@collect
                        if (callId == state.callId && state.outgoing && !connectedReported) {
                            provider.reportOutgoingCallWithUUID(uuid, connectedAtDate = NSDate())
                            connectedReported = true
                        }
                    }
                    is CallState.Ended -> {
                        val (callId, uuid) = current ?: return@collect
                        if (callId != state.callId) return@collect
                        current = null
                        val reason = reasonFor(state.reason)
                        if (reason != null) {
                            provider.reportCallWithUUID(uuid, endedAtDate = NSDate(), reason = reason)
                        } else {
                            // This side ended it: an end action, so CallKit's own screen closes too.
                            controller.requestTransaction(CXTransaction(CXEndCallAction(uuid))) { _ -> }
                        }
                        IosWebRtcCallMediaEngine.audioWithoutCallKit(false)
                    }
                    else -> Unit
                }
            }
        } finally {
            // An identity change or shutdown: CallKit forgets this provider and its delegate's work stops.
            provider.invalidate()
            scope.cancel()
            IosWebRtcCallMediaEngine.audioWithoutCallKit(false)
        }
    }

    /** NIP-AC's call id is a UUID; a client's that is not gets one of CallKit's own. */
    /**
     * Turns the audio on without CallKit, for a refusal that came while [callId] is still the call:
     * a refusal that lands after the call ended must not leave the microphone's session active.
     */
    private fun audioWithoutCallKitIfStill(calls: Calls, callId: String) {
        if ((calls.state.value as? CallState.Active)?.callId == callId) IosWebRtcCallMediaEngine.audioWithoutCallKit(true)
    }

    private fun uuidFor(callId: String): NSUUID = NSUUID(uUIDString = callId) ?: NSUUID()

    /** How the call ended, as CallKit reports a call that this side did not end; null when it did. */
    private fun reasonFor(reason: EndReason) = when (reason) {
        EndReason.HANGUP, EndReason.REJECTED -> null
        EndReason.PEER_HANGUP, EndReason.PEER_REJECTED, EndReason.PEER_BUSY -> CXCallEndedReasonRemoteEnded
        EndReason.TIMEOUT -> CXCallEndedReasonUnanswered
        EndReason.ANSWERED_ELSEWHERE -> CXCallEndedReasonAnsweredElsewhere
        EndReason.REJECTED_ELSEWHERE -> CXCallEndedReasonDeclinedElsewhere
        EndReason.CONNECTION_FAILED, EndReason.ERROR -> CXCallEndedReasonFailed
    }
}

/** What CallKit asks of the call: answer, end, mute, hold, and the audio session's life. */
private class ProviderDelegate(private val calls: Calls, private val scope: CoroutineScope) : NSObject(), CXProviderDelegateProtocol {

    override fun providerDidReset(provider: CXProvider) {
        scope.launch { calls.hangup() }
    }

    override fun provider(provider: CXProvider, performStartCallAction: CXStartCallAction) {
        performStartCallAction.fulfill()
    }

    override fun provider(provider: CXProvider, performAnswerCallAction: CXAnswerCallAction) {
        scope.launch {
            calls.accept()
            performAnswerCallAction.fulfill()
        }
    }

    override fun provider(provider: CXProvider, performEndCallAction: CXEndCallAction) {
        scope.launch {
            calls.hangup()
            performEndCallAction.fulfill()
        }
    }

    override fun provider(provider: CXProvider, performSetMutedCallAction: CXSetMutedCallAction) {
        calls.setMuted(performSetMutedCallAction.muted)
        performSetMutedCallAction.fulfill()
    }

    override fun provider(provider: CXProvider, performSetHeldCallAction: CXSetHeldCallAction) {
        scope.launch {
            calls.setHeld(performSetHeldCallAction.onHold)
            performSetHeldCallAction.fulfill()
        }
    }

    @ObjCSignatureOverride
    override fun provider(provider: CXProvider, didActivateAudioSession: AVAudioSession) {
        IosWebRtcCallMediaEngine.audioActivated(didActivateAudioSession)
    }

    @ObjCSignatureOverride
    override fun provider(provider: CXProvider, didDeactivateAudioSession: AVAudioSession) {
        IosWebRtcCallMediaEngine.audioDeactivated(didDeactivateAudioSession)
    }
}
