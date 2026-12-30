package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.media.MembershipChange
import mobi.giza.compose.nostr.media.MembershipFence
import mobi.giza.compose.nostr.media.WrapPublisher

/**
 * docs/p2p-group-calls.md, G5: a group call's wraps go only to the room's members as they are, and
 * the fence tells a call who is leaving.
 */
class CallMembershipJvmTest {

    private val me = NostrSignerInternal(KeyPair())
    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val callId = "550e8400-e29b-41d4-a716-446655440000"

    @Test
    fun `a group call's wraps go to members only, and to this person's own devices`() = runTest {
        val fence = MembershipFence()
        fence.membersAre("room-1", listOf(me.pubKey, alice.pubKey))
        val reached = mutableListOf<HexKey>()
        val sender = NostrCallSignalSender(me, WrapPublisher { _, to -> reached += to; true }, now = { 1_800_000_000L }, fence = fence)

        val delivered = sender.send(
            OutgoingCallSignal(
                CallSignal.Type.ANSWER, callId, setOf(alice.pubKey, bob.pubKey), setOf(alice.pubKey, bob.pubKey, me.pubKey), "sdp",
                roomHint = CallRooms.hintOf("room-1"), roomId = "room-1",
            ),
        )
        assertFalse(delivered, "bob, removed, got nothing")
        assertEquals(setOf(alice.pubKey, me.pubKey), reached.toSet())
    }

    @Test
    fun `a one-to-one call's wraps are not fenced`() = runTest {
        val fence = MembershipFence()
        fence.membersAre("room-1", listOf(me.pubKey))
        val reached = mutableListOf<HexKey>()
        val sender = NostrCallSignalSender(me, WrapPublisher { _, to -> reached += to; true }, now = { 1_800_000_000L }, fence = fence)
        assertTrue(sender.send(OutgoingCallSignal(CallSignal.Type.OFFER, callId, setOf(alice.pubKey), setOf(alice.pubKey), "sdp", com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType.VOICE)))
        assertEquals(listOf(alice.pubKey), reached)
    }

    @Test
    fun `the fence reports a withdrawal before the commit, and the roster after`() = runTest {
        val fence = MembershipFence()
        val seen = mutableListOf<MembershipChange>()
        backgroundScope.launch { fence.changes.toList(seen) }
        runCurrent()
        fence.changing("room-1", leaving = listOf(bob.pubKey), settled = { listOf(me.pubKey, alice.pubKey) }) { }
        runCurrent()
        assertEquals(
            listOf(
                MembershipChange.Leaving("room-1", setOf(bob.pubKey.lowercase())),
                MembershipChange.Members("room-1", setOf(me.pubKey.lowercase(), alice.pubKey.lowercase())),
            ),
            seen,
        )
    }
}
