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
 * The one owner of a person's call: NIP-AC's state machine (nips#2301) over a [CallMediaEngine]
 * it knows only as an interface. docs/p2p-voice-calls.md, D2, and docs/p2p-group-calls.md, G2.
 *
 * A call holds a *leg* -- one WebRTC connection and what it is waiting for -- per person it
 * connects with; a call between two people is a call with one leg.
 *
 * The rules it keeps, from the NIP and from Amethyst's experience of it:
 *
 * - **State changes under [mutex]; publishing outside it.** Signing and relays are slow, and a
 *   candidate must not wait behind an offer's publication.
 * - **Ending is local.** [end] publishes nothing; the actions that end a call publish around it.
 * - **Two layers of candidate buffering.** A candidate for a call this device has no connection
 *   for yet -- it is still ringing -- waits in [earlyCandidates], keyed by sender; one for a
 *   connection with no remote description yet waits in its [Leg]. Accepting drains the first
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
 * - **The microphone is released once, with the call.** A leg that closes closes its connection;
 *   only the call's end disposes the engine.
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

    /** One WebRTC connection of a call, to one person. */
    private class Leg(val peer: HexKey, var remoteOffer: String? = null) {
        var rtc: RtcPeer? = null
        var remoteDescriptionSet = false

        /** This side sent an offer on this leg and has not had its answer yet. */
        var awaitingAnswer = false
        val pendingCandidates = mutableListOf<CallSignals.IceCandidate>()
        var connectedAt: Long? = null
    }

    private class Call(
        val callId: String,
        val callType: CallType,
        val caller: HexKey,
        val outgoing: Boolean,
        val startedAt: Long,
        val roomId: String?,
        val group: Boolean,
    ) {
        /** Everyone in the call but this person, and where each is. Insertion order is display order. */
        val status = LinkedHashMap<HexKey, ParticipantState>()
        val legs = LinkedHashMap<HexKey, Leg>()

        /** This device is ringing for the call. */
        var ringing = false
        var connectedAt: Long? = null

        /** Everyone audio has flowed with, for the call's record. */
        val joined = LinkedHashSet<HexKey>()

        /** The person the call is with, for [CallState.Active.peer]. */
        val peer: HexKey get() = if (!outgoing) caller else status.keys.first()

        /** Everyone the call's `p` tags name, as this person sends them: everyone but [me]. */
        fun recipients(): Set<HexKey> = status.keys.toSet()
    }

    private class EarlyCandidate(val callId: String, val candidate: CallSignals.IceCandidate, val at: Long)

    private var call: Call? = null
    private val earlyCandidates = mutableMapOf<HexKey, MutableList<EarlyCandidate>>()
    private val completedCallIds = LinkedHashSet<String>()
    private val timers = mutableMapOf<String, Job>()
    private var resetJob: Job? = null

    /** Signals a timeout handler hands out of the lock to be published. Under [mutex]. */
    private val pendingTimeoutSignals = mutableListOf<OutgoingCallSignal>()

    // ---- what the person does ------------------------------------------------------------------

    /** Calls [peer]. False when a call is already under way or the engine refused. */
    suspend fun startCall(peer: HexKey, callType: CallType = CallType.VOICE): Boolean {
        val out = mutex.withLock {
            if (!isFreeLocked()) return false
            val callId = newCallId()
            val target = peer.lowercase()
            val started = Call(callId, callType, me, outgoing = true, startedAt = now(), roomId = null, group = false)
            started.status[target] = ParticipantState.RINGING
            val leg = Leg(target).also { started.legs[target] = it }
            call = started
            val sdp = try {
                val rtc = engine.createPeer(iceServers(), listenerFor(callId, target))
                leg.rtc = rtc
                rtc.createOffer().also { leg.awaitingAnswer = true }
            } catch (e: CancellationException) {
                abandonLocked(started, leg)
                call = null
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "could not start a call" }
                end(EndReason.ERROR)
                return false
            }
            publishStateLocked()
            armTimer(legTimer(target), callId, ringTimeout) { onLegRingTimeoutLocked(callId, target) }
            OutgoingCallSignal(CallSignal.Type.OFFER, callId, started.recipients(), setOf(target), sdp, callType)
        }
        publish(out) { delivered -> if (!delivered) failOffer(out.callId, peer.lowercase()) }
        return true
    }

    /** Answers the call that is ringing. */
    suspend fun accept() {
        val out = mutex.withLock {
            val ringing = call?.takeIf { it.ringing } ?: return
            val leg = ringing.legs[ringing.caller] ?: return
            var held = emptyList<CallSignals.IceCandidate>()
            val answer = try {
                val rtc = engine.createPeer(iceServers(), listenerFor(ringing.callId, leg.peer))
                leg.rtc = rtc
                val sdp = rtc.createAnswer(leg.remoteOffer!!)
                leg.remoteDescriptionSet = true
                drainEarlyCandidatesLocked(ringing.callId, leg)
                held = leg.pendingCandidates.toList()
                flushPendingLocked(ringing.callId, leg)
                sdp
            } catch (e: CancellationException) {
                // Still ringing: the person can answer again, and the next connection needs every
                // candidate this one was given. Nothing new arrives meanwhile: this holds the lock.
                abandonLocked(ringing, leg)
                leg.remoteDescriptionSet = false
                if (held.isNotEmpty()) {
                    leg.pendingCandidates.clear()
                    leg.pendingCandidates += held
                }
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "could not answer ${ringing.callId.take(8)}" }
                end(EndReason.ERROR)
                return
            }
            ringing.ringing = false
            cancelTimer(RING_TIMER)
            ringing.status[leg.peer] = ParticipantState.CONNECTING
            publishStateLocked()
            armTimer(legTimer(leg.peer), ringing.callId, connectTimeout) { onLegConnectTimeoutLocked(ringing.callId, leg.peer) }
            OutgoingCallSignal(CallSignal.Type.ANSWER, ringing.callId, ringing.recipients(), ringing.recipients() + me, answer)
        }
        publish(out)
    }

    /** Declines the call that is ringing. */
    suspend fun reject() {
        val out = mutex.withLock {
            val ringing = call?.takeIf { it.ringing } ?: return
            end(EndReason.REJECTED)
            rejectTo(ringing)
        }
        publish(out)
    }

    /** Ends the call, whatever state it is in; declines it if it is ringing. */
    suspend fun hangup() {
        val out = mutex.withLock {
            val current = call ?: return
            if (current.ringing) {
                end(EndReason.REJECTED)
                rejectTo(current)
            } else {
                end(EndReason.HANGUP)
                hangupTo(current, current.recipients())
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
        val out: List<OutgoingCallSignal> = mutex.withLock {
            when (signal.type) {
                CallSignal.Type.OFFER -> if (fromSelf) emptyList() else onOfferLocked(signal)
                CallSignal.Type.ANSWER -> onAnswerLocked(signal, fromSelf)
                CallSignal.Type.REJECT -> onRejectLocked(signal, fromSelf)
                CallSignal.Type.HANGUP -> if (fromSelf) emptyList() else onHangupLocked(signal)
                CallSignal.Type.ICE_CANDIDATE -> {
                    if (!fromSelf) onRemoteCandidateLocked(signal)
                    emptyList()
                }
                CallSignal.Type.RENEGOTIATE -> if (fromSelf) emptyList() else onRenegotiateLocked(signal)
            }
        }
        out.forEach { publish(it) }
    }

    private fun onOfferLocked(offer: CallSignal): List<OutgoingCallSignal> {
        if (offer.callId in completedCallIds || peerKey(offer.callId, offer.sender) in completedCallIds) return emptyList()
        val current = call
        if (current != null) {
            if (current.callId == offer.callId) return emptyList()
            logger.i { "busy: declining ${offer.callId.take(8)} from ${offer.sender.take(8)}" }
            return listOf(OutgoingCallSignal(CallSignal.Type.REJECT, offer.callId, setOf(offer.sender), setOf(offer.sender), CallSignals.BUSY))
        }
        if (offer.isGroup) {
            logger.i { "group call ${offer.callId.take(8)} not rung: not supported yet (D6)" }
            return emptyList()
        }
        resetJob?.cancel()
        val ringing = Call(
            callId = offer.callId,
            callType = offer.callType ?: CallType.VOICE,
            caller = offer.sender,
            outgoing = false,
            startedAt = now(),
            roomId = null,
            group = false,
        )
        ringing.ringing = true
        ringing.status[offer.sender] = ParticipantState.RINGING
        ringing.legs[offer.sender] = Leg(offer.sender, remoteOffer = offer.content)
        call = ringing
        publishStateLocked()
        // The callee's timeout is local: the caller's own ends its side (NIP-AC).
        armTimer(RING_TIMER, ringing.callId, ringTimeout) { if (call?.ringing == true) end(EndReason.TIMEOUT) }
        return emptyList()
    }

    private suspend fun onAnswerLocked(answer: CallSignal, fromSelf: Boolean): List<OutgoingCallSignal> {
        val current = call?.takeIf { it.callId == answer.callId }
        if (current == null) {
            // Another device answered a call whose offer has not reached this one yet.
            if (fromSelf) buryLocked(answer.callId)
            return emptyList()
        }
        if (fromSelf) {
            // Another of this person's devices answered; only a device still ringing cares.
            if (current.ringing) end(EndReason.ANSWERED_ELSEWHERE)
            return emptyList()
        }
        val leg = current.legs[answer.sender] ?: return emptyList()
        if (!leg.awaitingAnswer) return emptyList()
        val rtc = leg.rtc ?: return emptyList()
        try {
            rtc.setRemoteAnswer(answer.content)
            leg.awaitingAnswer = false
            leg.remoteDescriptionSet = true
            flushPendingLocked(current.callId, leg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "the answer to ${current.callId.take(8)} did not apply" }
            return closeLegLocked(current, leg.peer, ParticipantState.UNREACHABLE, EndReason.ERROR, tell = true)
        }
        current.status[leg.peer] = ParticipantState.CONNECTING
        publishStateLocked()
        armTimer(legTimer(leg.peer), current.callId, connectTimeout) { onLegConnectTimeoutLocked(current.callId, leg.peer) }
        return emptyList()
    }

    private fun onRejectLocked(reject: CallSignal, fromSelf: Boolean): List<OutgoingCallSignal> {
        val current = call?.takeIf { it.callId == reject.callId }
        if (current == null) {
            if (fromSelf) buryLocked(reject.callId)
            return emptyList()
        }
        if (fromSelf) {
            if (current.ringing) end(EndReason.REJECTED_ELSEWHERE)
            return emptyList()
        }
        val leg = current.legs[reject.sender] ?: return emptyList()
        if (!leg.awaitingAnswer) return emptyList()
        val busy = reject.content == CallSignals.BUSY
        return closeLegLocked(
            current,
            leg.peer,
            if (busy) ParticipantState.BUSY else ParticipantState.DECLINED,
            if (busy) EndReason.PEER_BUSY else EndReason.PEER_REJECTED,
            tell = false,
        )
    }

    private fun onHangupLocked(hangup: CallSignal): List<OutgoingCallSignal> {
        val current = call?.takeIf { it.callId == hangup.callId && hangup.sender in it.legs }
        if (current == null) {
            buryLocked(peerKey(hangup.callId, hangup.sender))
            return emptyList()
        }
        return closeLegLocked(current, hangup.sender, ParticipantState.LEFT, EndReason.PEER_HANGUP, tell = false)
    }

    private suspend fun onRemoteCandidateLocked(signal: CallSignal) {
        val candidate = signal.iceCandidate() ?: return
        // The call's own peer: its candidates wait on its leg, ringing or not, where a stranger's
        // burst into the early buffer cannot push them out.
        val current = call?.takeIf { it.callId == signal.callId }
        val leg = current?.legs?.get(signal.sender)
        if (current != null && leg != null) {
            if (leg.remoteDescriptionSet && leg.rtc != null) {
                addCandidateLocked(current.callId, leg, candidate)
            } else if (leg.pendingCandidates.size < MAX_EARLY_CANDIDATES) {
                leg.pendingCandidates += candidate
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

    private suspend fun onRenegotiateLocked(offer: CallSignal): List<OutgoingCallSignal> {
        val current = call?.takeIf { it.callId == offer.callId } ?: return emptyList()
        val leg = current.legs[offer.sender] ?: return emptyList()
        val legState = current.status[leg.peer]
        if (legState != ParticipantState.CONNECTING && legState != ParticipantState.CONNECTED) return emptyList()
        val rtc = leg.rtc ?: return emptyList()
        // A voice call answers a renegotiation with its audio only: a peer turning its camera on
        // gets an answer that receives no video, which is all this slice can show (D6).
        val answer = try {
            rtc.createAnswer(offer.content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "renegotiation of ${current.callId.take(8)} failed" }
            return emptyList()
        }
        return listOf(OutgoingCallSignal(CallSignal.Type.ANSWER, current.callId, current.recipients(), setOf(leg.peer), answer))
    }

    // ---- what the engine reports ----------------------------------------------------------------

    private fun listenerFor(callId: String, peer: HexKey) = object : RtcPeerListener {
        override fun onIceCandidate(candidate: CallSignals.IceCandidate) {
            scope.launch { onLocalCandidate(callId, peer, candidate) }
        }

        override fun onConnected() {
            scope.launch { onRtcConnected(callId, peer) }
        }

        override fun onFailed() {
            scope.launch { onRtcFailed(callId, peer) }
        }
    }

    private suspend fun onLocalCandidate(callId: String, peer: HexKey, candidate: CallSignals.IceCandidate) {
        val out = mutex.withLock {
            val current = call?.takeIf { it.callId == callId && peer in it.legs } ?: return
            // NIP-AC: a candidate names only the peer its connection is with.
            OutgoingCallSignal(CallSignal.Type.ICE_CANDIDATE, callId, setOf(peer), setOf(peer), CallSignals.encodeCandidate(candidate))
                .takeIf { current.status[peer]?.live == true }
        }
        out?.let { publish(it) }
    }

    private suspend fun onRtcConnected(callId: String, peer: HexKey) = mutex.withLock {
        val current = call?.takeIf { it.callId == callId } ?: return@withLock
        val leg = current.legs[peer] ?: return@withLock
        if (current.status[peer] != ParticipantState.CONNECTING) return@withLock
        cancelTimer(legTimer(peer))
        val at = now()
        leg.connectedAt = at
        if (current.connectedAt == null) current.connectedAt = at
        current.joined += peer
        current.status[peer] = ParticipantState.CONNECTED
        publishStateLocked()
    }

    private suspend fun onRtcFailed(callId: String, peer: HexKey) {
        val out = mutex.withLock {
            val current = call?.takeIf { it.callId == callId } ?: return
            val legState = current.status[peer]
            if (peer !in current.legs || (legState != ParticipantState.CONNECTING && legState != ParticipantState.CONNECTED)) return
            closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.CONNECTION_FAILED, tell = true)
        }
        out.forEach { publish(it) }
    }

    // ---- legs -----------------------------------------------------------------------------------

    /**
     * Closes [peer]'s leg of [current] as [as], telling them with a hangup when [tell], and ends
     * the call with [reason] when nobody is left in it. Under [mutex].
     */
    private fun closeLegLocked(
        current: Call,
        peer: HexKey,
        `as`: ParticipantState,
        reason: EndReason,
        tell: Boolean,
    ): List<OutgoingCallSignal> {
        val leg = current.legs.remove(peer) ?: return emptyList()
        cancelTimer(legTimer(peer))
        leg.rtc?.close()
        current.status[peer] = `as`
        earlyCandidates.remove(peer)
        val out = if (tell) listOf(hangupTo(current, setOf(peer))) else emptyList()
        if (current.ringing && current.legs.isEmpty()) {
            end(reason)
        } else if (!current.ringing && current.status.values.none { it.live }) {
            end(reason)
        } else {
            publishStateLocked()
        }
        return out
    }

    // ---- timeouts -------------------------------------------------------------------------------

    private fun legTimer(peer: HexKey) = "leg:$peer"

    private fun armTimer(key: String, callId: String, after: Duration, onTimeout: suspend () -> Unit) {
        timers.remove(key)?.cancel()
        timers[key] = scope.launch {
            delay(after)
            val out = mutex.withLock {
                if (call?.callId != callId) return@launch
                timers.remove(key)
                pendingTimeoutSignals.clear()
                onTimeout()
                pendingTimeoutSignals.toList().also { pendingTimeoutSignals.clear() }
            }
            out.forEach { publish(it) }
        }
    }

    private fun cancelTimer(key: String) {
        timers.remove(key)?.cancel()
    }

    private fun cancelAllTimers() {
        timers.values.forEach { it.cancel() }
        timers.clear()
    }

    private fun onLegRingTimeoutLocked(callId: String, peer: HexKey) {
        val current = call?.takeIf { it.callId == callId } ?: return
        val leg = current.legs[peer] ?: return
        if (!leg.awaitingAnswer || current.status[peer] != ParticipantState.RINGING) return
        // NIP-AC: the caller's timeout hangs up, so the callee stops ringing at once.
        pendingTimeoutSignals += closeLegLocked(current, peer, ParticipantState.NO_ANSWER, EndReason.TIMEOUT, tell = true)
    }

    private fun onLegConnectTimeoutLocked(callId: String, peer: HexKey) {
        val current = call?.takeIf { it.callId == callId } ?: return
        if (current.status[peer] != ParticipantState.CONNECTING) return
        pendingTimeoutSignals += closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.CONNECTION_FAILED, tell = true)
    }

    private suspend fun failOffer(callId: String, peer: HexKey) = mutex.withLock {
        val current = call?.takeIf { it.callId == callId } ?: return@withLock
        if (current.legs[peer]?.awaitingAnswer == true && current.status[peer] == ParticipantState.RINGING) {
            logger.w { "no relay took the offer for ${callId.take(8)}" }
            closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.CONNECTION_FAILED, tell = false)
        }
    }

    // ---- helpers, all under [mutex] -------------------------------------------------------------

    private fun isFreeLocked(): Boolean = (call == null).also { free -> if (free) resetJob?.cancel() }

    /** Writes [call] out as the [CallState] the screens follow. */
    private fun publishStateLocked() {
        val current = call ?: return
        val participants = current.status.toMap()
        _state.value = when {
            current.ringing -> CallState.Incoming(
                current.callId, current.peer, current.callType, participants, current.roomId, current.group,
            )
            current.connectedAt != null && participants.values.any { it == ParticipantState.CONNECTED } -> CallState.Connected(
                current.callId, current.peer, current.callType, current.outgoing, current.connectedAt!!, participants, current.roomId, current.group,
            )
            current.outgoing && participants.values.none { it == ParticipantState.CONNECTING || it == ParticipantState.CONNECTED } ->
                CallState.Offering(current.callId, current.peer, current.callType, participants, current.roomId, current.group)
            else -> CallState.Connecting(
                current.callId, current.peer, current.callType, current.outgoing, participants, current.roomId, current.group,
            )
        }
    }

    private fun rejectTo(current: Call) =
        OutgoingCallSignal(CallSignal.Type.REJECT, current.callId, current.recipients(), current.recipients() + me, "")

    /** Closes what a start or an answer opened on [leg], without ending the call: a cancelled caller. */
    private fun abandonLocked(target: Call, leg: Leg) {
        leg.rtc?.close()
        leg.rtc = null
        leg.awaitingAnswer = false
        if (target.legs.values.none { it.rtc != null }) engine.dispose()
    }

    /** Remembers a call as over, so its offer never rings: a call id, or a [peerKey]. */
    private fun buryLocked(key: String) {
        completedCallIds += key
        while (completedCallIds.size > MAX_COMPLETED) completedCallIds.remove(completedCallIds.first())
    }

    /** A call id as one peer's, for a hangup that only that peer's offer should heed. */
    private fun peerKey(callId: String, peer: HexKey) = "$callId/${peer.lowercase()}"

    /** A hangup naming everyone in [current], wrapped to [to]. */
    private fun hangupTo(current: Call, to: Set<HexKey>) =
        OutgoingCallSignal(CallSignal.Type.HANGUP, current.callId, current.recipients(), to, "")

    private fun drainEarlyCandidatesLocked(callId: String, leg: Leg) {
        val buffered = earlyCandidates.remove(leg.peer) ?: return
        leg.pendingCandidates += buffered.filter { it.callId == callId }.map { it.candidate }
    }

    private suspend fun flushPendingLocked(callId: String, leg: Leg) {
        val pending = leg.pendingCandidates.toList()
        leg.pendingCandidates.clear()
        pending.forEach { addCandidateLocked(callId, leg, it) }
    }

    private suspend fun addCandidateLocked(callId: String, leg: Leg, candidate: CallSignals.IceCandidate) {
        try {
            leg.rtc?.addIceCandidate(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.d(throwable = e) { "a candidate for ${callId.take(8)} did not apply" }
        }
    }

    /** Ends the current call here and nowhere else. Under [mutex]. */
    private fun end(reason: EndReason) {
        val ended = call ?: return
        cancelAllTimers()
        call = null
        ended.legs.values.forEach { it.rtc?.close() }
        ended.legs.clear()
        engine.dispose()
        _muted.value = false
        _held.value = false
        buryLocked(ended.callId)
        ended.status.keys.forEach { earlyCandidates.remove(it) }
        _state.value = CallState.Ended(ended.callId, ended.peer, reason, ended.roomId, ended.group)
        logger.i { "call ${ended.callId.take(8)} ended: $reason" }

        val record = CallRecord(
            callId = ended.callId,
            peer = ended.peer,
            callType = ended.callType,
            outgoing = ended.outgoing,
            startedAt = ended.startedAt,
            durationSeconds = ended.connectedAt?.let { now() - it },
            reason = reason,
            roomId = ended.roomId,
            group = ended.group,
            caller = ended.caller,
            joined = ended.joined.toSet(),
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

        private const val RING_TIMER = "ring"
        private const val MAX_COMPLETED = 256
        private const val MAX_EARLY_CANDIDATES = 64
        private const val MAX_EARLY_PEERS = 16
    }
}
