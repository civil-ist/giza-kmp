package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignals

/**
 * The one owner of a person's call: NIP-AC's state machine (nips#2301) over a [CallMediaEngine]
 * it knows only as an interface. docs/p2p-voice-calls.md, D2, and docs/p2p-group-calls.md, G1-G7.
 *
 * A call holds a *leg* -- one WebRTC connection and what it is waiting for -- per person it
 * connects with. A call between two people is a call with one leg; a group call is NIP-AC's full
 * mesh, a leg to every other person in it.
 *
 * The rules it keeps, from the NIP and from Amethyst's experience of it:
 *
 * - **State changes under [mutex]; publishing outside it.** Signing and relays are slow, and a
 *   candidate must not wait behind an offer's publication.
 * - **Ending is local.** [end] publishes nothing; the actions that end a call publish around it.
 * - **Two layers of candidate buffering.** A candidate for a call this device has no connection
 *   for yet waits in [earlyCandidates], keyed by sender; one for a connection with no remote
 *   description yet waits in its [Leg]. A new leg drains the first into the second, and the
 *   remote description flushes it.
 * - **A second offer during a call gets `busy`.** The call under way is not disturbed. A group
 *   offer in the room of the group call under way is the same call started twice, and the call
 *   whose caller has the lower key wins (G6).
 * - **Answering or declining tells this person's other devices.** The answer or reject is also
 *   wrapped to [me]; a device still ringing that receives its own key's answer stops, as
 *   [EndReason.ANSWERED_ELSEWHERE]. The user's own candidates and hangups are always ignored.
 * - **A group answer is everyone's news.** It goes to every member; another member hearing it
 *   connects to the one who answered, the lower key making the offer (G1).
 * - **Nobody joins who is not in the call or its room.** An offer or answer from a key that is
 *   neither one of the call's people nor a member of its room opens nothing (G5).
 * - **A dead call stays dead.** Its id is remembered, so a relay replaying its offer cannot ring.
 *   So is one ended before its offer got here: relays deliver out of order, and a peer's hangup,
 *   or this person's answer or decline from another device, can come first. A peer's hangup
 *   buries only that peer's offer, so a stranger cannot silence somebody else's call.
 * - **A cancelled start leaves nothing open.** A caller's scope cancelled while WebRTC makes a
 *   description closes the connections and releases the microphone before the cancellation goes on.
 * - **The microphone is released once, with the call.** A leg that closes closes its connection;
 *   only the call's end disposes the engine. A group call ends when its last leg does (G1).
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
    private val restartGrace: Duration = RESTART_GRACE,
    private val meshFallback: Duration = MESH_FALLBACK,
) {
    private val logger = Logger.withTag("CallManager")
    private val mutex = Mutex()
    private val self = me.lowercase()

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val _held = MutableStateFlow(false)
    /** Whether the platform put the call on hold: another call took the device (Telecom on Android). */
    val held: StateFlow<Boolean> = _held.asStateFlow()

    /** One WebRTC connection of a call, to one person. */
    private class Leg(val peer: HexKey, var remoteOffer: String? = null, val weOffered: Boolean = false) {
        var rtc: RtcPeer? = null
        var remoteDescriptionSet = false

        /** This side sent an offer on this leg and has not had its answer yet. */
        var awaitingAnswer = false
        val pendingCandidates = mutableListOf<CallSignals.IceCandidate>()
        var connectedAt: Long? = null

        /** The connection reported a drop it has not come back from. */
        var disconnected = false

        /** The send cap last applied to [rtc], so it is set only when it changes. */
        var bitrateCap: Int? = null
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

        /** Everyone in the call's room but this person: who may be let in (G5). */
        val roomMembers = mutableSetOf<HexKey>()

        /** This device is ringing for the call. */
        var ringing = false
        var quiet = false
        var connectedAt: Long? = null

        /** The caller's offer, kept for the answer this device sends as it joins, even after the caller left. */
        var callerOffer: String? = null

        /** Everyone audio has flowed with, for the call's record. */
        val joined = LinkedHashSet<HexKey>()

        /** The person the call is with, for [CallState.Active.peer]. */
        val peer: HexKey get() = if (!outgoing) caller else status.keys.first()

        /** The `room` tag of the call's events, for a group call (G4). */
        val roomHint: String? get() = if (group) roomId?.let(CallRooms::hintOf) else null

        /** The room whose members alone the call's wraps go to, for a group call (G5). */
        val groupRoomId: String? get() = if (group) roomId else null

        /** Members removed from the room during the call: never let back in by it (G5). */
        val removed = mutableSetOf<HexKey>()

        /** Everyone the call's `p` tags name, as this person sends them: everyone but this person. */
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
    suspend fun startCall(peer: HexKey, callType: CallType = CallType.VOICE): Boolean =
        startCall(CallTarget.Direct(peer), callType)

    /**
     * Calls [target]: one person, or a group's invitees, each with a leg and an offer of its own
     * (G1). False when a call is already under way, the target is empty or past the cap (G3), or
     * the engine refused.
     */
    suspend fun startCall(target: CallTarget, callType: CallType = CallType.VOICE): Boolean {
        val out = mutex.withLock {
            if (!isFreeLocked()) return false
            val callId = newCallId()
            val started = when (target) {
                is CallTarget.Direct -> Call(callId, callType, self, true, now(), null, group = false).also {
                    it.status[target.peer.lowercase()] = ParticipantState.RINGING
                }
                is CallTarget.Group -> Call(callId, callType, self, true, now(), target.roomId, group = true).also { group ->
                    target.invitees.map { it.lowercase() }.filter { it != self }.forEach { group.status[it] = ParticipantState.RINGING }
                    group.roomMembers += (target.roomMembers + target.invitees).map { it.lowercase() }.filter { it != self }
                }
            }
            placeLocked(started) ?: return false
        }
        out.forEach { offer -> publish(offer) { delivered -> if (!delivered) failOffer(offer.callId, offer.wrapTo.single()) } }
        return true
    }

    /**
     * Joins the group call [callId] in [roomId] that [present] said they are in
     * (docs/p2p-group-calls.md, Phase 7): an offer to each of them, which each lets in as a member
     * of the call's room (G5). A call this person declined or left may be joined again. False when
     * a call is already under way here, nobody is left to join, the call is full (G3), or the
     * engine refused.
     */
    suspend fun joinCall(
        callId: String,
        roomId: String,
        present: Collection<HexKey>,
        roomMembers: Collection<HexKey>,
        callType: CallType = CallType.VOICE,
    ): Boolean {
        val out = mutex.withLock {
            if (!isFreeLocked() || !CallSignals.isValidCallId(callId)) return false
            val peers = present.map { it.lowercase() }.filter { it != self }.distinct()
            if (peers.isEmpty() || peers.size > CallRooms.MAX_MESH - 1) return false
            completedCallIds.removeAll { it == callId || it.startsWith("$callId/") }
            val joining = Call(callId, callType, peers.first(), true, now(), roomId, group = true)
            peers.forEach { joining.status[it] = ParticipantState.RINGING }
            joining.roomMembers += (roomMembers + peers).map { it.lowercase() }.filter { it != self }
            placeLocked(joining) ?: return false
        }
        out.forEach { offer -> publish(offer) { delivered -> if (!delivered) failOffer(offer.callId, offer.wrapTo.single()) } }
        return true
    }

    /**
     * Makes [placed] the call, with a leg and an offer to each person in its status: the offers
     * to publish, or null when it holds too few or too many people or the engine refused.
     */
    private suspend fun placeLocked(placed: Call): List<OutgoingCallSignal>? {
        if (placed.status.isEmpty() || placed.status.size > CallRooms.MAX_MESH - 1) return null
        placed.status.keys.forEach { placed.legs[it] = Leg(it, weOffered = true) }
        call = placed
        val offers = mutableListOf<Pair<HexKey, String>>()
        try {
            val servers = iceServers()
            for (leg in placed.legs.values) {
                val rtc = engine.createPeer(servers, listenerFor(placed.callId, leg.peer))
                leg.rtc = rtc
                offers += leg.peer to rtc.createOffer()
                leg.awaitingAnswer = true
            }
        } catch (e: CancellationException) {
            placed.legs.values.forEach { it.rtc?.close() }
            engine.dispose()
            call = null
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "could not start a call" }
            end(EndReason.ERROR)
            return null
        }
        applyBitrateLocked(placed)
        publishStateLocked()
        return offers.map { (peer, sdp) ->
            armTimer(legTimer(peer), placed.callId, ringTimeout) { onLegRingTimeoutLocked(placed.callId, peer) }
            OutgoingCallSignal(CallSignal.Type.OFFER, placed.callId, placed.recipients(), setOf(peer), sdp, placed.callType, placed.roomHint, placed.groupRoomId)
        }
    }

    /**
     * Rings [peer] into the group call under way (G1, inviting): an offer naming everyone in the
     * call and them, wrapped to them alone. False when there is no group call to invite into, they
     * are not of its room or are already in it, or the call is full (G3).
     */
    suspend fun invite(peer: HexKey): Boolean {
        val out = mutex.withLock {
            val current = call?.takeIf { it.group && !it.ringing } ?: return false
            val target = peer.lowercase()
            if (target == self || target !in current.roomMembers) return false
            if (current.status[target]?.let { it.live && it != ParticipantState.INVITED } == true) return false
            if (current.status.count { it.value.live } + 1 > CallRooms.MAX_MESH - 1) return false
            current.status[target] = ParticipantState.RINGING
            val leg = Leg(target, weOffered = true).also { current.legs[target] = it }
            val sdp = try {
                val rtc = engine.createPeer(iceServers(), listenerFor(current.callId, target))
                leg.rtc = rtc
                rtc.createOffer().also { leg.awaitingAnswer = true }
            } catch (e: CancellationException) {
                current.legs.remove(target)?.rtc?.close()
                current.status[target] = ParticipantState.INVITED
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "could not invite ${target.take(8)}" }
                current.legs.remove(target)?.rtc?.close()
                current.status[target] = ParticipantState.UNREACHABLE
                publishStateLocked()
                return false
            }
            applyBitrateLocked(current)
            publishStateLocked()
            armTimer(legTimer(target), current.callId, ringTimeout) { onLegRingTimeoutLocked(current.callId, target) }
            OutgoingCallSignal(CallSignal.Type.OFFER, current.callId, current.recipients(), setOf(target), sdp, current.callType, current.roomHint, current.groupRoomId)
        }
        publish(out) { delivered -> if (!delivered) failOffer(out.callId, peer.lowercase()) }
        return true
    }

    /** Answers the call that is ringing. */
    suspend fun accept() {
        val out = mutex.withLock {
            val ringing = call?.takeIf { it.ringing } ?: return
            acceptLocked(ringing) ?: return
        }
        out.forEach { publish(it) }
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

    /** How loud each connected person is now, from 0 to 1, for the speaking ring (G7). */
    suspend fun audioLevels(): Map<HexKey, Double> {
        val connected = mutex.withLock {
            val current = call ?: return emptyMap()
            current.legs.values.filter { current.status[it.peer] == ParticipantState.CONNECTED }.mapNotNull { leg -> leg.rtc?.let { leg.peer to it } }
        }
        return connected.mapNotNull { (peer, rtc) ->
            val level = try {
                rtc.audioLevel()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            level?.let { peer to it }
        }.toMap()
    }

    // ---- what arrives ---------------------------------------------------------------------------

    /**
     * A NIP-AC event [mobi.giza.compose.nostr.call.CallSignalReceiver] passed on, with the room it
     * resolved for an offer (G4). A group offer with no room is not rung.
     */
    suspend fun onSignal(signal: CallSignal, room: CallRoom? = null) {
        val fromSelf = signal.sender.equals(me, ignoreCase = true)
        val out: List<OutgoingCallSignal> = mutex.withLock {
            when (signal.type) {
                CallSignal.Type.OFFER -> if (fromSelf) emptyList() else onOfferLocked(signal, room)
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

    /**
     * The room's members are now [members] (G5): someone no longer among them leaves the call at
     * once, with nothing more sent to them or taken from them, and someone new may be invited.
     */
    suspend fun onMembersChanged(roomId: String, members: Set<HexKey>) {
        val out = mutex.withLock {
            val current = call?.takeIf { it.roomId == roomId && it.group } ?: return
            val now = members.map { it.lowercase() }.filter { it != self }.toSet()
            current.roomMembers.clear()
            current.roomMembers += now - current.removed
            removeLocked(current, current.status.keys.filter { it !in now }.toSet())
        }
        out.forEach { publish(it) }
    }

    /** [keys] are being removed from [roomId] (G5): out of the call now, before the commit lands. */
    suspend fun onMembersLeft(roomId: String, keys: Set<HexKey>) {
        val out = mutex.withLock {
            val current = call?.takeIf { it.roomId == roomId && it.group } ?: return
            removeLocked(current, keys.map { it.lowercase() }.filter { it != self }.toSet())
        }
        out.forEach { publish(it) }
    }

    private fun removeLocked(current: Call, keys: Set<HexKey>): List<OutgoingCallSignal> {
        current.removed += keys
        current.roomMembers -= keys
        return keys.filter { current.status[it]?.live == true }.flatMap { peer ->
            if (call !== current) return@flatMap emptyList()
            if (peer in current.legs) {
                closeLegLocked(current, peer, ParticipantState.LEFT, EndReason.PEER_HANGUP, tell = false)
            } else {
                cancelTimer(legTimer(peer))
                current.status[peer] = ParticipantState.LEFT
                settleLocked(current, EndReason.PEER_HANGUP)
                emptyList()
            }
        }
    }

    /** Whether [callId] is the call under way: its offers are the call's own, never a new ring. */
    fun isOngoing(callId: String): Boolean = (_state.value as? CallState.Active)?.callId == callId

    private suspend fun onOfferLocked(offer: CallSignal, room: CallRoom?): List<OutgoingCallSignal> {
        if (offer.callId in completedCallIds || peerKey(offer.callId, offer.sender) in completedCallIds) return emptyList()
        val out = mutableListOf<OutgoingCallSignal>()
        var yielded = false
        val current = call
        if (current != null) {
            if (current.callId == offer.callId) return onMeshOfferLocked(current, offer)
            val sameRoom = room != null && current.group && current.roomId == room.roomId
            when {
                // Both placed a call in this room at once: the lower key's call goes on (G6).
                sameRoom && current.outgoing && !current.ringing && current.status.values.none { it.connectingOrConnected() } -> {
                    if (offer.sender >= self) return emptyList()
                    logger.i { "glare in ${room!!.roomId.take(8)}: joining ${offer.callId.take(8)}" }
                    out += hangupTo(current, current.recipients())
                    end(EndReason.HANGUP, record = false)
                    yielded = true
                }
                // Rung for two calls in one room: the lower caller's is the call (G6).
                sameRoom && current.ringing -> {
                    if (offer.sender >= current.caller) return emptyList()
                    end(EndReason.PEER_HANGUP, record = false)
                }
                else -> {
                    logger.i { "busy: declining ${offer.callId.take(8)} from ${offer.sender.take(8)}" }
                    val members = offer.groupMembers - self
                    return listOf(OutgoingCallSignal(CallSignal.Type.REJECT, offer.callId, members, members, CallSignals.BUSY))
                }
            }
        }
        if (offer.isGroup && room == null) {
            logger.i { "group call ${offer.callId.take(8)} not rung: no room of this person's fits it (G4)" }
            return out
        }
        val group = offer.isGroup || room?.group == true
        if (group) {
            // Every person the offer names must be of its room, and the call within the cap (G3, G5).
            val members = room!!.members.map { it.lowercase() }.toSet()
            if (offer.groupMembers.size > CallRooms.MAX_MESH || (offer.groupMembers - self).any { it !in members }) {
                logger.w { "group call ${offer.callId.take(8)} not rung: names people outside its room, or too many" }
                return out
            }
        }
        resetJob?.cancel()
        val ringing = Call(
            callId = offer.callId,
            callType = offer.callType ?: CallType.VOICE,
            caller = offer.sender,
            outgoing = false,
            startedAt = now(),
            roomId = room?.roomId,
            group = group,
        )
        ringing.ringing = true
        ringing.quiet = room?.quiet == true
        ringing.callerOffer = offer.content
        ringing.status[offer.sender] = ParticipantState.RINGING
        if (group) {
            (offer.recipients - self - offer.sender).forEach { ringing.status[it] = ParticipantState.INVITED }
            ringing.roomMembers += room!!.members.map { it.lowercase() }.filter { it != self }
        }
        ringing.legs[offer.sender] = Leg(offer.sender, remoteOffer = offer.content)
        call = ringing
        publishStateLocked()
        // The callee's timeout is local: the caller's own ends its side (NIP-AC).
        armTimer(RING_TIMER, ringing.callId, ringTimeout) { if (call?.ringing == true) end(EndReason.TIMEOUT) }
        // Whoever the caller rang and this device never heard from has not answered by now.
        if (group) armTimer(INVITED_TIMER, ringing.callId, ringTimeout) { onInvitedTimeoutLocked(ringing.callId) }
        if (yielded) acceptLocked(ringing)?.let { out += it }
        return out
    }

    /**
     * An offer for the call under way: another member connecting to this person (callee to
     * callee), or someone already in the call inviting this person's other device -- or, while
     * this device rings, a member whose offer waits for the answer (G1).
     */
    private suspend fun onMeshOfferLocked(current: Call, offer: CallSignal): List<OutgoingCallSignal> {
        val from = offer.sender
        if (!current.group || from == current.caller && current.ringing || !admitsLocked(current, from)) return emptyList()
        val existing = current.legs[from]
        if (existing == null && !roomForLegLocked(current, from)) {
            // Full (G3): however many of the room offer, this device holds MAX_MESH - 1 legs. Busy
            // closes the offerer's leg to this person at once rather than at its timeout.
            return listOf(OutgoingCallSignal(CallSignal.Type.REJECT, current.callId, current.recipients(), setOf(from), CallSignals.BUSY, roomHint = current.roomHint, roomId = current.groupRoomId))
        }
        if (existing != null) {
            // Both offered at once (the fallback crossed their offer): the lower key's offer stands.
            if (!(existing.awaitingAnswer && from < self)) return emptyList()
            current.legs.remove(from)
            existing.rtc?.close()
        }
        admitNamedLocked(current, offer.recipients)
        current.status[from] = ParticipantState.JOINED
        val leg = Leg(from, remoteOffer = offer.content).also { current.legs[from] = it }
        if (current.ringing) {
            publishStateLocked()
            return emptyList()
        }
        val out = answerLegLocked(current, leg)
        publishStateLocked()
        return out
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
        val leg = current.legs[answer.sender]
        if (leg != null && leg.awaitingAnswer) return applyAnswerLocked(current, leg, answer.content)
        if (!current.group || leg != null || !admitsLocked(current, answer.sender)) return emptyList()

        // Someone answered the group's call: they have joined, and the mesh reaches them (G1).
        admitNamedLocked(current, answer.recipients)
        val state = current.status[answer.sender]
        if (state != null && state.connectingOrConnected()) return emptyList()
        if (!roomForLegLocked(current, answer.sender)) return emptyList()
        current.status[answer.sender] = ParticipantState.JOINED
        val out = if (current.ringing) emptyList() else connectToLocked(current, answer.sender)
        if (call === current) publishStateLocked()
        return out
    }

    private suspend fun applyAnswerLocked(current: Call, leg: Leg, sdp: String): List<OutgoingCallSignal> {
        val rtc = leg.rtc ?: return emptyList()
        try {
            rtc.setRemoteAnswer(sdp)
            leg.awaitingAnswer = false
            leg.remoteDescriptionSet = true
            flushPendingLocked(current.callId, leg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "the answer to ${current.callId.take(8)} did not apply" }
            return closeLegLocked(current, leg.peer, ParticipantState.UNREACHABLE, EndReason.ERROR, tell = true)
        }
        val state = current.status[leg.peer]
        if (state != ParticipantState.CONNECTING && state != ParticipantState.CONNECTED) {
            current.status[leg.peer] = ParticipantState.CONNECTING
            armTimer(legTimer(leg.peer), current.callId, connectTimeout) { onLegConnectTimeoutLocked(current.callId, leg.peer) }
        }
        publishStateLocked()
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
        val busy = reject.content == CallSignals.BUSY
        val declined = if (busy) ParticipantState.BUSY else ParticipantState.DECLINED
        val leg = current.legs[reject.sender]
        if (leg != null) {
            if (!leg.awaitingAnswer) return emptyList()
            return closeLegLocked(current, leg.peer, declined, if (busy) EndReason.PEER_BUSY else EndReason.PEER_REJECTED, tell = false)
        }
        // Another member declined the group's call: shown, and nothing else changes (G2).
        if (current.group && current.status[reject.sender] == ParticipantState.INVITED) {
            current.status[reject.sender] = declined
            publishStateLocked()
        }
        return emptyList()
    }

    private fun onHangupLocked(hangup: CallSignal): List<OutgoingCallSignal> {
        val current = call?.takeIf { it.callId == hangup.callId }
        val from = hangup.sender
        if (current != null && from in current.legs) {
            return closeLegLocked(current, from, ParticipantState.LEFT, EndReason.PEER_HANGUP, tell = false)
        }
        if (current != null && current.group && current.status[from]?.live == true) {
            // A member this device had no connection with left (G1, partial disconnects).
            cancelTimer(legTimer(from))
            current.status[from] = ParticipantState.LEFT
            settleLocked(current, EndReason.PEER_HANGUP)
            return emptyList()
        }
        buryLocked(peerKey(hangup.callId, from))
        return emptyList()
    }

    private suspend fun onRemoteCandidateLocked(signal: CallSignal) {
        val candidate = signal.iceCandidate() ?: return
        // A leg's own peer: its candidates wait on its leg, ringing or not, where a stranger's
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
        if (current.status[leg.peer]?.connectingOrConnected() != true) return emptyList()
        val rtc = leg.rtc ?: return emptyList()
        // A voice call answers a renegotiation with its audio only: a peer turning its camera on
        // gets an answer that receives no video, which is all this slice can show (D6). An ICE
        // restart is a renegotiation too (G7).
        val answer = try {
            rtc.createAnswer(offer.content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "renegotiation of ${current.callId.take(8)} failed" }
            return emptyList()
        }
        return listOf(OutgoingCallSignal(CallSignal.Type.ANSWER, current.callId, current.recipients(), setOf(leg.peer), answer, roomHint = current.roomHint, roomId = current.groupRoomId))
    }

    // ---- joining a call -------------------------------------------------------------------------

    /**
     * Answers [ringing]: the caller's offer, then every member's offer that waited for it, then a
     * connection to everyone already known to have joined (G1). Null when answering the caller
     * failed or was cancelled; a failed one ends the call, a cancelled one leaves it ringing.
     */
    private suspend fun acceptLocked(ringing: Call): List<OutgoingCallSignal>? {
        val callerLeg = ringing.legs[ringing.caller]
        var held = emptyList<CallSignals.IceCandidate>()
        val answer = try {
            if (callerLeg != null) {
                val rtc = engine.createPeer(iceServers(), listenerFor(ringing.callId, callerLeg.peer))
                callerLeg.rtc = rtc
                val sdp = rtc.createAnswer(callerLeg.remoteOffer!!)
                callerLeg.remoteDescriptionSet = true
                drainEarlyCandidatesLocked(ringing.callId, callerLeg)
                held = callerLeg.pendingCandidates.toList()
                flushPendingLocked(ringing.callId, callerLeg)
                sdp
            } else {
                // The caller left while this device rang, and others are in the call: the answer is
                // still how they learn this person joined, so one is made and its connection closed.
                val scratch = engine.createPeer(iceServers(), NoListener)
                try {
                    scratch.createAnswer(ringing.callerOffer!!)
                } finally {
                    scratch.close()
                }
            }
        } catch (e: CancellationException) {
            // Still ringing: the person can answer again, and the next connection needs every
            // candidate this one was given. Nothing new arrives meanwhile: this holds the lock.
            if (callerLeg != null) {
                callerLeg.rtc?.close()
                callerLeg.rtc = null
                callerLeg.remoteDescriptionSet = false
                if (held.isNotEmpty()) {
                    callerLeg.pendingCandidates.clear()
                    callerLeg.pendingCandidates += held
                }
            }
            if (ringing.legs.values.none { it.rtc != null }) engine.dispose()
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "could not answer ${ringing.callId.take(8)}" }
            end(EndReason.ERROR)
            return null
        }
        // Answered: from here the call is no longer ringing, so a cancelled accept would lose the
        // answer and leave the caller ringing to its timeout. The rest runs whatever the caller does.
        return withContext(NonCancellable) {
            ringing.ringing = false
            cancelTimer(RING_TIMER)
            val out = mutableListOf<OutgoingCallSignal>()
            if (callerLeg != null) {
                ringing.status[callerLeg.peer] = ParticipantState.CONNECTING
                armTimer(legTimer(callerLeg.peer), ringing.callId, connectTimeout) { onLegConnectTimeoutLocked(ringing.callId, callerLeg.peer) }
            }
            // NIP-AC: a group answer goes to every member, and to this person's own devices.
            out += OutgoingCallSignal(CallSignal.Type.ANSWER, ringing.callId, ringing.recipients(), ringing.recipients() + self, answer, roomHint = ringing.roomHint, roomId = ringing.groupRoomId)
            if (ringing.group) {
                for (leg in ringing.legs.values.toList()) {
                    if (call !== ringing) break
                    if (leg.peer != ringing.caller && leg.rtc == null && leg.remoteOffer != null) out += answerLegLocked(ringing, leg)
                }
                for (peer in ringing.status.filterValues { it == ParticipantState.JOINED }.keys.toList()) {
                    if (call !== ringing) break
                    if (peer !in ringing.legs) out += connectToLocked(ringing, peer)
                }
            }
            if (call === ringing) {
                applyBitrateLocked(ringing)
                publishStateLocked()
            }
            out
        }
    }

    /** Answers [leg]'s waiting offer: a member connecting to this person (G1). */
    private suspend fun answerLegLocked(current: Call, leg: Leg): List<OutgoingCallSignal> {
        val sdp = try {
            val rtc = engine.createPeer(iceServers(), listenerFor(current.callId, leg.peer))
            leg.rtc = rtc
            val answer = rtc.createAnswer(leg.remoteOffer!!)
            leg.remoteDescriptionSet = true
            drainEarlyCandidatesLocked(current.callId, leg)
            flushPendingLocked(current.callId, leg)
            answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "could not answer ${leg.peer.take(8)} in ${current.callId.take(8)}" }
            return closeLegLocked(current, leg.peer, ParticipantState.UNREACHABLE, EndReason.ERROR, tell = true)
        }
        current.status[leg.peer] = ParticipantState.CONNECTING
        armTimer(legTimer(leg.peer), current.callId, connectTimeout) { onLegConnectTimeoutLocked(current.callId, leg.peer) }
        applyBitrateLocked(current)
        return listOf(OutgoingCallSignal(CallSignal.Type.ANSWER, current.callId, current.recipients(), setOf(leg.peer), sdp, roomHint = current.roomHint, roomId = current.groupRoomId))
    }

    /**
     * Connects to [peer], who joined the call. NIP-AC's glare rule has the lower key offer, so
     * this person offers to a higher key at once. To a lower key it gives [meshFallback] for that
     * key's offer, then offers itself: a member who joined by invitation, or whose offer arrived
     * after this person's answer, never heard this person join, and would wait forever. Should
     * both offers cross, the lower key's stands (G1).
     */
    private suspend fun connectToLocked(current: Call, peer: HexKey): List<OutgoingCallSignal> {
        if (!roomForLegLocked(current, peer)) return emptyList()
        if (self > peer) {
            armTimer(legTimer(peer), current.callId, meshFallback) { onMeshFallbackLocked(current.callId, peer) }
            return emptyList()
        }
        return offerToLocked(current, peer)
    }

    private suspend fun offerToLocked(current: Call, peer: HexKey): List<OutgoingCallSignal> {
        if (!roomForLegLocked(current, peer)) return emptyList()
        val leg = Leg(peer, weOffered = true).also { current.legs[peer] = it }
        val sdp = try {
            val rtc = engine.createPeer(iceServers(), listenerFor(current.callId, peer))
            leg.rtc = rtc
            rtc.createOffer().also { leg.awaitingAnswer = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "could not offer to ${peer.take(8)} in ${current.callId.take(8)}" }
            return closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.ERROR, tell = false)
        }
        current.status[peer] = ParticipantState.CONNECTING
        armTimer(legTimer(peer), current.callId, connectTimeout) { onLegConnectTimeoutLocked(current.callId, peer) }
        applyBitrateLocked(current)
        return listOf(OutgoingCallSignal(CallSignal.Type.OFFER, current.callId, current.recipients(), setOf(peer), sdp, current.callType, current.roomHint, current.groupRoomId))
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

        override fun onDisconnected() {
            scope.launch { onRtcDisconnected(callId, peer) }
        }
    }

    private suspend fun onLocalCandidate(callId: String, peer: HexKey, candidate: CallSignals.IceCandidate) {
        val out = mutex.withLock {
            val current = call?.takeIf { it.callId == callId && peer in it.legs } ?: return
            // NIP-AC: a candidate names only the peer its connection is with.
            OutgoingCallSignal(CallSignal.Type.ICE_CANDIDATE, callId, setOf(peer), setOf(peer), CallSignals.encodeCandidate(candidate), roomId = current.groupRoomId)
                .takeIf { current.status[peer]?.live == true }
        }
        out?.let { publish(it) }
    }

    private suspend fun onRtcConnected(callId: String, peer: HexKey) = mutex.withLock {
        val current = call?.takeIf { it.callId == callId } ?: return@withLock
        val leg = current.legs[peer] ?: return@withLock
        leg.disconnected = false
        cancelTimer(restartTimer(peer))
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
            if (peer !in current.legs || current.status[peer]?.connectingOrConnected() != true) return
            closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.CONNECTION_FAILED, tell = true)
        }
        out.forEach { publish(it) }
    }

    /**
     * A leg's connection dropped. If it is still down after [restartGrace], the side that made the
     * leg's offer restarts ICE on it with a renegotiation (G7); the other side answers that.
     */
    private suspend fun onRtcDisconnected(callId: String, peer: HexKey) = mutex.withLock {
        val current = call?.takeIf { it.callId == callId } ?: return@withLock
        val leg = current.legs[peer] ?: return@withLock
        if (current.status[peer] != ParticipantState.CONNECTED) return@withLock
        leg.disconnected = true
        if (!leg.weOffered) return@withLock
        armTimer(restartTimer(peer), callId, restartGrace) { onRestartDueLocked(callId, peer) }
    }

    private suspend fun onRestartDueLocked(callId: String, peer: HexKey) {
        val current = call?.takeIf { it.callId == callId } ?: return
        val leg = current.legs[peer]?.takeIf { it.disconnected && !it.awaitingAnswer } ?: return
        val rtc = leg.rtc ?: return
        val sdp = try {
            rtc.createIceRestartOffer()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.w(throwable = e) { "ICE restart to ${peer.take(8)} failed" }
            return
        }
        leg.awaitingAnswer = true
        logger.i { "restarting ICE to ${peer.take(8)} in ${callId.take(8)}" }
        pendingTimeoutSignals += OutgoingCallSignal(CallSignal.Type.RENEGOTIATE, callId, current.recipients(), setOf(peer), sdp, roomHint = current.roomHint, roomId = current.groupRoomId)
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
        cancelTimer(restartTimer(peer))
        leg.rtc?.close()
        current.status[peer] = `as`
        earlyCandidates.remove(peer)
        val out = if (tell) listOf(hangupTo(current, setOf(peer))) else emptyList()
        if (!settleLocked(current, reason)) applyBitrateLocked(current)
        return out
    }

    /**
     * Ends [current] when nobody is left who could talk: ringing, when the caller's offer is gone
     * and nobody has joined; otherwise, when nobody is ringing, joined, connecting or connected
     * (G1). Returns whether it ended. Under [mutex].
     */
    private fun settleLocked(current: Call, reason: EndReason): Boolean {
        if (call !== current) return true
        val over = if (current.ringing) {
            current.legs.isEmpty() && current.status.values.none { it == ParticipantState.JOINED }
        } else {
            current.status.values.none { it.keepsCallAlive() }
        }
        if (over) end(endReasonOf(current, reason)) else publishStateLocked()
        return over
    }

    /** Why [current] ended, when its last leg closed for [reason]: for a call nobody answered, why nobody did. */
    private fun endReasonOf(current: Call, reason: EndReason): EndReason {
        if (current.connectedAt != null || !current.outgoing) return reason
        val states = current.status.values
        return when {
            ParticipantState.DECLINED in states -> EndReason.PEER_REJECTED
            ParticipantState.BUSY in states -> EndReason.PEER_BUSY
            ParticipantState.NO_ANSWER in states -> EndReason.TIMEOUT
            else -> reason
        }
    }

    /**
     * The send cap for [current]'s mesh: none for a few people, [MESH_BITRATE] past
     * [UNCAPPED_LEGS], so each stream of a bigger mesh asks less of the uplink (G7).
     */
    private fun applyBitrateLocked(current: Call) {
        val open = current.legs.values.filter { it.rtc != null }
        val cap = if (open.size > UNCAPPED_LEGS) MESH_BITRATE else null
        for (leg in open) {
            if (leg.bitrateCap == cap) continue
            leg.bitrateCap = cap
            runCatching { leg.rtc?.setMaxBitrate(cap) }.onFailure { logger.d(throwable = it) { "bitrate cap not applied" } }
        }
    }

    /**
     * Whether [current] can hold a leg to [peer]: one it has, or a new one within MAX_MESH - 1
     * (G3). [admitsLocked] decides who may be in a call; this decides how many this device
     * connects to, however they came -- offering, answering, or joining past the caller's count.
     */
    private fun roomForLegLocked(current: Call, peer: HexKey): Boolean =
        peer in current.legs || current.legs.size < CallRooms.MAX_MESH - 1

    /** Whether [key] may be in [current]: one of its people, or a member of its room (G5). */
    private fun admitsLocked(current: Call, key: HexKey): Boolean =
        key != self && key !in current.removed && (key in current.status || key in current.roomMembers)

    /** Adds the members of the room that [named] names and the call does not know yet, as invited. */
    private fun admitNamedLocked(current: Call, named: Set<HexKey>) {
        for (key in named) {
            if (key != self && key !in current.status && key !in current.removed && key in current.roomMembers) current.status[key] = ParticipantState.INVITED
        }
    }

    // ---- timeouts -------------------------------------------------------------------------------

    private fun legTimer(peer: HexKey) = "leg:$peer"

    private fun restartTimer(peer: HexKey) = "restart:$peer"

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

    /** A lower key that joined sent no offer in time: this person offers instead (G1). */
    private suspend fun onMeshFallbackLocked(callId: String, peer: HexKey) {
        val current = call?.takeIf { it.callId == callId && !it.ringing } ?: return
        if (peer in current.legs || current.status[peer] != ParticipantState.JOINED) return
        pendingTimeoutSignals += offerToLocked(current, peer)
        if (call === current) publishStateLocked()
    }

    /** Whoever a group's caller rang and this device never heard from did not answer (G2). */
    private fun onInvitedTimeoutLocked(callId: String) {
        val current = call?.takeIf { it.callId == callId } ?: return
        current.status.entries.filter { it.value == ParticipantState.INVITED }.forEach { it.setValue(ParticipantState.NO_ANSWER) }
        publishStateLocked()
    }

    private suspend fun failOffer(callId: String, peer: HexKey) = mutex.withLock {
        val current = call?.takeIf { it.callId == callId } ?: return@withLock
        if (current.legs[peer]?.awaitingAnswer == true && current.status[peer] == ParticipantState.RINGING) {
            logger.w { "no relay took the offer to ${peer.take(8)} for ${callId.take(8)}" }
            closeLegLocked(current, peer, ParticipantState.UNREACHABLE, EndReason.CONNECTION_FAILED, tell = false)
        }
    }

    // ---- helpers, all under [mutex] -------------------------------------------------------------

    private fun isFreeLocked(): Boolean = (call == null).also { free -> if (free) resetJob?.cancel() }

    /** Writes [call] out as the [CallState] the screens follow. */
    private fun publishStateLocked() {
        val current = call ?: return
        val participants = current.status.toMap()
        val connectedAt = current.connectedAt
        _state.value = when {
            current.ringing -> CallState.Incoming(
                current.callId, current.peer, current.callType, participants, current.roomId, current.group, current.quiet,
            )
            connectedAt != null && participants.values.any { it == ParticipantState.CONNECTED } -> CallState.Connected(
                current.callId, current.peer, current.callType, current.outgoing, connectedAt, participants, current.roomId, current.group,
            )
            current.outgoing && participants.values.none { it.connectingOrConnected() } ->
                CallState.Offering(current.callId, current.peer, current.callType, participants, current.roomId, current.group)
            else -> CallState.Connecting(
                current.callId, current.peer, current.callType, current.outgoing, participants, current.roomId, current.group,
            )
        }
    }

    private fun rejectTo(current: Call) =
        OutgoingCallSignal(CallSignal.Type.REJECT, current.callId, current.recipients(), current.recipients() + self, "", roomHint = current.roomHint, roomId = current.groupRoomId)

    /** Remembers a call as over, so its offer never rings: a call id, or a [peerKey]. */
    private fun buryLocked(key: String) {
        completedCallIds += key
        while (completedCallIds.size > MAX_COMPLETED) completedCallIds.remove(completedCallIds.first())
    }

    /** A call id as one peer's, for a hangup that only that peer's offer should heed. */
    private fun peerKey(callId: String, peer: HexKey) = "$callId/${peer.lowercase()}"

    /** A hangup naming everyone in [current], wrapped to [to]. */
    private fun hangupTo(current: Call, to: Set<HexKey>) =
        OutgoingCallSignal(CallSignal.Type.HANGUP, current.callId, current.recipients(), to, "", roomHint = current.roomHint, roomId = current.groupRoomId)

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

    /**
     * Ends the current call here and nowhere else. Under [mutex]. [record] is false for a call
     * that gave way to another in the same room (G6), which leaves no line of its own.
     */
    private fun end(reason: EndReason, record: Boolean = true) {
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

        if (record) {
            val finished = CallRecord(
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
                runCatching { onFinished(finished) }.onFailure { e ->
                    if (e is CancellationException) throw e
                    logger.w(throwable = e) { "could not keep the record of ${finished.callId.take(8)}" }
                }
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

    private object NoListener : RtcPeerListener {
        override fun onIceCandidate(candidate: CallSignals.IceCandidate) = Unit
        override fun onConnected() = Unit
        override fun onFailed() = Unit
    }

    companion object {
        /** NIP-AC: ringing gives up after a minute, on both sides. */
        val RING_TIMEOUT: Duration = 60.seconds

        /** How long ICE may look for a path once offer and answer are exchanged. */
        val CONNECT_TIMEOUT: Duration = 30.seconds

        /** NIP-AC: an ended call is shown about two seconds, then the state is idle again. */
        val ENDED_DISPLAY: Duration = 2.seconds

        /** How long a dropped connection may come back on its own before ICE is restarted (G7). */
        val RESTART_GRACE: Duration = 3.seconds

        /** How long a higher key waits for a lower key's offer before offering itself (G1). */
        val MESH_FALLBACK: Duration = 4.seconds

        /** The most legs that send uncapped; past this each stream is capped at [MESH_BITRATE] (G7). */
        const val UNCAPPED_LEGS: Int = 3

        /** What each stream of a bigger mesh sends, in bits per second: enough for Opus speech (G7). */
        const val MESH_BITRATE: Int = 24_000

        private const val RING_TIMER = "ring"
        private const val INVITED_TIMER = "invited"
        private const val MAX_COMPLETED = 256
        private const val MAX_EARLY_CANDIDATES = 64
        private const val MAX_EARLY_PEERS = 16
    }
}

private fun ParticipantState.connectingOrConnected() = this == ParticipantState.CONNECTING || this == ParticipantState.CONNECTED

/** Whether someone in this state keeps a call going for this person: an invite alone does not. */
private fun ParticipantState.keepsCallAlive() =
    this == ParticipantState.RINGING || this == ParticipantState.JOINED || connectingOrConnected()
