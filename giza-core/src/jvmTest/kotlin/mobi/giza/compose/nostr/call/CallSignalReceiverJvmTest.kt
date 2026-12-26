package mobi.giza.compose.nostr.call

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** docs/p2p-voice-calls.md, Phase 0 and 1: what NIP-AC says a client may act on (S12, S13, S2). */
class CallSignalReceiverJvmTest {

    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val stranger = NostrSignerInternal(KeyPair())
    private val start = 1_800_000_000L
    private val callId = "550e8400-e29b-41d4-a716-446655440000"

    private var clock = start
    private val delivered = mutableListOf<CallSignal>()
    private val friends = mutableSetOf<HexKey>(alice.pubKey)

    private val receiver = CallSignalReceiver(
        signer = bob,
        now = { clock },
        mayRing = { it in friends },
        deliver = { delivered += it },
    )

    private suspend fun wrapFrom(
        from: NostrSignerInternal,
        type: CallSignal.Type = CallSignal.Type.OFFER,
        to: HexKey = bob.pubKey,
        at: Long = start,
        content: String = "v=0\r\n",
    ) = CallSignalWraps.wrap(
        CallSignalWraps.sign(from, type, listOf(to), callId, content, at, CallType.VOICE.takeIf { type == CallSignal.Type.OFFER }),
        bob.pubKey,
        at,
    )

    @Test
    fun `a fresh offer from someone with a chat is passed on (S22)`() = runTest {
        assertTrue(receiver.receive(wrapFrom(alice)))
        assertEquals(listOf(CallSignal.Type.OFFER), delivered.map { it.type })
    }

    @Test
    fun `an event over twenty seconds old is discarded, and one from the future (S12)`() = runTest {
        clock = start + CallSignals.MAX_AGE_SECONDS + 1
        assertFalse(receiver.receive(wrapFrom(alice)))
        clock = start
        assertFalse(receiver.receive(wrapFrom(alice, at = start + CallSignals.CLOCK_SLACK_SECONDS + 1)))
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `the same event from a second relay is passed on once (S13)`() = runTest {
        val wrap = wrapFrom(alice)
        assertTrue(receiver.receive(wrap))
        assertFalse(receiver.receive(wrap))
        assertEquals(1, delivered.size)
    }

    @Test
    fun `an offer from someone with no chat does not ring (S2)`() = runTest {
        assertFalse(receiver.receive(wrapFrom(stranger)))
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `the rest of a call passes whoever sent it, for the engine to match by call id`() = runTest {
        assertTrue(receiver.receive(wrapFrom(stranger, type = CallSignal.Type.HANGUP, content = "")))
        assertEquals(listOf(CallSignal.Type.HANGUP), delivered.map { it.type })
    }

    @Test
    fun `the user's own answer from another device always passes (multi-device)`() = runTest {
        friends.clear()
        assertTrue(receiver.receive(wrapFrom(bob, type = CallSignal.Type.ANSWER)))
    }
}
