package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignals

/**
 * docs/p2p-voice-calls.md, Phase 2: [CallManager] over a fake engine, against nips#2301's state
 * machine (S), renegotiation (R) and candidate-buffering (B) vectors. Virtual time throughout.
 */
class CallManagerJvmTest {

    private val me: HexKey = "a".repeat(64)
    private val peer: HexKey = "b".repeat(64)
    private val other: HexKey = "c".repeat(64)
    private val callId = "550e8400-e29b-41d4-a716-446655440000"
    private val candidate = CallSignals.IceCandidate("candidate:1 1 udp 2122260223 192.0.2.1 54400 typ host", "0", 0)

    private var nextEvent = 0
    private fun signal(
        type: CallSignal.Type,
        from: HexKey = peer,
        id: String = callId,
        content: String = "",
        to: Set<HexKey> = setOf(me),
        callType: CallType? = CallType.VOICE.takeIf { type == CallSignal.Type.OFFER },
    ) = CallSignal("%064x".format(nextEvent++), type, from, to, id, callType, content, createdAt = 0)

    private class Harness(scope: TestScope, me: HexKey, failEngine: Boolean = false) {
        val sent = mutableListOf<OutgoingCallSignal>()
        val records = mutableListOf<CallRecord>()
        val engine = FakeCallMediaEngine(failEngine)
        val manager = CallManager(
            me = me,
            sender = { sent += it; true },
            engine = engine,
            scope = scope.backgroundScope,
            now = { scope.testScheduler.currentTime / 1000 },
            onFinished = { records += it },
            newCallId = { "11111111-2222-3333-4444-555555555555" },
        )
        val state get() = manager.state.value
        fun sentOf(type: CallSignal.Type) = sent.filter { it.type == type }
    }

    private fun TestScope.harness(failEngine: Boolean = false) = Harness(this, me, failEngine)

    private suspend fun TestScope.ringing(h: Harness) {
        h.manager.onSignal(signal(CallSignal.Type.OFFER, content = "remote-offer"))
        runCurrent()
    }

    private suspend fun TestScope.connectedIncoming(h: Harness) {
        ringing(h)
        h.manager.accept()
        h.engine.last.listener.onConnected()
        runCurrent()
    }

    // ---- calling out -------------------------------------------------------------------------

    @Test
    fun `calling sends an offer and waits (S7)`() = runTest {
        val h = harness()
        assertTrue(h.manager.startCall(peer))
        runCurrent()
        assertIs<CallState.Offering>(h.state)
        val offer = h.sentOf(CallSignal.Type.OFFER).single()
        assertEquals(setOf(peer), offer.wrapTo)
        assertEquals(CallType.VOICE, offer.callType)
        assertEquals("offer-0", offer.content)
        assertEquals(IceServer.DEFAULT_STUN, h.engine.last.iceServers, "STUN only by default (D4)")
    }

