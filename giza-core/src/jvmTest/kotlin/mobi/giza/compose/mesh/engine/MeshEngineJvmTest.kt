package mobi.giza.compose.mesh.engine

import mobi.giza.compose.mesh.noise.NoiseKeyPair
import mobi.giza.compose.mesh.wire.Announce
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.MeshPacket
import mobi.giza.compose.mesh.wire.MeshSigningKey
import mobi.giza.compose.mesh.wire.MessageType
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.PacketSigning
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The link engine on [MeshSimulator]'s virtual time (Phase 2). */
class MeshEngineJvmTest {

    private fun giza(body: String) = NoisePayloadType.frame(NoisePayloadType.GIZA, body.encodeToByteArray())

    private fun MeshSimulator.Node.payloads(): List<String> =
        received<MeshEvent.PrivatePayload>().filter { it.type == NoisePayloadType.GIZA }.map { it.body.decodeToString() }

    @Test
    fun `two linked phones see each other, directly, with Giza's marker`() {
        val sim = MeshSimulator()
        sim.node("a")
        sim.node("b", MeshIdentity.generate("b", giza = false))
        sim.connect("a", "b")
        sim.run()
        val seenByA = assertNotNull(sim["a"].engine.peer(sim["b"].peerId))
        assertTrue(seenByA.direct)
        assertFalse(seenByA.giza, "a stock-looking peer was taken for Giza")
        val seenByB = assertNotNull(sim["b"].engine.peer(sim["a"].peerId))
        assertTrue(seenByB.giza)
        assertEquals("a", seenByB.nickname)
    }

