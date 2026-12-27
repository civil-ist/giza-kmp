package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignals

/**
 * The one owner of a person's call: NIP-AC's state machine (nips#2301) for a call between two
 * people, over a [CallMediaEngine] it knows only as an interface. docs/p2p-voice-calls.md, D2.
 *
 * The rules it keeps, from the NIP and from Amethyst's experience of it:
 *
 * - **State changes under [mutex]; publishing outside it.** Signing and relays are slow, and a
 *   candidate must not wait behind an offer's publication.
 * - **Ending is local.** [end] publishes nothing; the actions that end a call publish around it.
 * - **Two layers of candidate buffering.** A candidate for a call this device has no connection
 *   for yet -- it is still ringing -- waits in [earlyCandidates], keyed by sender; one for a
 *   connection with no remote description yet waits in its [Session]. Accepting drains the first
 *   into the second, and the remote description flushes it.
 * - **A second offer during a call gets `busy`.** The call under way is not disturbed.
 * - **Answering or declining tells this person's other devices.** The answer or reject is also
 *   wrapped to [me]; a device still ringing that receives its own key's answer stops, as
 *   [EndReason.ANSWERED_ELSEWHERE]. The user's own candidates and hangups are always ignored.
 * - **A dead call stays dead.** Its id is remembered, so a relay replaying its offer cannot ring.
 *   So is one ended before its offer got here: relays deliver out of order, and a peer's hangup,
 *   or this person's answer or decline from another device, can come first. A peer's hangup
 *   buries only that peer's offer, so a stranger cannot silence somebody else's call.
 * - **A cancelled start leaves nothing open.** A caller's scope cancelled while WebRTC makes a
 *   description closes the connection and releases the microphone before the cancellation goes on.
 *
 * Group calls (NIP-AC's mesh) are a later phase (D6): a group offer is not rung.
 */