    @Test
    fun `an answer connects, and ICE connected makes it a call (S8, S4)`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        runCurrent()
        val id = h.sentOf(CallSignal.Type.OFFER).single().callId
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, id = id, content = "remote-answer"))
        assertIs<CallState.Connecting>(h.state)
        assertEquals("remote-answer", h.engine.last.remoteAnswer)
        h.engine.last.listener.onConnected()
        runCurrent()
        assertIs<CallState.Connected>(h.state)
    }

    @Test
    fun `a decline ends the call, and busy says so (S10)`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        runCurrent()
        val id = h.sentOf(CallSignal.Type.OFFER).single().callId
        h.manager.onSignal(signal(CallSignal.Type.REJECT, id = id, content = CallSignals.BUSY))
        assertEquals(EndReason.PEER_BUSY, (h.state as CallState.Ended).reason)
        assertTrue(h.engine.last.closed)
    }

    @Test
    fun `nobody answering for a minute times out and tells the callee to stop ringing`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        advanceTimeBy(CallManager.RING_TIMEOUT + 1.seconds)
        runCurrent()
        assertEquals(EndReason.TIMEOUT, (h.state as CallState.Ended).reason)
        assertEquals(setOf(peer), h.sentOf(CallSignal.Type.HANGUP).single().wrapTo)
    }

    @Test
    fun `an engine that refuses the microphone ends the call as an error`() = runTest {
        val h = harness(failEngine = true)
        assertFalse(h.manager.startCall(peer))
        assertEquals(EndReason.ERROR, (h.state as CallState.Ended).reason)
        assertTrue(h.sent.isEmpty())
    }

    // ---- being called ------------------------------------------------------------------------

    @Test
    fun `an offer rings, and accepting answers it and tells this person's other devices (S1, S3)`() = runTest {
        val h = harness()
        ringing(h)
        assertIs<CallState.Incoming>(h.state)
        h.manager.accept()
        runCurrent()
        assertIs<CallState.Connecting>(h.state)
        assertEquals("remote-offer", h.engine.last.remoteOffer)
        val answer = h.sentOf(CallSignal.Type.ANSWER).single()
        assertEquals(setOf(peer), answer.recipients)
        assertEquals(setOf(peer, me), answer.wrapTo, "the self copy stops this person's other devices ringing")
    }

    @Test
    fun `declining tells the caller and this person's other devices (S9)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.reject()
        runCurrent()
        assertEquals(EndReason.REJECTED, (h.state as CallState.Ended).reason)
        assertEquals(setOf(peer, me), h.sentOf(CallSignal.Type.REJECT).single().wrapTo)
    }

    @Test
    fun `the caller cancelling stops the ringing (S29)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP))
        assertEquals(EndReason.PEER_HANGUP, (h.state as CallState.Ended).reason)
    }

    @Test
    fun `ringing unanswered for a minute is a missed call, and sends nothing`() = runTest {
        val h = harness()
        ringing(h)
        advanceTimeBy(CallManager.RING_TIMEOUT + 1.seconds)
        runCurrent()
        assertEquals(EndReason.TIMEOUT, (h.state as CallState.Ended).reason)
        assertTrue(h.sent.isEmpty())
        assertEquals(null, h.records.single().durationSeconds)
    }

    @Test
    fun `another device answering stops this one ringing, and publishes nothing (S16)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = me, to = setOf(peer)))
        assertEquals(EndReason.ANSWERED_ELSEWHERE, (h.state as CallState.Ended).reason)
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `another device declining stops this one ringing`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = me, to = setOf(peer)))
        assertEquals(EndReason.REJECTED_ELSEWHERE, (h.state as CallState.Ended).reason)
    }

    @Test
    fun `an echo of this device's own answer while calling is ignored (S17)`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        runCurrent()
        val id = h.sentOf(CallSignal.Type.OFFER).single().callId
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = me, id = id))
        assertIs<CallState.Offering>(h.state)
    }

    @Test
    fun `a group offer with no room is not rung (docs-p2p-group-calls G4)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, to = setOf(me, other)))
        assertEquals(CallState.Idle, h.state)
    }

    // ---- during a call -----------------------------------------------------------------------

    @Test
    fun `a second offer during a call is declined as busy and the call goes on (S11)`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = other, id = "99999999-0000-0000-0000-000000000000"))
        runCurrent()
        assertIs<CallState.Connected>(h.state)
        val busy = h.sentOf(CallSignal.Type.REJECT).single()
        assertEquals(CallSignals.BUSY, busy.content)
        assertEquals(setOf(other), busy.wrapTo)
    }

    @Test
    fun `the user's own candidates and hangups are ignored (S14, S15)`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP, from = me))
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, from = me, content = CallSignals.encodeCandidate(candidate)))
        assertIs<CallState.Connected>(h.state)
        assertTrue(h.engine.last.added.isEmpty())
    }

    @Test
    fun `signals for another call are ignored (S23, S24)`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP, id = "99999999-0000-0000-0000-000000000000"))
        assertIs<CallState.Connected>(h.state)
    }

    @Test
    fun `hanging up from any active state ends it and tells the peer (S18, S19, S20), and from idle does nothing (S21)`() = runTest {
        val idle = harness()
        idle.manager.hangup()
        assertEquals(CallState.Idle, idle.state)

        val connected = harness()
        connectedIncoming(connected)
        advanceTimeBy(42.seconds)
        connected.manager.hangup()
        runCurrent()
        assertEquals(EndReason.HANGUP, (connected.state as CallState.Ended).reason)
        assertEquals(setOf(peer), connected.sentOf(CallSignal.Type.HANGUP).single().wrapTo)
        assertEquals(42L, connected.records.single().durationSeconds)
        assertTrue(connected.engine.disposed > 0, "the microphone is released")
    }

    @Test
    fun `ICE failing mid-call ends it as a failed connection and tells the peer`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.engine.last.listener.onFailed()
        runCurrent()
        assertEquals(EndReason.CONNECTION_FAILED, (h.state as CallState.Ended).reason)
        assertEquals(1, h.sentOf(CallSignal.Type.HANGUP).size)
    }

    @Test
    fun `ICE finding no path in thirty seconds ends the call (D4)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.accept()
        advanceTimeBy(CallManager.CONNECT_TIMEOUT + 1.seconds)
        runCurrent()
        assertEquals(EndReason.CONNECTION_FAILED, (h.state as CallState.Ended).reason)
    }

    @Test
    fun `a renegotiation is answered with an answer, not a renegotiation (R1, R5), and ignored when idle (R3)`() = runTest {
        val idle = harness()
        idle.manager.onSignal(signal(CallSignal.Type.RENEGOTIATE, content = "video-offer"))
        assertTrue(idle.sent.isEmpty())

        val h = harness()
        connectedIncoming(h)
        h.manager.onSignal(signal(CallSignal.Type.RENEGOTIATE, content = "video-offer"))
        runCurrent()
        assertEquals("video-offer", h.engine.last.remoteOffer)
        assertEquals(2, h.sentOf(CallSignal.Type.ANSWER).size)
        assertTrue(h.sentOf(CallSignal.Type.RENEGOTIATE).isEmpty())
    }

    @Test
    fun `this device's candidates go to the peer`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.engine.last.listener.onIceCandidate(candidate)
        runCurrent()
        val ice = h.sentOf(CallSignal.Type.ICE_CANDIDATE).single()
        assertEquals(setOf(peer), ice.wrapTo)
        assertEquals(candidate, CallSignals.decodeCandidate(ice.content))
    }

    // ---- buffering ---------------------------------------------------------------------------

    @Test
    fun `candidates that arrive while ringing reach the connection once it is answered (B1, B3, B8, B11)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, content = CallSignals.encodeCandidate(candidate)))
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, content = CallSignals.encodeCandidate(candidate.copy(sdpMid = "1"))))
        h.manager.accept()
        assertEquals(2, h.engine.last.added.size)
    }

    @Test
    fun `a caller's candidates wait for the answer, then apply, then apply at once (B5, B6)`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        runCurrent()
        val id = h.sentOf(CallSignal.Type.OFFER).single().callId
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, id = id, content = CallSignals.encodeCandidate(candidate)))
        assertTrue(h.engine.last.added.isEmpty())
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, id = id, content = "remote-answer"))
        assertEquals(1, h.engine.last.added.size)
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, id = id, content = CallSignals.encodeCandidate(candidate.copy(sdpMid = "1"))))
        assertEquals(2, h.engine.last.added.size)
    }

    @Test
    fun `one peer's buffered candidates are not another's (B9, B10)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, from = other, content = CallSignals.encodeCandidate(candidate)))
        ringing(h)
        h.manager.accept()
        assertTrue(h.engine.last.added.isEmpty())
    }

    // ---- after ---------------------------------------------------------------------------------

    @Test
    fun `an ended call shows for two seconds, then the state is idle (S6)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.reject()
        advanceTimeBy(CallManager.ENDED_DISPLAY + 1.seconds)
        runCurrent()
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `a relay replaying a finished call's offer does not ring again`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.reject()
        advanceTimeBy(CallManager.ENDED_DISPLAY + 1.seconds)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, content = "remote-offer"))
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `hold reaches the engine during a call, and ends with it`() = runTest {
        val idle = harness()
        idle.manager.setHeld(true)
        assertFalse(idle.engine.heldNow, "nothing to hold before a call")

        val h = harness()
        connectedIncoming(h)
        h.manager.setHeld(true)
        assertTrue(h.engine.heldNow)
        assertTrue(h.manager.held.value)
        assertIs<CallState.Connected>(h.state, "held is still the call under way")
        h.manager.setHeld(false)
        assertFalse(h.engine.heldNow)

        h.manager.setHeld(true)
        h.manager.hangup()
        assertFalse(h.manager.held.value, "a call that ends is not held")
    }

    @Test
    fun `mute and the audio route reach the engine`() = runTest {
        val h = harness()
        connectedIncoming(h)
        h.manager.setMuted(true)
        h.manager.setAudioRoute(AudioRoute.SPEAKER)
        assertTrue(h.engine.mutedNow)
        assertTrue(h.manager.muted.value)
        assertEquals(AudioRoute.SPEAKER, h.engine.route)
    }

    // ---- review of #177: out-of-order signals, cancellation, the hangup race ------------------

    @Test
    fun `a peer's hangup that arrives before its offer keeps the offer from ringing`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.HANGUP))
        ringing(h)
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `a stranger's hangup does not silence somebody else's call`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.HANGUP, from = other))
        ringing(h)
        assertIs<CallState.Incoming>(h.state)
    }

    @Test
    fun `an answer or decline from another device before the offer keeps it from ringing`() = runTest {
        for (type in listOf(CallSignal.Type.ANSWER, CallSignal.Type.REJECT)) {
            val h = harness()
            h.manager.onSignal(signal(type, from = me, to = setOf(peer, me)))
            ringing(h)
            assertEquals(CallState.Idle, h.state, "$type first")
        }
    }

    @Test
    fun `a call start cancelled while WebRTC describes closes the peer and releases the engine`() = runTest {
        val h = harness()
        h.engine.describeGate = CompletableDeferred()
        val starting = backgroundScope.launch { h.manager.startCall(peer) }
        runCurrent()
        starting.cancel()
        runCurrent()
        assertTrue(h.engine.last.closed)
        assertEquals(1, h.engine.disposed)
        assertEquals(CallState.Idle, h.state)
        assertTrue(h.sent.isEmpty())
        h.engine.describeGate = null
        assertTrue(h.manager.startCall(peer), "the next call starts")
    }

    @Test
    fun `an answer cancelled while WebRTC describes releases the engine and keeps ringing`() = runTest {
        val h = harness()
        ringing(h)
        h.engine.describeGate = CompletableDeferred()
        val answering = backgroundScope.launch { h.manager.accept() }
        runCurrent()
        answering.cancel()
        runCurrent()
        assertTrue(h.engine.last.closed)
        assertEquals(1, h.engine.disposed)
        assertIs<CallState.Incoming>(h.state)
        h.engine.describeGate = null
        h.manager.accept()
        runCurrent()
        assertIs<CallState.Connecting>(h.state)
    }

    @Test
    fun `hanging up a ringing call declines it to this person's devices too`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.hangup()
        runCurrent()
        assertEquals(EndReason.REJECTED, (h.state as CallState.Ended).reason)
        assertEquals(setOf(peer, me), h.sentOf(CallSignal.Type.REJECT).single().wrapTo)
        assertTrue(h.sentOf(CallSignal.Type.HANGUP).isEmpty())
    }

    @Test
    fun `an answer cancelled while candidates apply gives them all to the next answer`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, content = CallSignals.encodeCandidate(candidate)))
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, content = CallSignals.encodeCandidate(candidate.copy(sdpMid = "1"))))
        h.engine.candidateGate = CompletableDeferred()
        val answering = backgroundScope.launch { h.manager.accept() }
        runCurrent()
        answering.cancel()
        runCurrent()
        assertIs<CallState.Incoming>(h.state)
        h.engine.candidateGate = null
        h.manager.accept()
        assertEquals(2, h.engine.last.added.size)
    }

    // ---- docs/p2p-group-calls.md, Phase 1: a call with legs ---------------------------------------

    @Test
    fun `a call's one leg is its participant, and its state follows the leg`() = runTest {
        val h = harness()
        h.manager.startCall(peer)
        runCurrent()
        assertEquals(mapOf(peer to ParticipantState.RINGING), (h.state as CallState.Offering).participants)
        val id = h.sentOf(CallSignal.Type.OFFER).single().callId
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, id = id, content = "remote-answer"))
        assertEquals(mapOf(peer to ParticipantState.CONNECTING), (h.state as CallState.Connecting).participants)
        h.engine.last.listener.onConnected()
        runCurrent()
        val connected = h.state as CallState.Connected
        assertEquals(mapOf(peer to ParticipantState.CONNECTED), connected.participants)
        assertFalse(connected.group)
        h.manager.hangup()
        runCurrent()
        assertEquals(setOf(peer), h.records.single().joined)
        assertEquals(me, h.records.single().caller)
    }

    @Test
    fun `the engine is released once, when the call ends`() = runTest {
        val h = harness()
        connectedIncoming(h)
        assertEquals(0, h.engine.disposed)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP))
        runCurrent()
        assertEquals(EndReason.PEER_HANGUP, (h.state as CallState.Ended).reason)
        assertEquals(1, h.engine.disposed)
        assertTrue(h.engine.last.closed)
    }

    @Test
    fun `strangers' candidates cannot push out a ringing caller's`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, content = CallSignals.encodeCandidate(candidate)))
        repeat(40) { n ->
            h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, from = "%064x".format(1000 + n), content = CallSignals.encodeCandidate(candidate)))
        }
        h.manager.accept()
        assertEquals(1, h.engine.last.added.size)
    }
}
