package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignals

/**
 * docs/p2p-group-calls.md, Phase 2: [CallManager]'s group calls over a fake engine -- nips#2301's
 * group vectors (G1-G9), and the room, glare, restart and bitrate rules G4-G7 add. Virtual time.
 *
 * Keys are ordered on purpose: [lower] < [me] < [higher] < [caller], so both sides of the lower-key
 * rule are exercised.
 */
class GroupCallManagerJvmTest {

    private val lower: HexKey = "3".repeat(64)
    private val me: HexKey = "5".repeat(64)
    private val higher: HexKey = "7".repeat(64)
    private val caller: HexKey = "9".repeat(64)
    private val stranger: HexKey = "e".repeat(64)
    private val roomId = "room-1"
    private val room = CallRoom(roomId, setOf(lower, me, higher, caller))
    private val callId = "550e8400-e29b-41d4-a716-446655440000"
    private val candidate = CallSignals.IceCandidate("candidate:1 1 udp 2122260223 192.0.2.1 54400 typ host", "0", 0)

    private var nextEvent = 0
    private fun signal(
        type: CallSignal.Type,
        from: HexKey = caller,
        to: Set<HexKey> = setOf(lower, me, higher) - from + (if (from != caller) setOf(caller) else emptySet()),
        id: String = callId,
        content: String = "",
    ) = CallSignal(
        "%064x".format(nextEvent++), type, from, to, id,
        CallType.VOICE.takeIf { type == CallSignal.Type.OFFER }, content, createdAt = 0,
        roomHint = CallRooms.hintOf(roomId),
    )

    private class Harness(scope: TestScope, me: HexKey) {
        val sent = mutableListOf<OutgoingCallSignal>()
        val records = mutableListOf<CallRecord>()
        val engine = FakeCallMediaEngine()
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
        val participants get() = (state as CallState.Active).participants
        fun sentOf(type: CallSignal.Type) = sent.filter { it.type == type }

        /** The fake connection a description came from: `offer-2` is the third peer made. */
        fun rtcOf(description: String) = engine.peers[description.substringAfterLast('-').toInt()]
    }

    private fun TestScope.harness() = Harness(this, me)

    private suspend fun TestScope.ringing(h: Harness) {
        h.manager.onSignal(signal(CallSignal.Type.OFFER, content = "caller-offer"), room)
        runCurrent()
    }

    private suspend fun TestScope.joined(h: Harness) {
        ringing(h)
        h.manager.accept()
        runCurrent()
        h.engine.peers.first().listener.onConnected()
        runCurrent()
    }

    // ---- being called: G1, G6 ----------------------------------------------------------------

    @Test
    fun `a group offer in a room of this person's rings, naming everyone (G1)`() = runTest {
        val h = harness()
        ringing(h)
        val incoming = assertIs<CallState.Incoming>(h.state)
        assertTrue(incoming.group)
        assertEquals(roomId, incoming.roomId)
        assertEquals(caller, incoming.peer)
        assertEquals(
            mapOf(caller to ParticipantState.RINGING, lower to ParticipantState.INVITED, higher to ParticipantState.INVITED),
            incoming.participants,
        )
    }