@OptIn(ExperimentalUuidApi::class)
class CallManager(
    private val me: HexKey,
    private val sender: CallSignalSender,
    private val engine: CallMediaEngine,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val iceServers: suspend () -> List<IceServer> = { IceServer.DEFAULT_STUN },
    private val onFinished: suspend (CallRecord) -> Unit = {},
    private val newCallId: () -> String = { Uuid.random().toString() },
    private val ringTimeout: Duration = RING_TIMEOUT,
    private val connectTimeout: Duration = CONNECT_TIMEOUT,
    private val endedDisplay: Duration = ENDED_DISPLAY,
) {
    private val logger = Logger.withTag("CallManager")
    private val mutex = Mutex()

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _held = MutableStateFlow(false)
    /** Whether the platform put the call on hold: another call took the device (Telecom on Android). */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    private class Session(
        val callId: String,
        val peer: HexKey,
        val callType: CallType,
        val outgoing: Boolean,
        val startedAt: Long,
        val remoteOffer: String? = null,
    ) {
        var rtc: RtcPeer? = null
        var remoteDescriptionSet = false
        val pendingCandidates = mutableListOf<CallSignals.IceCandidate>()
        var connectedAt: Long? = null
    }

    private class EarlyCandidate(val callId: String, val candidate: CallSignals.IceCandidate, val at: Long)

    private var session: Session? = null
    private val earlyCandidates = mutableMapOf<HexKey, MutableList<EarlyCandidate>>()
    private val completedCallIds = LinkedHashSet<String>()
    private var timeoutJob: Job? = null
    private var resetJob: Job? = null

    // ---- what the person does ------------------------------------------------------------------

    /** Calls [peer]. False when a call is already under way or the engine refused. */
    suspend fun startCall(peer: HexKey, callType: CallType = CallType.VOICE): Boolean {
        val out = mutex.withLock {
            if (!isFreeLocked()) return false
            val callId = newCallId()
            val started = Session(callId, peer.lowercase(), callType, outgoing = true, startedAt = now())
            session = started
            val sdp = try {
                val rtc = engine.createPeer(iceServers(), listenerFor(callId))
                started.rtc = rtc
                rtc.createOffer()
            } catch (e: CancellationException) {
                abandonLocked(started)
                session = null
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "could not start a call" }
                end(EndReason.ERROR)
                return false
            }
            _state.value = CallState.Offering(callId, started.peer, callType)
            armTimeout(callId, ringTimeout) { onRingTimeoutLocked(callId) }
            OutgoingCallSignal(CallSignal.Type.OFFER, callId, setOf(started.peer), setOf(started.peer), sdp, callType)
        }
        publish(out) { delivered -> if (!delivered) failOffer(out.callId) }
        return true
    }

    /** Answers the call that is ringing. */
    suspend fun accept() {
        val out = mutex.withLock {
            val ringing = session?.takeIf { _state.value is CallState.Incoming } ?: return
            var held = emptyList<CallSignals.IceCandidate>()
            val answer = try {
                val rtc = engine.createPeer(iceServers(), listenerFor(ringing.callId))
                ringing.rtc = rtc
                val sdp = rtc.createAnswer(ringing.remoteOffer!!)
                ringing.remoteDescriptionSet = true
                drainEarlyCandidatesLocked(ringing)
                held = ringing.pendingCandidates.toList()
                flushPendingLocked(ringing)
                sdp
            } catch (e: CancellationException) {
                // Still ringing: the person can answer again, and the next connection needs every
                // candidate this one was given. Nothing new arrives meanwhile: this holds the lock.
                abandonLocked(ringing)
                ringing.remoteDescriptionSet = false
                if (held.isNotEmpty()) {
                    ringing.pendingCandidates.clear()
                    ringing.pendingCandidates += held
                }
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "could not answer ${ringing.callId.take(8)}" }
                end(EndReason.ERROR)
                return
            }
            _state.value = CallState.Connecting(ringing.callId, ringing.peer, ringing.callType, outgoing = false)
            armTimeout(ringing.callId, connectTimeout) { onConnectTimeoutLocked(ringing.callId) }
            OutgoingCallSignal(CallSignal.Type.ANSWER, ringing.callId, setOf(ringing.peer), setOf(ringing.peer, me), answer)
        }
        publish(out)
    }

    /** Declines the call that is ringing. */
    suspend fun reject() {
        val out = mutex.withLock {
            val ringing = session?.takeIf { _state.value is CallState.Incoming } ?: return
            end(EndReason.REJECTED)
            rejectTo(ringing)
        }
        publish(out)
    }

    /** Ends the call, whatever state it is in; declines it if it is ringing. */
    suspend fun hangup() {
        val out = mutex.withLock {
            val current = session ?: return
            when (_state.value) {
                is CallState.Incoming -> {
                    end(EndReason.REJECTED)
                    rejectTo(current)
                }
                is CallState.Active -> {
                    end(EndReason.HANGUP)
                    hangupTo(current)
                }
                else -> return
            }
        }
        publish(out)
    }

    fun setMuted(muted: Boolean) {
        _muted.value = muted
        engine.setMuted(muted)
    }

    fun setAudioRoute(route: AudioRoute) = engine.setAudioRoute(route)

    /** Holds the call under way, or takes it off hold. Nothing to hold when no call is under way. */
    suspend fun setHeld(held: Boolean) = mutex.withLock {
        val state = _state.value
        if (state !is CallState.Connecting && state !is CallState.Connected) return@withLock
        _held.value = held
        engine.setHeld(held)
    }

    // ---- what arrives ---------------------------------------------------------------------------

    /** A NIP-AC event [mobi.giza.compose.nostr.call.CallSignalReceiver] passed on. */
    suspend fun onSignal(signal: CallSignal) {
        val fromSelf = signal.sender.equals(me, ignoreCase = true)
        val out: OutgoingCallSignal? = mutex.withLock {
            when (signal.type) {
                CallSignal.Type.OFFER -> if (fromSelf) null else onOfferLocked(signal)
                CallSignal.Type.ANSWER -> onAnswerLocked(signal, fromSelf)
                CallSignal.Type.REJECT -> onRejectLocked(signal, fromSelf)
                CallSignal.Type.HANGUP -> {
                    if (!fromSelf) {
                        if (matchesLocked(signal)) end(EndReason.PEER_HANGUP) else buryLocked(peerKey(signal.callId, signal.sender))
                    }
                    null
                }
                CallSignal.Type.ICE_CANDIDATE -> {
                    if (!fromSelf) onRemoteCandidateLocked(signal)
                    null
                }
                CallSignal.Type.RENEGOTIATE -> if (fromSelf) null else onRenegotiateLocked(signal)
            }
        }
        out?.let { publish(it) }
    }

    private fun onOfferLocked(offer: CallSignal): OutgoingCallSignal? {
        if (offer.callId in completedCallIds || peerKey(offer.callId, offer.sender) in completedCallIds) return null
        val current = _state.value
        if (current is CallState.Active) {
            if (current.callId == offer.callId) return null
            logger.i { "busy: declining ${offer.callId.take(8)} from ${offer.sender.take(8)}" }
            return OutgoingCallSignal(CallSignal.Type.REJECT, offer.callId, setOf(offer.sender), setOf(offer.sender), CallSignals.BUSY)
        }
        if (offer.isGroup) {
            logger.i { "group call ${offer.callId.take(8)} not rung: not supported yet (D6)" }
            return null
        }
        resetJob?.cancel()
        val ringing = Session(
            callId = offer.callId,
            peer = offer.sender,
            callType = offer.callType ?: CallType.VOICE,
            outgoing = false,
            startedAt = now(),
            remoteOffer = offer.content,
        )
        session = ringing
        _state.value = CallState.Incoming(ringing.callId, ringing.peer, ringing.callType)
        // The callee's timeout is local: the caller's own ends its side (NIP-AC).
        armTimeout(ringing.callId, ringTimeout) { if (isRingingLocked(ringing.callId)) end(EndReason.TIMEOUT) }
        return null
    }

    private suspend fun onAnswerLocked(answer: CallSignal, fromSelf: Boolean): OutgoingCallSignal? {
        val current = session?.takeIf { it.callId == answer.callId }
        if (current == null) {
            // Another device answered a call whose offer has not reached this one yet.
            if (fromSelf) buryLocked(answer.callId)
            return null
        }
        if (fromSelf) {
            // Another of this person's devices answered; only a device still ringing cares.
            if (_state.value is CallState.Incoming) end(EndReason.ANSWERED_ELSEWHERE)
            return null
        }
        if (answer.sender != current.peer || _state.value !is CallState.Offering) return null
        val rtc = current.rtc ?: return null
        try {
            rtc.setRemoteAnswer(answer.content)
            current.remoteDescriptionSet = true
            flushPendingLocked(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "the answer to ${current.callId.take(8)} did not apply" }
            end(EndReason.ERROR)
            return hangupTo(current)
        }
        _state.value = CallState.Connecting(current.callId, current.peer, current.callType, outgoing = true)
        armTimeout(current.callId, connectTimeout) { onConnectTimeoutLocked(current.callId) }
        return null
    }

    private fun onRejectLocked(reject: CallSignal, fromSelf: Boolean): OutgoingCallSignal? {
        val current = session?.takeIf { it.callId == reject.callId }
        if (current == null) {
            if (fromSelf) buryLocked(reject.callId)
            return null
        }
        if (fromSelf) {
            if (_state.value is CallState.Incoming) end(EndReason.REJECTED_ELSEWHERE)
            return null
        }
        if (reject.sender == current.peer && _state.value is CallState.Offering) {
            end(if (reject.content == CallSignals.BUSY) EndReason.PEER_BUSY else EndReason.PEER_REJECTED)
        }
        return null
    }

    private suspend fun onRemoteCandidateLocked(signal: CallSignal) {
        val candidate = signal.iceCandidate() ?: return
        val current = session
        // The call's own peer: its candidates wait on the call, ringing or not, where a stranger's
        // burst into the early buffer cannot push them out.
        if (current != null && current.callId == signal.callId && current.peer == signal.sender) {
            if (current.remoteDescriptionSet && current.rtc != null) {
                addCandidateLocked(current, candidate)
            } else if (current.pendingCandidates.size < MAX_EARLY_CANDIDATES) {
                current.pendingCandidates += candidate
            }
            return
        }
        if (signal.callId in completedCallIds) return
        val at = now()
        val buffered = earlyCandidates.getOrPut(signal.sender) { mutableListOf() }
        buffered.removeAll { at - it.at > ringTimeout.inWholeSeconds }
        if (buffered.size < MAX_EARLY_CANDIDATES) buffered += EarlyCandidate(signal.callId, candidate, at)
        if (earlyCandidates.size > MAX_EARLY_PEERS) earlyCandidates.remove(earlyCandidates.keys.first())
    }

    private suspend fun onRenegotiateLocked(offer: CallSignal): OutgoingCallSignal? {
        val current = session ?: return null
        val state = _state.value
        if (!matchesLocked(offer) || (state !is CallState.Connecting && state !is CallState.Connected)) return null
        val rtc = current.rtc ?: return null
        // A voice call answers a renegotiation with its audio only: a peer turning its camera on
        // gets an answer that receives no video, which is all this slice can show (D6).
        val answer = try {
            rtc.createAnswer(offer.content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "renegotiation of ${current.callId.take(8)} failed" }
            return null
        }
        return OutgoingCallSignal(CallSignal.Type.ANSWER, current.callId, setOf(current.peer), setOf(current.peer), answer)
    }

    // ---- what the engine reports ----------------------------------------------------------------

    private fun listenerFor(callId: String) = object : RtcPeerListener {
        override fun onIceCandidate(candidate: CallSignals.IceCandidate) {
            scope.launch { onLocalCandidate(callId, candidate) }
        }

        override fun onConnected() {
            scope.launch { onRtcConnected(callId) }
        }

        override fun onFailed() {
            scope.launch { onRtcFailed(callId) }
        }
    }

    private suspend fun onLocalCandidate(callId: String, candidate: CallSignals.IceCandidate) {
        val out = mutex.withLock {
            val current = session?.takeIf { it.callId == callId && _state.value is CallState.Active } ?: return
            OutgoingCallSignal(
                CallSignal.Type.ICE_CANDIDATE,
                callId,
                setOf(current.peer),
                setOf(current.peer),
                CallSignals.encodeCandidate(candidate),
            )
        }
        publish(out)
    }

    private suspend fun onRtcConnected(callId: String) = mutex.withLock {
        val current = session?.takeIf { it.callId == callId } ?: return@withLock
        val connecting = _state.value as? CallState.Connecting ?: return@withLock
        timeoutJob?.cancel()
        val at = now()
        current.connectedAt = at
        _state.value = CallState.Connected(callId, current.peer, current.callType, connecting.outgoing, at)
    }

    private suspend fun onRtcFailed(callId: String) {
        val out = mutex.withLock {
            val current = session?.takeIf { it.callId == callId } ?: return
            val state = _state.value
            if (state !is CallState.Connecting && state !is CallState.Connected) return
            end(EndReason.CONNECTION_FAILED)
            hangupTo(current)
        }
        publish(out)
    }

    // ---- timeouts -------------------------------------------------------------------------------

    private fun armTimeout(callId: String, after: Duration, onTimeout: suspend () -> Unit) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(after)
            val out = mutex.withLock {
                if (session?.callId != callId) return@launch
                pendingTimeoutSignal = null
                onTimeout()
                pendingTimeoutSignal
            }
            out?.let { publish(it) }
        }
    }

    /** A timeout handler's signal, handed out of the lock to be published. Under [mutex]. */
    private var pendingTimeoutSignal: OutgoingCallSignal? = null

    private fun onRingTimeoutLocked(callId: String) {
        val current = session ?: return
        if (_state.value !is CallState.Offering || current.callId != callId) return
        end(EndReason.TIMEOUT)
        // NIP-AC: the caller's timeout hangs up, so the callee stops ringing at once.
        pendingTimeoutSignal = hangupTo(current)
    }

    private fun onConnectTimeoutLocked(callId: String) {
        val current = session ?: return
        if (_state.value !is CallState.Connecting || current.callId != callId) return
        end(EndReason.CONNECTION_FAILED)
        pendingTimeoutSignal = hangupTo(current)
    }

    private suspend fun failOffer(callId: String) = mutex.withLock {
        if (session?.callId == callId && _state.value is CallState.Offering) {
            logger.w { "no relay took the offer for ${callId.take(8)}" }
            end(EndReason.CONNECTION_FAILED)
        }
    }

    // ---- helpers, all under [mutex] -------------------------------------------------------------

    private fun isFreeLocked(): Boolean = when (_state.value) {
        CallState.Idle, is CallState.Ended -> true
        else -> false
    }.also { free -> if (free) resetJob?.cancel() }

    private fun isRingingLocked(callId: String) = (_state.value as? CallState.Incoming)?.callId == callId

    private fun matchesLocked(signal: CallSignal): Boolean {
        val current = session ?: return false
        return current.callId == signal.callId && current.peer == signal.sender && _state.value is CallState.Active
    }

    private fun rejectTo(current: Session) =
        OutgoingCallSignal(CallSignal.Type.REJECT, current.callId, setOf(current.peer), setOf(current.peer, me), "")

    /** Closes what a start or an answer opened, without ending the call: a cancelled caller. */
    private fun abandonLocked(target: Session) {
        target.rtc?.close()
        target.rtc = null
        engine.dispose()
    }

    /** Remembers a call as over, so its offer never rings: a call id, or a [peerKey]. */
    private fun buryLocked(key: String) {
        completedCallIds += key
        while (completedCallIds.size > MAX_COMPLETED) completedCallIds.remove(completedCallIds.first())
    }

    /** A call id as one peer's, for a hangup that only that peer's offer should heed. */
    private fun peerKey(callId: String, peer: HexKey) = "$callId/${peer.lowercase()}"

    private fun hangupTo(current: Session) =
        OutgoingCallSignal(CallSignal.Type.HANGUP, current.callId, setOf(current.peer), setOf(current.peer), "")

    private fun drainEarlyCandidatesLocked(target: Session) {
        val buffered = earlyCandidates.remove(target.peer) ?: return
        target.pendingCandidates += buffered.filter { it.callId == target.callId }.map { it.candidate }
    }

    private suspend fun flushPendingLocked(target: Session) {
        val pending = target.pendingCandidates.toList()
        target.pendingCandidates.clear()
        pending.forEach { addCandidateLocked(target, it) }
    }

    private suspend fun addCandidateLocked(target: Session, candidate: CallSignals.IceCandidate) {
        try {
            target.rtc?.addIceCandidate(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.d(throwable = e) { "a candidate for ${target.callId.take(8)} did not apply" }
        }
    }

    /** Ends the current call here and nowhere else. Under [mutex]. */
    private fun end(reason: EndReason) {
        val ended = session ?: return
        timeoutJob?.cancel()
        timeoutJob = null
        session = null
        ended.rtc?.close()
        engine.dispose()
        _muted.value = false
        _held.value = false
        buryLocked(ended.callId)
        earlyCandidates.remove(ended.peer)
        _state.value = CallState.Ended(ended.callId, ended.peer, reason)
        logger.i { "call ${ended.callId.take(8)} ended: $reason" }

        val record = CallRecord(
            callId = ended.callId,
            peer = ended.peer,
            callType = ended.callType,
            outgoing = ended.outgoing,
            startedAt = ended.startedAt,
            durationSeconds = ended.connectedAt?.let { now() - it },
            reason = reason,
        )
        scope.launch {
            runCatching { onFinished(record) }.onFailure { e ->
                if (e is CancellationException) throw e
                logger.w(throwable = e) { "could not keep the record of ${record.callId.take(8)}" }
            }
        }
        resetJob?.cancel()
        resetJob = scope.launch {
            delay(endedDisplay)
            mutex.withLock {
                if ((_state.value as? CallState.Ended)?.callId == ended.callId) _state.value = CallState.Idle
            }
        }
    }

    private fun publish(out: OutgoingCallSignal, then: suspend (Boolean) -> Unit = {}) {
        scope.launch {
            val delivered = try {
                sender.send(out)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "${out.type}/${out.callId.take(8)} not sent" }
                false
            }
            then(delivered)
        }
    }

    companion object {
        /** NIP-AC: ringing gives up after a minute, on both sides. */
        val RING_TIMEOUT: Duration = 60.seconds

        /** How long ICE may look for a path once offer and answer are exchanged. */
        val CONNECT_TIMEOUT: Duration = 30.seconds

        /** NIP-AC: an ended call is shown about two seconds, then the state is idle again. */
        val ENDED_DISPLAY: Duration = 2.seconds

        private const val MAX_COMPLETED = 256
        private const val MAX_EARLY_CANDIDATES = 64
        private const val MAX_EARLY_PEERS = 16
    }
}
