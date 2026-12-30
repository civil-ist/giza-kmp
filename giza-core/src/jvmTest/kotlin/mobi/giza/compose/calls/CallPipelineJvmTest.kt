package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
    private val carol = NostrSignerInternal(KeyPair())
    private val dave = NostrSignerInternal(KeyPair())

    /** Every subscriber's receiver, by the key its wraps are addressed to. */
    private val subscribers = mutableMapOf<HexKey, MutableList<CallSignalReceiver>>()
    private val relayed = mutableListOf<Event>()
    private val relay = WrapPublisher { wrap, recipient ->
        relayed += wrap
        subscribers[recipient].orEmpty().forEach { it.receive(wrap) }
        true
    }

    private inner class Device(scope: TestScope, signer: NostrSignerInternal, room: CallRoom? = null) {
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
                CallSignalReceiver(
                    signer,
                    now,
                    roomOf = { offer -> room ?: CallRoom("direct", offer.groupMembers, group = false) },
                    deliver = manager::onSignal,
                    isOngoing = manager::isOngoing,
                )
        }

        val state get() = manager.state.value

        /** Every connection this device made reports connected, as ICE would. */
        fun connectAll() = engine.peers.filterNot { it.closed }.forEach { it.listener.onConnected() }

        val openLegs get() = engine.peers.count { !it.closed }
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

    // ---- docs/p2p-group-calls.md, Phase 2: the mesh through real wraps --------------------------

    @Test
    fun `a group call of three forms the full mesh through real wraps`() = runTest {
        val room = CallRoom("room-3", setOf(alice.pubKey, bob.pubKey, carol.pubKey))
        val alicePhone = Device(this, alice, room)
        val bobPhone = Device(this, bob, room)
        val carolPhone = Device(this, carol, room)

        assertTrue(alicePhone.manager.startCall(CallTarget.Group(room.roomId, setOf(bob.pubKey, carol.pubKey))))
        runCurrent()
        assertIs<CallState.Incoming>(bobPhone.state)
        assertIs<CallState.Incoming>(carolPhone.state)
        assertTrue((bobPhone.state as CallState.Active).group)

        bobPhone.manager.accept()
        runCurrent()
        assertEquals(ParticipantState.JOINED, (carolPhone.state as CallState.Active).participants[bob.pubKey])
        carolPhone.manager.accept()
        runCurrent()
        advanceTimeBy(CallManager.MESH_FALLBACK + 1.seconds)
        runCurrent()

        listOf(alicePhone, bobPhone, carolPhone).forEach { it.connectAll() }
        runCurrent()
        for ((device, others) in listOf(
            alicePhone to setOf(bob.pubKey, carol.pubKey),
            bobPhone to setOf(alice.pubKey, carol.pubKey),
            carolPhone to setOf(alice.pubKey, bob.pubKey),
        )) {
            val connected = assertIs<CallState.Connected>(device.state)
            assertEquals(others.associateWith { ParticipantState.CONNECTED }, connected.participants)
            assertEquals(2, device.openLegs, "a leg to each other person, and no stray connection")
        }

        alicePhone.manager.hangup()
        runCurrent()
        assertIs<CallState.Connected>(bobPhone.state, "the caller leaving leaves the others talking (G1)")
        assertEquals(ParticipantState.LEFT, (bobPhone.state as CallState.Active).participants[alice.pubKey])
    }

    @Test
    fun `a group call of four, one person on two devices, forms the mesh once`() = runTest {
        val room = CallRoom("room-4", setOf(alice.pubKey, bob.pubKey, carol.pubKey, dave.pubKey))
        val alicePhone = Device(this, alice, room)
        val bobPhone = Device(this, bob, room)
        val bobDesktop = Device(this, bob, room)
        val carolPhone = Device(this, carol, room)
        val davePhone = Device(this, dave, room)

        alicePhone.manager.startCall(CallTarget.Group(room.roomId, setOf(bob.pubKey, carol.pubKey, dave.pubKey)))
        runCurrent()
        carolPhone.manager.accept()
        runCurrent()
        bobPhone.manager.accept()
        runCurrent()
        assertEquals(EndReason.ANSWERED_ELSEWHERE, (bobDesktop.state as CallState.Ended).reason)
        davePhone.manager.accept()
        runCurrent()
        advanceTimeBy(CallManager.MESH_FALLBACK + 1.seconds)
        runCurrent()
        val talking = listOf(alicePhone, bobPhone, carolPhone, davePhone)
        talking.forEach { it.connectAll() }
        runCurrent()
        talking.forEach { device ->
            val connected = assertIs<CallState.Connected>(device.state)
            assertEquals(3, connected.participants.values.count { it == ParticipantState.CONNECTED })
            assertEquals(3, device.openLegs)
        }
        assertEquals(0, bobDesktop.openLegs)
    }

    @Test
    fun `a member who was not rung joins a call already going, and the mesh reaches them (Phase 7)`() = runTest {
        val room = CallRoom("room-late", setOf(alice.pubKey, bob.pubKey, carol.pubKey))
        val alicePhone = Device(this, alice, room)
        val bobPhone = Device(this, bob, room)
        val carolPhone = Device(this, carol, room)

        alicePhone.manager.startCall(CallTarget.Group(room.roomId, setOf(bob.pubKey), room.members - alice.pubKey))
        runCurrent()
        bobPhone.manager.accept()
        runCurrent()
        val callId = (alicePhone.state as CallState.Active).callId
        assertEquals(CallState.Idle, carolPhone.state, "carol was not rung")

        assertTrue(carolPhone.manager.joinCall(callId, room.roomId, listOf(alice.pubKey, bob.pubKey), room.members))
        runCurrent()
        listOf(alicePhone, bobPhone, carolPhone).forEach { it.connectAll() }
        runCurrent()
        for (device in listOf(alicePhone, bobPhone, carolPhone)) {
            val connected = assertIs<CallState.Connected>(device.state)
            assertEquals(2, connected.participants.values.count { it == ParticipantState.CONNECTED })
            assertEquals(2, device.openLegs)
        }
    }
}
