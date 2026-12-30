package mobi.giza.compose.nostr.call

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nipACWebRtcCalls.WebRtcCallFactory
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallAnswerEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallIceCandidateEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.events.CallOfferEvent
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KindRegistry
import mobi.giza.compose.nostr.media.PeerSignal
import mobi.giza.compose.nostr.media.PeerSignalWraps

/**
 * docs/p2p-voice-calls.md, D1 and Phase 1: NIP-AC's events, wrapped and opened, against the
 * test vectors nips#2301 lists (E, W) and the adversarial cases a call has to survive.
 */
class CallSignalWrapsJvmTest {

    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val carol = NostrSignerInternal(KeyPair())
    private val mallory = NostrSignerInternal(KeyPair())
    private val createdAt = 1_800_000_000L
    private val callId = "550e8400-e29b-41d4-a716-446655440000"
    private val sdp = "v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AB:CD\r\n"

    private suspend fun offerFromAliceToBob(): Event =
        CallSignalWraps.sign(alice, CallSignal.Type.OFFER, listOf(bob.pubKey), callId, sdp, createdAt, CallType.VOICE)

    @Test
    fun `an offer round-trips through an ephemeral wrap that hides its sender (E1, W1, W13, W15, W16)`() = runBlocking {
        val inner = offerFromAliceToBob()
        val wrap = CallSignalWraps.wrap(inner, bob.pubKey, createdAt)

        assertEquals(CallSignals.WRAP_KIND, wrap.kind)
        assertNotEquals(alice.pubKey, wrap.pubKey, "the wrap is signed by a throwaway key")
        assertEquals(listOf(bob.pubKey), wrap.tags.filter { it[0] == "p" }.map { it[1] })
        assertEquals(createdAt + CallSignals.LIFETIME_SECONDS, DisappearingMessages.expirationOf(wrap.tags, createdAt))
        assertEquals(createdAt + CallSignals.LIFETIME_SECONDS, DisappearingMessages.expirationOf(inner.tags, createdAt))

        val opened = assertNotNull(CallSignalWraps.open(wrap, bob))
        assertEquals(CallSignal.Type.OFFER, opened.type)
        assertEquals(alice.pubKey, opened.sender)
        assertEquals(setOf(bob.pubKey), opened.recipients)
        assertEquals(callId, opened.callId)
        assertEquals(CallType.VOICE, opened.callType)
        assertEquals(sdp, opened.content, "CRLF and the rest of a session description survive")
        assertFalse(opened.isGroup)
    }

    @Test
    fun `quartz reads what Giza signs (interop)`() = runBlocking {
        val inner = offerFromAliceToBob()
        val asQuartz = CallOfferEvent(inner.id, inner.pubKey, inner.createdAt, inner.tags, inner.content, inner.sig)
        assertTrue(asQuartz.verify())
        assertEquals(callId, asQuartz.callId())
        assertEquals(CallType.VOICE, asQuartz.callType())
        assertEquals(sdp, asQuartz.sdpOffer())
        assertEquals(setOf(bob.pubKey), asQuartz.recipientPubKeys())
        assertTrue(inner.tags.any { it[0] == "alt" }, "nips#2301 requires an alt tag")
    }

    @Test
    fun `Giza reads what quartz signs and wraps (interop)`() = runBlocking {
        val result = WebRtcCallFactory().createCallOffer(
            sdpOffer = sdp,
            calleePubKey = bob.pubKey,
            callId = callId,
            callType = CallType.VIDEO,
            signer = alice,
        )
        val opened = assertNotNull(CallSignalWraps.open(result.wrap, bob))
        assertEquals(CallSignal.Type.OFFER, opened.type)
        assertEquals(CallType.VIDEO, opened.callType)
        assertEquals(alice.pubKey, opened.sender)
        assertEquals(sdp, opened.content)
    }