    @Test
    fun `a group offer with no room of this person's is not rung (G4)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, content = "caller-offer"), room = null)
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `a group offer naming someone outside its room is not rung (G5)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, to = setOf(me, lower, stranger), content = "caller-offer"), room)
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `a group offer naming more people than the mesh holds is not rung (G3)`() = runTest {
        val h = harness()
        val crowd = (1..CallRooms.MAX_MESH).map { "%064x".format(0x100 + it) }.toSet()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, to = crowd + me, content = "caller-offer"), CallRoom(roomId, crowd + me + caller))
        assertEquals(CallState.Idle, h.state)
    }

    @Test
    fun `a muted room's group call rings quietly (G6)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, content = "caller-offer"), room.copy(quiet = true))
        assertTrue(assertIs<CallState.Incoming>(h.state).quiet)
    }

    @Test
    fun `accepting answers the caller and tells every member and this person's devices (G1)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.accept()
        runCurrent()
        val answer = h.sentOf(CallSignal.Type.ANSWER).single()
        assertEquals(setOf(caller, lower, higher), answer.recipients)
        assertEquals(setOf(caller, lower, higher, me), answer.wrapTo)
        assertEquals(CallRooms.hintOf(roomId), answer.roomHint)
        assertEquals(ParticipantState.CONNECTING, h.participants[caller])
    }

    @Test
    fun `a member who answers while this device rings is connected to once it answers, the lower key offering (G6, G9)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = higher, content = "to-caller"))
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = lower, content = "to-caller"))
        assertEquals(ParticipantState.JOINED, h.participants[higher])
        assertEquals(ParticipantState.JOINED, h.participants[lower])
        h.manager.accept()
        runCurrent()
        val offers = h.sentOf(CallSignal.Type.OFFER)
        assertEquals(setOf(higher), offers.single().wrapTo, "this person's key is lower than higher's, so it offers")
        assertEquals(setOf(caller, lower, higher), offers.single().recipients)
        assertEquals(ParticipantState.CONNECTING, h.participants[higher])
        assertEquals(ParticipantState.JOINED, h.participants[lower], "lower offers; this person waits")
    }

    @Test
    fun `a lower key that never offers is offered to after the fallback (G1)`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = lower, content = "to-caller"))
        runCurrent()
        assertTrue(h.sentOf(CallSignal.Type.OFFER).isEmpty())
        advanceTimeBy(CallManager.MESH_FALLBACK + 1.seconds)
        runCurrent()
        assertEquals(setOf(lower), h.sentOf(CallSignal.Type.OFFER).single().wrapTo)
    }

    @Test
    fun `a member's offer after this person joined is answered at once, to them alone, without ringing (G7)`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, content = "lower-offer"))
        runCurrent()
        assertIs<CallState.Connected>(h.state)
        val answers = h.sentOf(CallSignal.Type.ANSWER)
        assertEquals(setOf(lower), answers.last().wrapTo)
        assertEquals("lower-offer", h.engine.last.remoteOffer)
        assertEquals(ParticipantState.CONNECTING, h.participants[lower])
    }

    @Test
    fun `a member's offer while this device rings waits for the answer, then is answered`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, content = "lower-offer"))
        h.manager.onSignal(signal(CallSignal.Type.ICE_CANDIDATE, from = lower, content = CallSignals.encodeCandidate(candidate)))
        assertIs<CallState.Incoming>(h.state)
        h.manager.accept()
        runCurrent()
        assertEquals(2, h.sentOf(CallSignal.Type.ANSWER).size)
        val lowerRtc = h.engine.peers.single { it.remoteOffer == "lower-offer" }
        assertEquals(1, lowerRtc.added.size, "its candidates waited on its leg")
    }

    @Test
    fun `when both offer, the lower key's offer stands (G9)`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = higher, content = "to-caller"))
        runCurrent()
        val mine = h.rtcOf(h.sentOf(CallSignal.Type.OFFER).single().content)
        // higher's offer crossing this person's: this person is lower, so higher's is ignored.
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = higher, content = "higher-offer"))
        assertFalse(mine.closed)
        assertNull(h.engine.peers.firstOrNull { it.remoteOffer == "higher-offer" })

        // And from the other side: a lower key's offer replaces this person's own.
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = lower, content = "to-caller"))
        advanceTimeBy(CallManager.MESH_FALLBACK + 1.seconds)
        runCurrent()
        val toLower = h.rtcOf(h.sentOf(CallSignal.Type.OFFER).last().content)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, content = "lower-offer"))
        runCurrent()
        assertTrue(toLower.closed)
        assertEquals(setOf(lower), h.sentOf(CallSignal.Type.ANSWER).last().wrapTo)
    }

    @Test
    fun `a stranger with the call's id joins nothing (G5)`() = runTest {
        val h = harness()
        joined(h)
        val before = h.engine.peers.size
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = stranger, content = "x"))
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = stranger, content = "x"))
        runCurrent()
        assertEquals(before, h.engine.peers.size)
        assertFalse(stranger in h.participants)
    }

    @Test
    fun `an invitee someone else brought in is let in, being of the room (G5, G8)`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, to = setOf(me, lower), content = "caller-offer"), room)
        h.manager.accept()
        runCurrent()
        assertFalse(higher in h.participants)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = higher, to = setOf(caller, me, lower), content = "to-inviter"))
        runCurrent()
        assertEquals(ParticipantState.CONNECTING, h.participants[higher])
    }

    @Test
    fun `the caller leaving while this device rings ends the ringing, unless someone joined`() = runTest {
        val alone = harness()
        ringing(alone)
        alone.manager.onSignal(signal(CallSignal.Type.HANGUP))
        assertEquals(EndReason.PEER_HANGUP, (alone.state as CallState.Ended).reason)

        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = higher, content = "to-caller"))
        h.manager.onSignal(signal(CallSignal.Type.HANGUP))
        assertIs<CallState.Incoming>(h.state)
        assertEquals(ParticipantState.LEFT, h.participants[caller])
        h.manager.accept()
        runCurrent()
        assertTrue(h.engine.peers.first().closed, "the answer's own connection, made only to say this person joined")
        assertEquals(setOf(caller, lower, higher, me), h.sentOf(CallSignal.Type.ANSWER).single().wrapTo)
        assertEquals(setOf(higher), h.sentOf(CallSignal.Type.OFFER).single().wrapTo)
    }

    @Test
    fun `members never heard from are counted as not answering after the ringing timeout`() = runTest {
        val h = harness()
        joined(h)
        advanceTimeBy(CallManager.RING_TIMEOUT + 1.seconds)
        runCurrent()
        assertEquals(ParticipantState.NO_ANSWER, h.participants[lower])
        assertIs<CallState.Connected>(h.state)
    }

    @Test
    fun `another member declining is shown, and the call goes on`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = lower))
        assertEquals(ParticipantState.DECLINED, h.participants[lower])
        assertIs<CallState.Connected>(h.state)
    }

    @Test
    fun `while in another call, a group offer gets busy, wrapped to every member`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, id = "99999999-0000-0000-0000-000000000000", content = "x"), CallRoom("room-2", room.members))
        runCurrent()
        val busy = h.sentOf(CallSignal.Type.REJECT).single()
        assertEquals(CallSignals.BUSY, busy.content)
        assertEquals(setOf(caller, lower, higher), busy.wrapTo)
    }

    // ---- calling out: G1, G2, G3, G8 ------------------------------------------------------------

    private suspend fun TestScope.calling(h: Harness, invitees: Set<HexKey> = setOf(lower, higher, caller)) {
        assertTrue(h.manager.startCall(CallTarget.Group(roomId, invitees, room.members - me)))
        runCurrent()
    }

    @Test
    fun `a group call offers to each invitee alone, naming them all (G1)`() = runTest {
        val h = harness()
        calling(h)
        val offers = h.sentOf(CallSignal.Type.OFFER)
        assertEquals(3, offers.size)
        assertEquals(setOf(setOf(lower), setOf(higher), setOf(caller)), offers.map { it.wrapTo }.toSet())
        offers.forEach {
            assertEquals(setOf(lower, higher, caller), it.recipients)
            assertEquals(CallRooms.hintOf(roomId), it.roomHint)
        }
        assertEquals(3, offers.map { it.content }.toSet().size, "an SDP per connection")
        val offering = assertIs<CallState.Offering>(h.state)
        assertTrue(offering.group)
        assertTrue(offering.participants.values.all { it == ParticipantState.RINGING })
    }

    @Test
    fun `a group call past the cap is refused (G3)`() = runTest {
        val h = harness()
        val crowd = (1..CallRooms.MAX_MESH).map { "%064x".format(0x100 + it) }.toSet()
        assertFalse(h.manager.startCall(CallTarget.Group(roomId, crowd)))
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `one invitee declining leaves the call ringing the rest (G2), and all declining ends it (G3)`() = runTest {
        val h = harness()
        calling(h)
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = lower, id = "11111111-2222-3333-4444-555555555555"))
        assertEquals(ParticipantState.DECLINED, h.participants[lower])
        assertIs<CallState.Offering>(h.state)
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = higher, id = "11111111-2222-3333-4444-555555555555", content = CallSignals.BUSY))
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = caller, id = "11111111-2222-3333-4444-555555555555"))
        assertEquals(EndReason.PEER_REJECTED, (h.state as CallState.Ended).reason)
        assertEquals(1, h.engine.disposed)
    }

    @Test
    fun `one leaving closes only their leg (G4), and the last leaving ends the call (G5)`() = runTest {
        val h = harness()
        calling(h, setOf(lower, higher))
        val id = "11111111-2222-3333-4444-555555555555"
        for (offer in h.sentOf(CallSignal.Type.OFFER)) {
            val peer = offer.wrapTo.single()
            h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = peer, id = id, to = setOf(me, lower, higher) - peer, content = "a"))
            h.rtcOf(offer.content).listener.onConnected()
        }
        runCurrent()
        assertIs<CallState.Connected>(h.state)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP, from = lower, id = id))
        assertIs<CallState.Connected>(h.state)
        assertEquals(ParticipantState.LEFT, h.participants[lower])
        assertEquals(0, h.engine.disposed)
        advanceTimeBy(30.seconds)
        h.manager.onSignal(signal(CallSignal.Type.HANGUP, from = higher, id = id))
        runCurrent()
        assertEquals(EndReason.PEER_HANGUP, (h.state as CallState.Ended).reason)
        assertEquals(1, h.engine.disposed)
        val record = h.records.single()
        assertTrue(record.group)
        assertEquals(roomId, record.roomId)
        assertEquals(setOf(lower, higher), record.joined)
    }

    @Test
    fun `hanging up a group call tells every member`() = runTest {
        val h = harness()
        calling(h)
        h.manager.hangup()
        runCurrent()
        assertEquals(setOf(lower, higher, caller), h.sentOf(CallSignal.Type.HANGUP).single().wrapTo)
    }

    @Test
    fun `inviting a member names everyone and them, and goes to them alone (G8)`() = runTest {
        val h = harness()
        calling(h, setOf(lower))
        assertTrue(h.manager.invite(higher))
        runCurrent()
        val invite = h.sentOf(CallSignal.Type.OFFER).last()
        assertEquals(setOf(higher), invite.wrapTo)
        assertEquals(setOf(lower, higher), invite.recipients)
        assertFalse(h.manager.invite(stranger), "only the room's people")
        assertFalse(h.manager.invite(lower), "already in it")
    }

    // ---- the room: G5, G6 -----------------------------------------------------------------------

    @Test
    fun `two people placing a call in one room at once join the lower key's (G6)`() = runTest {
        val h = harness()
        calling(h, setOf(higher, caller))
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, to = setOf(me, higher, caller), content = "lower-offer"), room)
        runCurrent()
        assertEquals(setOf(higher, caller), h.sentOf(CallSignal.Type.HANGUP).single().wrapTo)
        val connecting = assertIs<CallState.Connecting>(h.state)
        assertEquals(callId, connecting.callId)
        assertEquals(lower, connecting.peer)
        assertTrue(h.records.isEmpty(), "the call that gave way leaves no line")
        assertEquals(1, h.sentOf(CallSignal.Type.ANSWER).size)
    }

    @Test
    fun `a higher key's call in the same room gives way to this person's, without busy (G6)`() = runTest {
        val h = harness()
        calling(h, setOf(lower, caller))
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = higher, to = setOf(me, lower, caller), content = "higher-offer"), room)
        runCurrent()
        assertIs<CallState.Offering>(h.state)
        assertTrue(h.sentOf(CallSignal.Type.REJECT).isEmpty())
    }

    @Test
    fun `rung for two calls in one room, the lower caller's is the one that rings (G6)`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = higher, id = "22222222-0000-0000-0000-000000000000", content = "x"), room)
        assertEquals(higher, (h.state as CallState.Incoming).peer, "higher's key is lower than caller's")
        assertEquals("22222222-0000-0000-0000-000000000000", (h.state as CallState.Incoming).callId)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = caller, id = "33333333-0000-0000-0000-000000000000", content = "y"), room)
        assertEquals("22222222-0000-0000-0000-000000000000", (h.state as CallState.Incoming).callId)
        assertTrue(h.records.isEmpty())
    }

    @Test
    fun `someone removed from the room leaves the call, and is told nothing (G5)`() = runTest {
        val h = harness()
        joined(h)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, content = "lower-offer"))
        runCurrent()
        val sentBefore = h.sent.size
        h.manager.onMembersChanged(roomId, setOf(me, caller, higher))
        runCurrent()
        assertEquals(ParticipantState.LEFT, h.participants[lower])
        assertTrue(h.engine.peers.single { it.remoteOffer == "lower-offer" }.closed)
        assertEquals(sentBefore, h.sent.size)
        assertIs<CallState.Connected>(h.state)
    }

    // ---- the engine: G7 -------------------------------------------------------------------------

    @Test
    fun `past three connections, each sends at the mesh bitrate, and back under it, uncapped (G7)`() = runTest {
        val h = harness()
        val big = setOf(lower, higher, caller, "8".repeat(64))
        assertTrue(h.manager.startCall(CallTarget.Group(roomId, big)))
        runCurrent()
        assertTrue(h.engine.peers.all { it.sendCap == CallManager.MESH_BITRATE })
        h.manager.onSignal(signal(CallSignal.Type.REJECT, from = lower, id = "11111111-2222-3333-4444-555555555555"))
        assertTrue(h.engine.peers.filterNot { it.closed }.all { it.sendCap == null })
    }

    @Test
    fun `a dropped connection this side offered restarts ICE after the grace, unless it came back (G7)`() = runTest {
        val h = harness()
        calling(h, setOf(lower))
        val id = "11111111-2222-3333-4444-555555555555"
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = lower, id = id, to = setOf(me), content = "a"))
        val rtc = h.engine.last
        rtc.listener.onConnected()
        runCurrent()

        rtc.listener.onDisconnected()
        runCurrent()
        rtc.listener.onConnected()
        advanceTimeBy(CallManager.RESTART_GRACE + 1.seconds)
        runCurrent()
        assertEquals(0, rtc.restarts, "it came back by itself")

        rtc.listener.onDisconnected()
        advanceTimeBy(CallManager.RESTART_GRACE + 1.seconds)
        runCurrent()
        assertEquals(1, rtc.restarts)
        val renegotiate = h.sentOf(CallSignal.Type.RENEGOTIATE).single()
        assertEquals(setOf(lower), renegotiate.wrapTo)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = lower, id = id, to = setOf(me), content = "restart-answer"))
        assertEquals("restart-answer", rtc.remoteAnswer)
        assertEquals(ParticipantState.CONNECTED, h.participants[lower])
    }

    @Test
    fun `a dropped connection the other side offered waits for their restart (G7)`() = runTest {
        val h = harness()
        joined(h)
        h.engine.peers.first().listener.onDisconnected()
        advanceTimeBy(CallManager.RESTART_GRACE + 1.seconds)
        runCurrent()
        assertEquals(0, h.engine.peers.first().restarts)
        assertTrue(h.sentOf(CallSignal.Type.RENEGOTIATE).isEmpty())
    }

    @Test
    fun `audio levels are read from connected legs only`() = runTest {
        val h = harness()
        joined(h)
        h.engine.peers.first().level = 0.4
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, content = "lower-offer"))
        runCurrent()
        h.engine.last.level = 0.9
        assertEquals(mapOf(caller to 0.4), h.manager.audioLevels())
    }

    // ---- Phase 7: joining a call already going ------------------------------------------------

    @Test
    fun `joining a call offers to each person in it, naming them, and a call this person declined may be joined`() = runTest {
        val h = harness()
        ringing(h)
        h.manager.reject()
        advanceTimeBy(CallManager.ENDED_DISPLAY + 1.seconds)
        runCurrent()
        h.sent.clear()
        assertTrue(h.manager.joinCall(callId, roomId, listOf(caller, higher), room.members))
        runCurrent()
        val offers = h.sentOf(CallSignal.Type.OFFER)
        assertEquals(setOf(setOf(caller), setOf(higher)), offers.map { it.wrapTo }.toSet())
        offers.forEach {
            assertEquals(callId, it.callId)
            assertEquals(setOf(caller, higher), it.recipients)
            assertEquals(CallRooms.hintOf(roomId), it.roomHint)
        }
        assertIs<CallState.Offering>(h.state)
        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = higher, to = setOf(me, caller), content = "a"))
        assertEquals(ParticipantState.CONNECTING, h.participants[higher])
    }

    @Test
    fun `someone in the call lets in a member of the room who joins, and answers without ringing`() = runTest {
        val h = harness()
        h.manager.onSignal(signal(CallSignal.Type.OFFER, to = setOf(me), content = "caller-offer"), room)
        h.manager.accept()
        runCurrent()
        assertFalse(lower in h.participants)
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = lower, to = setOf(me, caller), content = "joiner-offer"))
        runCurrent()
        assertEquals(setOf(lower), h.sentOf(CallSignal.Type.ANSWER).last().wrapTo)
        assertEquals(ParticipantState.CONNECTING, h.participants[lower])
    }

    @Test
    fun `joining is refused while a call is under way, or with nobody to join`() = runTest {
        val h = harness()
        assertFalse(h.manager.joinCall(callId, roomId, listOf(me), room.members))
        joined(h)
        assertFalse(h.manager.joinCall("22222222-0000-0000-0000-000000000000", roomId, listOf(lower), room.members))
    }

    // ---- the cap where legs are made: G3 ---------------------------------------------------------

    /** Nine others in a ten-person room, every one a higher key than [me]: an answer from one is an offer at once. */
    private val crowd: List<HexKey> = (1..9).map { "6" + "%063x".format(it) }
    private val bigRoom = CallRoom(roomId, crowd.toSet() + me)

    /** In a call [crowd]`[0]` placed, naming [me] and two others, with its one leg connected. */
    private suspend fun TestScope.inBigCall(h: Harness) {
        val placer = crowd[0]
        h.manager.onSignal(signal(CallSignal.Type.OFFER, from = placer, to = setOf(me, crowd[1], crowd[2]), content = "placer-offer"), bigRoom)
        runCurrent()
        h.manager.accept()
        runCurrent()
        h.engine.peers.first().listener.onConnected()
        runCurrent()
    }

    @Test
    fun `offers from eight members of a ten-person room open at most seven legs, the rest told busy (G3)`() = runTest {
        val h = harness()
        inBigCall(h)
        val offerers = crowd.drop(1)
        offerers.forEach { from ->
            h.manager.onSignal(signal(CallSignal.Type.OFFER, from = from, to = setOf(me, crowd[0]), content = "offer-from-${from.takeLast(1)}"))
        }
        runCurrent()

        assertEquals(CallRooms.MAX_MESH - 1, h.engine.peers.count { !it.closed }, "the placer's leg and six more")
        // Accepting's answer goes to every member; a mesh answer goes to its offerer alone.
        val answered = h.sentOf(CallSignal.Type.ANSWER).filter { it.wrapTo.size == 1 }.map { it.wrapTo.single() }
        assertEquals(offerers.take(6), answered)
        val busy = h.sentOf(CallSignal.Type.REJECT)
        assertEquals(offerers.drop(6).map { setOf(it) }, busy.map { it.wrapTo }, "each refused offerer, told alone")
        assertTrue(busy.all { it.content == CallSignals.BUSY })
        assertIs<CallState.Connected>(h.state)
    }

    @Test
    fun `a member answering a full call is not connected to (G3)`() = runTest {
        val h = harness()
        inBigCall(h)
        crowd.subList(1, 7).forEach { from ->
            h.manager.onSignal(signal(CallSignal.Type.OFFER, from = from, to = setOf(me, crowd[0]), content = "offer"))
        }
        runCurrent()
        val peers = h.engine.peers.size
        val offers = h.sentOf(CallSignal.Type.OFFER).size

        h.manager.onSignal(signal(CallSignal.Type.ANSWER, from = crowd[8], to = setOf(me, crowd[0]), content = "answer"))
        runCurrent()
        advanceTimeBy(CallManager.MESH_FALLBACK + 1.seconds)
        runCurrent()

        assertEquals(peers, h.engine.peers.size)
        assertEquals(offers, h.sentOf(CallSignal.Type.OFFER).size)
        assertNull(h.participants[crowd[8]])
    }

    @Test
    fun `joining a call that is already full is refused, not joined in part (G3)`() = runTest {
        val h = harness()
        assertFalse(h.manager.joinCall(callId, roomId, crowd.take(CallRooms.MAX_MESH), bigRoom.members))
        assertEquals(0, h.engine.peers.size)
        assertTrue(h.manager.joinCall(callId, roomId, crowd.take(CallRooms.MAX_MESH - 1), bigRoom.members))
    }
}