    @Test
    fun `a private payload opens a session, proves state both ways, and arrives`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        assertTrue(sim.sendPrivate("a", "b", giza("hello")))
        sim.run()
        assertEquals(listOf("hello"), sim["b"].payloads())
        assertTrue(sim["a"].engine.hasSession(sim["b"].peerId))
        assertTrue(sim["b"].engine.hasSession(sim["a"].peerId))
        val proven = sim["a"].received<MeshEvent.PeerStateProven>().single()
        assertTrue(proven.matchesAnnounce)
        assertEquals(1, sim["b"].received<MeshEvent.PeerStateProven>().size)
        // Further sends reuse the session.
        sim.sendPrivate("b", "a", giza("back"))
        sim.run()
        assertEquals(listOf("back"), sim["a"].payloads())
    }

    @Test
    fun `seven hops away, through relays, a large payload arrives in fragments`() {
        val sim = MeshSimulator()
        val names = (0..6).map { "n$it" }
        names.forEach { sim.node(it) }
        names.zipWithNext().forEach { (x, y) -> sim.connect(x, y) }
        sim.run()
        val far = assertNotNull(sim["n0"].engine.peer(sim["n6"].peerId), "n0 never heard n6's relayed announce")
        assertFalse(far.direct)
        val big = "x".repeat(5_000)
        assertTrue(sim.sendPrivate("n0", "n6", giza(big)))
        sim.run(10_000)
        assertEquals(listOf(big), sim["n6"].payloads())
        // Nobody in between could read it.
        names.drop(1).dropLast(1).forEach { assertTrue(sim[it].payloads().isEmpty()) }
    }

    @Test
    fun `a broadcast reaches everyone once in a dense mesh, and relays stay bounded`() {
        val sim = MeshSimulator()
        val names = (0..5).map { "n$it" }
        names.forEach { sim.node(it, config = MeshConfig(maxLinks = 8)) }
        for (i in names.indices) for (j in i + 1 until names.size) sim.connect(names[i], names[j])
        sim.run()
        val before = names.sumOf { sim[it].writes }
        val (ok, out) = sim["n0"].engine.broadcast("hi all".encodeToByteArray())
        assertTrue(ok)
        sim["n0"].apply(out)
        sim.run()
        names.drop(1).forEach { n ->
            val got = sim[n].received<MeshEvent.PublicMessage>()
            assertEquals(1, got.size, "$n heard the broadcast ${got.size} times")
            assertEquals("hi all", got.single().payload.decodeToString())
        }
        val writes = names.sumOf { sim[it].writes } - before
        // Each node relays a first sighting once to its other links: at most n·(n−1) writes.
        assertTrue(writes <= names.size * (names.size - 1), "a storm: $writes writes")
    }

    @Test
    fun `both sides opening at once ends with one working session each way`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        sim.sendPrivate("a", "b", giza("from a"))
        sim.sendPrivate("b", "a", giza("from b"))
        sim.run()
        assertEquals(listOf("from a"), sim["b"].payloads())
        assertEquals(listOf("from b"), sim["a"].payloads())
        sim.sendPrivate("a", "b", giza("again"))
        sim.run()
        assertEquals(listOf("from a", "again"), sim["b"].payloads())
    }

    @Test
    fun `on a lossy link the handshake retries and the payload gets through`() {
        val sim = MeshSimulator(seed = 3)
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        sim.lossRate = 0.4
        sim.sendPrivate("a", "b", giza("eventually"))
        repeat(20) { if (sim["b"].payloads().isEmpty()) sim.run(10_000, tickMs = 5_000) }
        assertEquals(listOf("eventually"), sim["b"].payloads())
    }

    @Test
    fun `a peer that restarted is offered a new session, and later sends arrive`() {
        val sim = MeshSimulator()
        val bIdentity = MeshIdentity.generate("b")
        sim.node("a"); sim.node("b", bIdentity)
        sim.connect("a", "b")
        sim.run()
        sim.sendPrivate("a", "b", giza("one"))
        sim.run()
        // b restarts with the same identity and no sessions.
        sim.disconnect("a", "b")
        sim.node("b", bIdentity)
        sim.connect("a", "b")
        sim.run()
        sim.sendPrivate("a", "b", giza("lost: b has no session")) // a still holds its old session
        sim.run(10_000)
        sim.sendPrivate("a", "b", giza("two"))
        sim.run(10_000)
        assertTrue("two" in sim["b"].payloads(), "the session never recovered: ${sim["b"].payloads()}")
    }

    @Test
    fun `an announce that does not derive from its key, or re-keys a pinned id, is ignored`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val victim = sim["b"].peerId
        val mallory = MeshSigningKey.generate()

        // Claims b's id with someone else's Noise key.
        val forged = PacketSigning.sign(
            MeshPacket(
                type = MessageType.ANNOUNCE, ttl = 7, timestamp = sim.nowMs + 1, senderId = victim,
                payload = Announce("b", NoiseKeyPair.generate().publicKey, mallory.publicKey).encode(),
            ),
            mallory,
        )
        val a = sim["a"]
        val realKey = a.engine.peer(victim)!!.signingPublicKey
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", forged.encode()), sim.nowMs))
        assertContentEquals(realKey, a.engine.peer(victim)!!.signingPublicKey)

        // b's real Noise key but another signing key: refused by the pin.
        val bNoise = a.engine.peer(victim)!!.noisePublicKey
        val rekeyed = PacketSigning.sign(
            MeshPacket(
                type = MessageType.ANNOUNCE, ttl = 7, timestamp = sim.nowMs + 2, senderId = victim,
                payload = Announce("mallory", bNoise, mallory.publicKey).encode(),
            ),
            mallory,
        )
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", rekeyed.encode()), sim.nowMs))
        assertEquals("b", a.engine.peer(victim)!!.nickname)
        assertFalse(mallory.publicKey.contentEquals(a.engine.peer(victim)!!.signingPublicKey))
    }

    @Test
    fun `a public message signed by the wrong key is dropped`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val forged = PacketSigning.sign(
            MeshPacket(type = MessageType.MESSAGE, ttl = 7, timestamp = sim.nowMs, senderId = sim["b"].peerId, payload = "fake".encodeToByteArray()),
            MeshSigningKey.generate(),
        )
        sim["a"].apply(sim["a"].engine.onRadioEvent(RadioEvent.Received("a>b", forged.encode()), sim.nowMs))
        assertTrue(sim["a"].received<MeshEvent.PublicMessage>().isEmpty())
    }

    @Test
    fun `a session can only be opened to the key the id derives from`() {
        // Mallory answers a handshake meant for b with her own static key: the peer-id check refuses it.
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val b = sim["b"].peerId
        val a = sim["a"]
        val (_, out) = a.engine.sendPrivate(b, giza("secret"), sim.nowMs)
        val m1 = (out.commands.single() as RadioCommand.Write).bytes
        val initiatorEphemeral = MeshPacket.decode(m1).payload
        val mallory = mobi.giza.compose.mesh.noise.NoiseHandshake.responder(NoiseKeyPair.generate())
        mallory.readMessage(initiatorEphemeral)
        val m2 = MeshPacket(type = MessageType.NOISE_HANDSHAKE, ttl = 7, timestamp = sim.nowMs, senderId = b, recipientId = a.peerId, payload = mallory.writeMessage())
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", m2.encode()), sim.nowMs))
        assertFalse(a.engine.hasSession(b))
        assertTrue(a.received<MeshEvent.SessionEstablished>().isEmpty())
    }

    @Test
    fun `a silent link is culled, unless this process was the one frozen`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val a = sim["a"]
        // A normal tick cadence with no frames arriving: culled after 90 s.
        var t = sim.nowMs
        repeat(5) {
            t += 15_000
            a.apply(a.engine.onTick(t))
        }
        assertEquals(1, a.engine.linkCount)
        repeat(2) {
            t += 15_000
            a.apply(a.engine.onTick(t))
        }
        assertEquals(0, a.engine.linkCount)

        // A second pair, where a's ticks stop for ten minutes: re-seeded, not culled.
        val sim2 = MeshSimulator()
        sim2.node("a"); sim2.node("b")
        sim2.connect("a", "b")
        sim2.run()
        val a2 = sim2["a"]
        a2.apply(a2.engine.onTick(sim2.nowMs))
        a2.apply(a2.engine.onTick(sim2.nowMs + 600_000))
        assertEquals(1, a2.engine.linkCount)
    }

    @Test
    fun `a link that never announces a verifiable peer is dropped after six seconds`() {
        val sim = MeshSimulator()
        val a = sim.node("a")
        a.apply(a.engine.onRadioEvent(RadioEvent.LinkUp("a>junk", "junk"), sim.nowMs))
        a.apply(a.engine.onTick(sim.nowMs + 5_000))
        assertEquals(1, a.engine.linkCount)
        val out = a.engine.onTick(sim.nowMs + 6_000)
        assertTrue(out.commands.any { it is RadioCommand.Disconnect && it.link == "a>junk" })
        assertEquals(0, a.engine.linkCount)
    }

    @Test
    fun `dials are gated one at a time per device, capped, and backed off after a failure`() {
        val sim = MeshSimulator()
        val a = sim.node("a", config = MeshConfig(maxLinks = 2))
        var t = sim.nowMs
        fun dials(out: EngineOutput) = out.commands.filterIsInstance<RadioCommand.Dial>().map { it.device }
        assertEquals(listOf("d1"), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d1", -50), t)))
        assertEquals(emptyList(), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d1", -50), t)))
        assertEquals(listOf("d2"), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d2", -50), t)))
        assertEquals(emptyList(), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d3", -50), t)), "over the cap")
        a.engine.onRadioEvent(RadioEvent.DialFailed("d1"), t)
        assertEquals(emptyList(), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d1", -50), t + 1_000)), "inside backoff")
        t += 31_000
        a.engine.onTick(t)
        assertEquals(listOf("d1"), dials(a.engine.onRadioEvent(RadioEvent.Discovered("d1", -50), t)))
    }

    @Test
    fun `a dial through the simulator's radio links the two phones`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.inRange("a", "b")
        sim["a"].apply(sim["a"].engine.onRadioEvent(RadioEvent.Discovered("b", -40), sim.nowMs))
        sim.run()
        assertNotNull(sim["a"].engine.peer(sim["b"].peerId))
        assertNotNull(sim["b"].engine.peer(sim["a"].peerId))
    }

    @Test
    fun `a peer gone out of hearing is forgotten`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b"); sim.node("c")
        sim.connect("a", "b"); sim.connect("b", "c")
        sim.run()
        assertNotNull(sim["a"].engine.peer(sim["c"].peerId))
        sim.disconnect("b", "c")
        sim.run(200_000, tickMs = 15_000)
        assertNull(sim["a"].engine.peer(sim["c"].peerId))
        assertTrue(sim["a"].received<MeshEvent.PeerLost>().any { it.peerId == sim["c"].peerId })
        assertNotNull(sim["a"].engine.peer(sim["b"].peerId), "a linked peer kept announcing and must stay")
    }

    @Test
    fun `sends to an unknown peer, or past the queue, are refused`() {
        val sim = MeshSimulator()
        sim.node("a", config = MeshConfig(maxPendingPerPeer = 2)); sim.node("b"); sim.node("c")
        assertFalse(sim.sendPrivate("a", "b", giza("nobody knows b yet")))
        sim.connect("a", "b")
        sim.connect("a", "c")
        sim.run()
        sim.disconnect("a", "b") // b known, but unreachable: the handshake cannot finish
        assertTrue(sim.sendPrivate("a", "b", giza("1")))
        assertTrue(sim.sendPrivate("a", "b", giza("2")))
        assertFalse(sim.sendPrivate("a", "b", giza("3")))
        assertEquals(MeshId.SIZE, sim["b"].peerId.toByteArray().size)
    }

    @Test
    fun `with no link up a send says no, even over a live session`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        assertTrue(sim.sendPrivate("a", "b", giza("hello")))
        sim.run()
        assertTrue(sim["a"].engine.hasSession(sim["b"].peerId))
        sim.disconnect("a", "b") // the session outlives the link, which is how a relink resumes it
        assertTrue(sim["a"].engine.hasSession(sim["b"].peerId))
        assertFalse(sim.sendPrivate("a", "b", giza("into the void")), "nothing was written, so it was not handed over")
    }

    @Test
    fun `a small-order message 1 is refused, and the engine goes on working`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val a = sim["a"]
        val zeros = MeshPacket(
            type = MessageType.NOISE_HANDSHAKE, ttl = 7, timestamp = sim.nowMs, senderId = sim["b"].peerId,
            recipientId = a.peerId, payload = ByteArray(32),
        )
        // Answering it puts the zero key into `ee`: the engine must refuse it, not throw out of here.
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", zeros.encode()), sim.nowMs))
        assertFalse(a.engine.hasSession(sim["b"].peerId))
        sim.sendPrivate("b", "a", giza("still listening"))
        sim.run(10_000)
        assertTrue("still listening" in a.payloads(), "the engine stopped working: ${a.payloads()}")
    }

    @Test
    fun `a handshake from a sender that never announced gets no answer`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b")
        sim.connect("a", "b")
        sim.run()
        val a = sim["a"]
        val stranger = MeshIdentity.generate("stranger")
        val m1 = mobi.giza.compose.mesh.noise.NoiseHandshake.initiator(stranger.noise).writeMessage()
        val packet = MeshPacket(
            type = MessageType.NOISE_HANDSHAKE, ttl = 7, timestamp = sim.nowMs, senderId = stranger.peerId,
            recipientId = a.peerId, payload = m1,
        )
        val out = a.engine.onRadioEvent(RadioEvent.Received("a>b", packet.encode()), sim.nowMs)
        assertTrue(out.commands.none { it is RadioCommand.Write && MeshPacket.decode(it.bytes).recipientId == stranger.peerId })
    }

    @Test
    fun `a LEAVE counts only from the neighbour it names, and is never relayed`() {
        val sim = MeshSimulator()
        sim.node("a"); sim.node("b"); sim.node("c")
        sim.connect("a", "b")
        sim.connect("b", "c")
        sim.run()
        val a = sim["a"]
        val c = sim["c"].peerId
        val b = sim["b"].peerId
        assertNotNull(a.engine.peer(c), "a hears c through b")

        // b's link forges c's LEAVE: c is not b, so nothing happens.
        val forged = MeshPacket(type = MessageType.LEAVE, ttl = 7, timestamp = sim.nowMs, senderId = c, payload = ByteArray(0))
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", forged.encode()), sim.nowMs))
        assertNotNull(a.engine.peer(c))
        assertTrue(a.received<MeshEvent.PeerLost>().none { it.peerId == c })

        // c's own LEAVE, heard by b directly, takes c away there but goes no further.
        val genuine = MeshPacket(type = MessageType.LEAVE, ttl = 7, timestamp = sim.nowMs + 1, senderId = c, payload = ByteArray(0))
        val atB = sim["b"].engine.onRadioEvent(RadioEvent.Received("b>c", genuine.encode()), sim.nowMs)
        assertNull(sim["b"].engine.peer(c))
        assertTrue(atB.commands.none { it is RadioCommand.Write && MeshPacket.decode(it.bytes).type == MessageType.LEAVE })

        // b's own, on b's link, is believed.
        val bLeaves = MeshPacket(type = MessageType.LEAVE, ttl = 7, timestamp = sim.nowMs + 2, senderId = b, payload = ByteArray(0))
        a.apply(a.engine.onRadioEvent(RadioEvent.Received("a>b", bLeaves.encode()), sim.nowMs))
        assertNull(a.engine.peer(b))
    }
}
