package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.nostr.call.CallSignalReceiver
import mobi.giza.compose.nostr.call.CallSignals
import mobi.giza.compose.nostr.media.WrapPublisher

/**
 * docs/p2p-voice-calls.md, Phase 2: two people's [CallManager]s talking through real NIP-AC
 * signing and wrapping, an in-memory relay, and a [CallSignalReceiver] each -- nips#2301's full
 * pipeline (I1-I4, I10, W12), with a second device of Bob's to see it stop ringing.
 */
class CallPipelineJvmTest {

    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())

    /** Every subscriber's receiver, by the key its wraps are addressed to. */
    private val subscribers = mutableMapOf<HexKey, MutableList<CallSignalReceiver>>()
    private val relayed = mutableListOf<Event>()
    private val relay = WrapPublisher { wrap, recipient ->
        relayed += wrap
        subscribers[recipient].orEmpty().forEach { it.receive(wrap) }
        true
    }

    private inner class Device(scope: TestScope, signer: NostrSignerInternal) {
        val engine = FakeCallMediaEngine()
        val now = { 1_800_000_000L + scope.testScheduler.currentTime / 1000 }
        val manager = CallManager(
            me = signer.pubKey,
            sender = NostrCallSignalSender(signer, relay, now),
            engine = engine,
            scope = scope.backgroundScope,
            now = now,
        )

        init {
            subscribers.getOrPut(signer.pubKey) { mutableListOf() } +=
                CallSignalReceiver(signer, now, mayRing = { true }, deliver = manager::onSignal)
        }

        val state get() = manager.state.value
    }

    @Test
    fun `a call rings both of Bob's devices, one answers, the other stops, and audio connects`() = runTest {
        val alicePhone = Device(this, alice)
        val bobPhone = Device(this, bob)
        val bobDesktop = Device(this, bob)

        alicePhone.manager.startCall(bob.pubKey)
        runCurrent()
        assertIs<CallState.Offering>(alicePhone.state)
        assertIs<CallState.Incoming>(bobPhone.state)
        assertIs<CallState.Incoming>(bobDesktop.state)
        assertTrue(relayed.all { it.kind == CallSignals.WRAP_KIND }, "every wrap is ephemeral")
        assertTrue(relayed.none { it.pubKey == alice.pubKey }, "no wrap is signed by Alice's own key")

        bobPhone.manager.accept()
        runCurrent()
        assertIs<CallState.Connecting>(alicePhone.state)
        assertIs<CallState.Connecting>(bobPhone.state)
        assertEquals(EndReason.ANSWERED_ELSEWHERE, (bobDesktop.state as CallState.Ended).reason)
        assertEquals("answer-0", alicePhone.engine.last.remoteAnswer)

        val candidate = CallSignals.IceCandidate("candidate:1 1 udp 2122260223 192.0.2.7 50000 typ host", "0", 0)
        alicePhone.engine.last.listener.onIceCandidate(candidate)
        runCurrent()
        assertEquals(listOf(candidate), bobPhone.engine.last.added)

        alicePhone.engine.last.listener.onConnected()
        bobPhone.engine.last.listener.onConnected()
        runCurrent()
        assertIs<CallState.Connected>(alicePhone.state)
        assertIs<CallState.Connected>(bobPhone.state)

        bobPhone.manager.hangup()
        runCurrent()
        assertEquals(EndReason.HANGUP, (bobPhone.state as CallState.Ended).reason)
        assertEquals(EndReason.PEER_HANGUP, (alicePhone.state as CallState.Ended).reason)
    }

    @Test
    fun `declining on one device ends the ring on the other and tells the caller`() = runTest {
        val alicePhone = Device(this, alice)
        val bobPhone = Device(this, bob)
        val bobDesktop = Device(this, bob)

        alicePhone.manager.startCall(bob.pubKey)
        runCurrent()
        bobDesktop.manager.reject()
        runCurrent()
        assertEquals(EndReason.PEER_REJECTED, (alicePhone.state as CallState.Ended).reason)
        assertEquals(EndReason.REJECTED_ELSEWHERE, (bobPhone.state as CallState.Ended).reason)
    }
}