    @Test
    fun `an answer carries no call type (E2, W3)`() = runBlocking {
        val inner = CallSignalWraps.sign(bob, CallSignal.Type.ANSWER, listOf(alice.pubKey), callId, sdp, createdAt)
        assertTrue(inner.tags.none { it[0] == CallSignals.CALL_TYPE_TAG })
        assertEquals(CallAnswerEvent.KIND, inner.kind)
        val opened = assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(inner, alice.pubKey, createdAt), alice))
        assertEquals(CallSignal.Type.ANSWER, opened.type)
        assertNull(opened.callType)
    }

    @Test
    fun `an ICE candidate's JSON survives quotes, backslashes and quartz's reader (E17, E18, W4, W17)`() = runBlocking {
        val candidate = CallSignals.IceCandidate(
            candidate = "candidate:842163049 1 udp 1677729535 203.0.113.1 44323 typ srflx raddr 0.0.0.0 rport 0 \"odd\\\"",
            sdpMid = "0",
            sdpMLineIndex = 0,
        )
        val inner = CallSignalWraps.sign(alice, CallSignal.Type.ICE_CANDIDATE, listOf(bob.pubKey), callId, CallSignals.encodeCandidate(candidate), createdAt)
        val opened = assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(inner, bob.pubKey, createdAt), bob))
        assertEquals(candidate, opened.iceCandidate())

        val asQuartz = CallIceCandidateEvent(inner.id, inner.pubKey, inner.createdAt, inner.tags, inner.content, inner.sig)
        assertEquals(candidate.candidate, asQuartz.candidateSdp())
        assertEquals("0", asQuartz.sdpMid())
    }

    @Test
    fun `a hangup and a busy reject keep their reason, even empty (E4, E5, W5, W6)`() = runBlocking {
        listOf(CallSignal.Type.HANGUP to "", CallSignal.Type.REJECT to CallSignals.BUSY).forEach { (type, reason) ->
            val inner = CallSignalWraps.sign(bob, type, listOf(alice.pubKey), callId, reason, createdAt)
            val opened = assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(inner, alice.pubKey, createdAt), alice))
            assertEquals(type, opened.type)
            assertEquals(reason, opened.content)
        }
    }

    @Test
    fun `a group offer names every callee and the group includes the caller (E7, E16, W8)`() = runBlocking {
        val callees = listOf(bob.pubKey, carol.pubKey)
        val inner = CallSignalWraps.sign(alice, CallSignal.Type.OFFER, callees, callId, sdp, createdAt, CallType.VOICE)
        val toBob = CallSignalWraps.wrap(inner, bob.pubKey, createdAt)
        val opened = assertNotNull(CallSignalWraps.open(toBob, bob))
        assertTrue(opened.isGroup)
        assertEquals(setOf(alice.pubKey, bob.pubKey, carol.pubKey), opened.groupMembers)
        assertNull(CallSignalWraps.open(toBob, carol), "Carol's offer is her own wrap; Bob's is not addressed to her")
    }

    @Test
    fun `each wrap has its own throwaway key (W14)`() = runBlocking {
        val inner = offerFromAliceToBob()
        assertNotEquals(CallSignalWraps.wrap(inner, bob.pubKey, createdAt).pubKey, CallSignalWraps.wrap(inner, bob.pubKey, createdAt).pubKey)
    }

    @Test
    fun `a wrap for someone else does not open (W2)`() = runBlocking {
        val wrap = CallSignalWraps.wrap(offerFromAliceToBob(), bob.pubKey, createdAt)
        assertNull(runCatching { CallSignalWraps.open(wrap, mallory) }.getOrNull())
    }

    @Test
    fun `an event whose signature does not match its content is dropped`() = runBlocking {
        val genuine = offerFromAliceToBob()
        val forged = Event(genuine.id, genuine.pubKey, genuine.createdAt, genuine.kind, genuine.tags, "v=0\r\nforged\r\n", genuine.sig)
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(forged, bob.pubKey, createdAt), bob))
    }

    @Test
    fun `an event that names someone else is dropped even when wrapped to the recipient`() = runBlocking {
        // Mallory re-wraps an offer Alice made for Carol, to ring Bob with it.
        val forCarol = CallSignalWraps.sign(alice, CallSignal.Type.OFFER, listOf(carol.pubKey), callId, sdp, createdAt, CallType.VOICE)
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(forCarol, bob.pubKey, createdAt), bob))
    }

    @Test
    fun `the user's own answer, from another device, opens though it names nobody else here (multi-device)`() = runBlocking {
        val selfAnswer = CallSignalWraps.sign(bob, CallSignal.Type.ANSWER, listOf(bob.pubKey), callId, sdp, createdAt)
        val opened = assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(selfAnswer, bob.pubKey, createdAt), bob))
        assertEquals(bob.pubKey, opened.sender)
    }

    @Test
    fun `an offer without a call type, or with a malformed call id, is dropped`() = runBlocking {
        val noType = bob.sign<Event>(createdAt, CallOfferEvent.KIND, arrayOf(arrayOf("p", carol.pubKey), arrayOf("call-id", callId)), sdp)
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(noType, carol.pubKey, createdAt), carol))

        val badId = bob.sign<Event>(
            createdAt,
            CallAnswerEvent.KIND,
            arrayOf(arrayOf("p", carol.pubKey), arrayOf("call-id", "{\"not\":\"an id\"}")),
            sdp,
        )
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(badId, carol.pubKey, createdAt), carol))
    }

    @Test
    fun `an event with two call ids or two call types is ambiguous and dropped`() = runBlocking {
        val twoIds = bob.sign<Event>(
            createdAt,
            CallAnswerEvent.KIND,
            arrayOf(arrayOf("p", carol.pubKey), arrayOf("call-id", callId), arrayOf("call-id", "11111111-2222-3333-4444-555555555555")),
            sdp,
        )
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(twoIds, carol.pubKey, createdAt), carol))

        val twoTypes = bob.sign<Event>(
            createdAt,
            CallOfferEvent.KIND,
            arrayOf(arrayOf("p", carol.pubKey), arrayOf("call-id", callId), arrayOf("call-type", "voice"), arrayOf("call-type", "video")),
            sdp,
        )
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(twoTypes, carol.pubKey, createdAt), carol))
    }

    // ---- docs/p2p-group-calls.md, G4: the room hint ----------------------------------------------

    @Test
    fun `a group offer's room hint round-trips (G4)`() = runBlocking {
        val hint = mobi.giza.compose.calls.CallRooms.hintOf("room-1")
        val event = CallSignalWraps.sign(
            alice, CallSignal.Type.OFFER, listOf(bob.pubKey, carol.pubKey), callId, sdp, createdAt, CallType.VOICE, roomHint = hint,
        )
        val opened = assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(event, bob.pubKey, createdAt), bob))
        assertEquals(hint, opened.roomHint)
        assertTrue(opened.isGroup)
        assertEquals(64, hint.length)
        assertNotEquals(hint, mobi.giza.compose.calls.CallRooms.hintOf("room-2"))
    }

    @Test
    fun `an event with two room hints is ambiguous and dropped, and one that is not a hash is no hint (G4)`() = runBlocking {
        val hint = mobi.giza.compose.calls.CallRooms.hintOf("room-1")
        val two = alice.sign<Event>(
            createdAt,
            CallOfferEvent.KIND,
            arrayOf(arrayOf("p", bob.pubKey), arrayOf("call-id", callId), arrayOf("call-type", "voice"), arrayOf("room", hint), arrayOf("room", hint)),
            sdp,
        )
        assertNull(CallSignalWraps.open(CallSignalWraps.wrap(two, bob.pubKey, createdAt), bob))

        val notAHash = alice.sign<Event>(
            createdAt,
            CallOfferEvent.KIND,
            arrayOf(arrayOf("p", bob.pubKey), arrayOf("call-id", callId), arrayOf("call-type", "voice"), arrayOf("room", "room-1")),
            sdp,
        )
        assertNull(assertNotNull(CallSignalWraps.open(CallSignalWraps.wrap(notAHash, bob.pubKey, createdAt), bob)).roomHint)
    }

    @Test
    fun `a file's peer signal is not a call, and a call is not a file's peer signal`() = runBlocking {
        val fileSignal = PeerSignal(PeerSignal.Type.OFFER, "d54c6fd2d929b4b17310323aec5d2c149dfc4b6e", "11".repeat(20), "22".repeat(20), "v=0\r\n")
        assertNull(CallSignalWraps.open(PeerSignalWraps.wrap(alice, bob.pubKey, fileSignal, createdAt), bob))
        assertNull(PeerSignalWraps.open(CallSignalWraps.wrap(offerFromAliceToBob(), bob.pubKey, createdAt), bob))
    }

    @Test
    fun `NIP-AC's kinds are classified to expire and reserved from hosts (D7)`() {
        assertEquals(6, CallSignals.KINDS.size)
        CallSignals.KINDS.forEach { kind ->
            assertTrue(KindRegistry.isLibraryKind(kind), "$kind")
            assertEquals(
                DisappearingMessages.ExpiryClass.Protocol(CallSignals.LIFETIME_SECONDS),
                DisappearingMessages.classOf(kind),
            )
        }
    }
}
