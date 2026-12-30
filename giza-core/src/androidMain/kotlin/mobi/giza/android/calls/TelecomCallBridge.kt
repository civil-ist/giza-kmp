package mobi.giza.android.calls

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.DisconnectCause
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mobi.giza.compose.calls.AudioRoute
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.calls.CallTitle
import mobi.giza.compose.calls.Calls
import mobi.giza.compose.calls.EndReason

/**
 * A call, as Android's Telecom sees it: a self-managed call through Jetpack's core-telecom.
 * docs/p2p-voice-calls.md, D5.
 *
 * The app still rings with its own call-style notification and keeps the call alive with its own
 * foreground service, as Telecom asks of a self-managed call. What Telecom adds is the system's
 * knowledge that a call is under way:
 *
 * - **Audio routing.** Earpiece, speaker, wired headset and Bluetooth come from Telecom's
 *   endpoints, and the call screen's speaker switch asks Telecom ([requestRoute]).
 * - **Hold.** When a mobile call takes the device, Telecom sets this call inactive: the
 *   microphone stops and nothing is played ([Calls.setHeld]); when it comes back, active again.
 * - **Answering from elsewhere.** A car, a watch or a headset's button answers or ends it, through
 *   the same [Calls] the screens use. Answering needs the microphone; without it allowed the
 *   call keeps ringing in the app, which asks.
 *
 * One call at a time, as [Calls] has one. A device without Telecom (some tablets) or a refusal
 * to register leaves the bridge off, and calls go on as before.
 */
object TelecomCallBridge {
    private val logger = Logger.withTag("TelecomCallBridge")

    @Volatile
    private var control: CallControlScope? = null

    @Volatile
    private var endpoints: List<CallEndpointCompat> = emptyList()

    /** Follows [calls] until cancelled, giving each call under way to Telecom. */
    suspend fun follow(context: Context, calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle) {
        val manager = runCatching {
            CallsManager(context).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
        }.onFailure { logger.i(throwable = it) { "Telecom is not available: calls go on without it" } }.getOrNull() ?: return

        // One Telecom call per call id, from the moment it rings or is placed until it ends.
        // Keyed so a call's end is still that call: a new key would cancel it before Telecom hears.
        calls.state.distinctUntilChangedBy { callIdOf(it) }.collectLatest { state ->
            val call = state as? CallState.Active ?: return@collectLatest
            if (call !is CallState.Incoming && call !is CallState.Offering) return@collectLatest
            try {
                // A group call goes to Telecom under the group's name (docs/p2p-group-calls.md, Phase 4).
                place(manager, context, calls, call, titleOf(call).title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "Telecom refused the call ${call.callId.take(8)}: it goes on without it" }
            } finally {
                control = null
                endpoints = emptyList()
            }
        }
    }

    private suspend fun place(manager: CallsManager, context: Context, calls: Calls, call: CallState.Active, name: String) {
        val incoming = call is CallState.Incoming
        val attributes = CallAttributesCompat(
            displayName = name,
            address = Uri.parse("nostr:${call.peer}"),
            direction = if (incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
            callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE,
        )
        var answeredByTelecom = false
        manager.addCall(
            attributes,
            onAnswer = {
                // A car, a watch or a headset answered. Without the microphone allowed, refuse:
                // Telecom drops its view of the call, and the app's own screen asks.
                check(
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                ) { "the microphone is not allowed" }
                answeredByTelecom = true
                calls.accept()
            },
            onDisconnect = { calls.hangup() },
            onSetActive = { calls.setHeld(false) },
            onSetInactive = { calls.setHeld(true) },
        ) {
            val callScope: CallControlScope = this
            control = callScope
            launch { availableEndpoints.collect { endpoints = it } }
            launch { followCall(callScope, calls, call.callId, incoming) { answeredByTelecom } }
        }
    }

    /** Tells Telecom what the call does -- answered, connected, ended -- and returns when it ends. */
    private suspend fun followCall(
        scope: CallControlScope,
        calls: Calls,
        callId: String,
        incoming: Boolean,
        answeredByTelecom: () -> Boolean,
    ) {
        var told = false
        calls.state.first { state ->
            when (state) {
                is CallState.Connecting, is CallState.Connected -> {
                    // Answered in the app, or connected after this side called: Telecom hears it
                    // once. A call Telecom itself answered needs no second answer.
                    if (state.callId == callId && !told) {
                        if (incoming) {
                            if (!answeredByTelecom()) report(scope.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL), "answer")
                            told = true
                        } else if (state is CallState.Connected) {
                            report(scope.setActive(), "setActive")
                            told = true
                        }
                    }
                    false
                }
                is CallState.Ended -> {
                    if (state.callId != callId) return@first false
                    report(scope.disconnect(DisconnectCause(causeOf(state.reason, incoming, answered = told))), "disconnect")
                    true
                }
                CallState.Idle -> {
                    report(scope.disconnect(DisconnectCause(DisconnectCause.LOCAL)), "disconnect")
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Asks Telecom for [route], if a Telecom call is under way and offers it. True when asked;
     * false and the engine routes by itself.
     */
    fun requestRoute(route: AudioRoute): Boolean {
        val scope = control ?: return false
        val wanted = when (route) {
            AudioRoute.EARPIECE -> CallEndpointCompat.TYPE_EARPIECE
            AudioRoute.SPEAKER -> CallEndpointCompat.TYPE_SPEAKER
            AudioRoute.WIRED_HEADSET -> CallEndpointCompat.TYPE_WIRED_HEADSET
            AudioRoute.BLUETOOTH -> CallEndpointCompat.TYPE_BLUETOOTH
        }
        // Off the speaker, a headset or Bluetooth comes before the earpiece, as Telecom would choose.
        val endpoint = endpoints.firstOrNull { it.type == wanted }
            ?: if (route == AudioRoute.EARPIECE) endpoints.filter { it.type != CallEndpointCompat.TYPE_SPEAKER }.minOrNull() else null
        if (endpoint == null) return false
        scope.launch { report(scope.requestEndpointChange(endpoint), "route to ${endpoint.type}") }
        return true
    }

    private fun callIdOf(state: CallState): String? = when (state) {
        is CallState.Active -> state.callId
        is CallState.Ended -> state.callId
        CallState.Idle -> null
    }

    /** NIP-AC's end reasons as the causes Telecom accepts from a self-managed call. */
    internal fun causeOf(reason: EndReason, incoming: Boolean, answered: Boolean): Int = when (reason) {
        EndReason.HANGUP, EndReason.ANSWERED_ELSEWHERE -> DisconnectCause.LOCAL
        EndReason.PEER_HANGUP -> if (incoming && !answered) DisconnectCause.MISSED else DisconnectCause.REMOTE
        EndReason.REJECTED, EndReason.REJECTED_ELSEWHERE -> DisconnectCause.REJECTED
        EndReason.PEER_REJECTED, EndReason.PEER_BUSY -> DisconnectCause.REMOTE
        EndReason.TIMEOUT -> if (incoming) DisconnectCause.MISSED else DisconnectCause.REMOTE
        EndReason.CONNECTION_FAILED, EndReason.ERROR -> DisconnectCause.ERROR
    }

    private fun report(result: CallControlResult, what: String) {
        if (result is CallControlResult.Error) logger.w { "Telecom $what failed: ${result.errorCode}" }
    }
}
