package mobi.giza.compose.mesh.identity

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.mesh.carrier.GizaPayload
import mobi.giza.compose.mesh.engine.MeshEvent
import mobi.giza.compose.mesh.engine.MeshIdentity
import mobi.giza.compose.mesh.engine.MeshSimulator
import mobi.giza.compose.mesh.noise.NoiseKeyPair
import mobi.giza.compose.mesh.wire.MeshWireException
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.SonarAnnounce
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who is nearby (Phase 3): tags, bindings, the Giza payload, Sonar's announce, and the whole exchange on the simulator. */
class MeshPresenceJvmTest {

    private val nip44 = Nip44v2()
    private val now = 1_767_000_000L

    private class Person(val keys: KeyPair = KeyPair()) {
        val npub: HexKey = keys.pubKey.toHexKey()
        val signer = NostrSignerInternal(keys)
    }

    private fun key(a: Person, b: Person) = nip44.computeConversationKey(a.keys.privKey!!, b.keys.pubKey)

    // ── Tags ──

    @Test
    fun `contact tags are symmetric between the two npubs and bound to the sender's Noise key`() {
        val alice = Person()
        val bob = Person()
        val aliceNoise = NoiseKeyPair.generate().publicKey
        val aliceTags = PresenceTagger(listOf(ContactCandidate(bob.npub, key(alice, bob))), emptyList()).ours(aliceNoise, now)
        val bobTagger = PresenceTagger(listOf(ContactCandidate(alice.npub, key(bob, alice))), emptyList())
        assertEquals(setOf(alice.npub), bobTagger.match(aliceTags, aliceNoise, now).contacts)
        // Copied into someone else's session, the same tags name nobody.
        assertTrue(bobTagger.match(aliceTags, NoiseKeyPair.generate().publicKey, now).isEmpty)
        // A stranger's tagger finds nothing either.
        val carol = Person()
        assertTrue(PresenceTagger(listOf(ContactCandidate(carol.npub, key(bob, carol))), emptyList()).match(aliceTags, aliceNoise, now).isEmpty)
    }

    @Test
    fun `clocks either side of midnight still meet, two days apart do not`() {
        val alice = Person(); val bob = Person()
        val noise = NoiseKeyPair.generate().publicKey
        val tags = PresenceTagger(listOf(ContactCandidate(bob.npub, key(alice, bob))), emptyList()).ours(noise, now)
        val bobTagger = PresenceTagger(listOf(ContactCandidate(alice.npub, key(bob, alice))), emptyList())
        assertTrue(!bobTagger.match(tags, noise, now + 86_400).isEmpty)
        assertTrue(!bobTagger.match(tags, noise, now - 86_400).isEmpty)
        assertTrue(bobTagger.match(tags, noise, now + 2 * 86_400).isEmpty)
    }

    @Test
    fun `a group tag matches on a retained epoch, not on one the member no longer holds`() {
        val current = Random(1).nextBytes(32)
        val previous = Random(2).nextBytes(32)
        val noise = NoiseKeyPair.generate().publicKey
        // A member one commit behind still tags with the previous epoch's secret.
        val behind = PresenceTagger(emptyList(), listOf(GroupCandidate("g", listOf(previous), emptySet()))).ours(noise, now)
        val upToDate = PresenceTagger(emptyList(), listOf(GroupCandidate("g", listOf(current, previous), emptySet())))
        assertEquals(setOf("g"), upToDate.match(behind, noise, now).groups)
        // A removed member's old epoch, long gone from retention, matches nothing.
        val removed = PresenceTagger(emptyList(), listOf(GroupCandidate("g", listOf(Random(3).nextBytes(32)), emptySet()))).ours(noise, now)
        assertTrue(upToDate.match(removed, noise, now).isEmpty)
    }

    @Test
    fun `tag lists are padded to a bucket and capped`() {
        assertEquals(16, PresenceTags.padded(emptyList()).size)
        assertEquals(32, PresenceTags.padded(List(17) { ByteArray(8) }).size)
        assertEquals(256, PresenceTags.padded(List(400) { ByteArray(8) }).size)
        assertNull(PresenceTags.decode(ByteArray(9)))
        assertNull(PresenceTags.decode(ByteArray(8 * 257)))
    }

    // ── Bindings ──

    @Test
    fun `a binding verifies only for its own key, its own npub, inside its lifetime`() = runTest {
        val alice = Person()
        val noise = NoiseKeyPair.generate().publicKey
        val binding = MeshBinding.sign(alice.signer, noise, now, now + 86_400)
        assertEquals(alice.npub, MeshBinding.verify(binding, noise, setOf(alice.npub), now))
        assertNull(MeshBinding.verify(binding, NoiseKeyPair.generate().publicKey, setOf(alice.npub), now), "copied into another session")
        assertNull(MeshBinding.verify(binding, noise, setOf(Person().npub), now), "not the npub the tag matched")
        assertNull(MeshBinding.verify(binding, noise, setOf(alice.npub), now + 86_400), "expired")
        val tampered = Event(binding.id, binding.pubKey, binding.createdAt, binding.kind, binding.tags, "x", binding.sig)
        assertNull(MeshBinding.verify(tampered, noise, setOf(alice.npub), now), "tampered")
    }

    @Test
    fun `npub squatting, a binding naming a victim's npub but signed by someone else fails`() = runTest {
        val victim = Person()
        val mallory = Person()
        val noise = NoiseKeyPair.generate().publicKey
        val forged = MeshBinding.sign(mallory.signer, noise, now, now + 3_600)
        val relabelled = Event(forged.id, victim.npub, forged.createdAt, forged.kind, forged.tags, forged.content, forged.sig)
        assertNull(MeshBinding.verify(relabelled, noise, setOf(victim.npub), now))
    }

    @Test
    fun `a binding that lives too long, or dates from the future, is refused`() {
        val noise = NoiseKeyPair.generate().publicKey
        assertFailsWith<IllegalArgumentException> { MeshBinding.template(noise, now, now + MeshBinding.MAX_LIFETIME_SECONDS + 1) }
        runTest {
            val alice = Person()
            val future = MeshBinding.sign(alice.signer, noise, now + 3_600, now + 7_200)
            assertNull(MeshBinding.verify(future, noise, setOf(alice.npub), now))
        }
    }

    // ── The Giza payload and Sonar's announce ──

    @Test
    fun `the Giza payload round-trips and refuses what is not its own`() {
        val event = GizaPayload.CarriedEvent("""{"id":"x"}""")
        assertEquals(event.json, assertIs<GizaPayload.CarriedEvent>(GizaPayload.decode(event.encode())).json)
        val ack = GizaPayload.StoredAck(ByteArray(32) { 7 })
        assertContentEquals(ack.eventId, assertIs<GizaPayload.StoredAck>(GizaPayload.decode(ack.encode())).eventId)
        val tags = GizaPayload.Tags(List(16) { Random(it).nextBytes(8) })
        assertEquals(16, assertIs<GizaPayload.Tags>(GizaPayload.decode(tags.encode())).tags.size)
        assertEquals(NoisePayloadType.GIZA, event.toPlaintext()[0].toInt())
        // An unknown subtype, a duplicate field, a truncated field, an oversized event.
        assertNull(GizaPayload.decode(byteArrayOf(0x01, 0, 1, 0x09)))
        assertNull(GizaPayload.decode(byteArrayOf(0x01, 0, 1, 0x01, 0x01, 0, 1, 0x01)))
        assertNull(GizaPayload.decode(byteArrayOf(0x01, 0, 5, 0x01)))
        val huge = GizaPayload.CarriedEvent("x".repeat(GizaPayload.MAX_EVENT_JSON_BYTES + 1)).encode() // fits the TLV, not the cap
        assertNull(GizaPayload.decode(huge))
    }

    @Test
    fun `Giza's 0x53 stays under the compression line, and Sonar's fuller one decodes`() {
        val npub = Random(5).nextBytes(32)
        val ours = SonarAnnounce(npub, capabilities = 0)
        assertEquals(40, ours.encode().size)
        val sonars = SonarAnnounce(npub, SonarAnnounce.MARMOT_DM or SonarAnnounce.PAYMENTS, "a@b.c", "lno1" + "q".repeat(300))
        val d = SonarAnnounce.decode(sonars.encode())
        assertContentEquals(npub, d.npub)
        assertEquals("a@b.c", d.bip353)
        assertEquals(304, d.bolt12Offer?.length)
        assertFailsWith<MeshWireException> { SonarAnnounce.decode(byteArrayOf(0x01, 0x01, 0x02)) }
        assertFailsWith<MeshWireException> { SonarAnnounce.decode(byteArrayOf(0x01, 0x01, 0x01, 0x02, 0x05, 1, 2, 3, 4, 5)) }
    }

    // ── Keys ──

    @Test
    fun `mesh keys rotate daily unless stable, and a week can be made ahead`() {
        val day = 86_400L
        val start = MeshKeyState(nickname = "peer-x")
        val (s1, k1) = MeshKeyRotation.current(start, now)
        val (s1again, k1again) = MeshKeyRotation.current(s1, now + 60)
        assertEquals(k1, k1again)
        val (s2, k2) = MeshKeyRotation.current(s1again, now + day)
        assertTrue(k1.noisePrivate != k2.noisePrivate)
        assertEquals(1, s2.keys.size, "yesterday's key should be gone")
        val ahead = MeshKeyRotation.ahead(s2, now + day)
        assertEquals(MeshKeyRotation.DAYS_AHEAD + 1, ahead.keys.size)
        assertEquals(k2, ahead.keys.first())

        val stable = MeshKeyRotation.withStable(s2, true, now + day)
        val (_, kStable) = MeshKeyRotation.current(stable, now + 30 * day)
        assertEquals(k2, kStable)
        val unstable = MeshKeyRotation.withStable(stable, false, now + 30 * day)
        assertTrue(MeshKeyRotation.current(unstable, now + 30 * day).second != k2, "turning stable off must start a fresh key")
        assertTrue(MeshKeyRotation.rotateNow(s2, now + day).keys.single() != k2)
        assertTrue(Regex("peer-[a-z2-9]{5}").matches(MeshKeyRotation.randomNickname()))
    }

    @Test
    fun `the directory tracks bindings by npub and forgets them`() {
        val d = MeshPeerDirectory()
        val p1 = mobi.giza.compose.mesh.wire.MeshId.fit(byteArrayOf(1))
        val p2 = mobi.giza.compose.mesh.wire.MeshId.fit(byteArrayOf(2))
        d.bind(BoundPeer("n", p1, now + 10))
        d.bind(BoundPeer("n", p2, now + 20))
        assertEquals(setOf(p1, p2), d.peersOf("n", now))
        assertEquals("n", d.npubOf(p2, now))
        d.expire(now + 15)
        assertEquals(setOf(p2), d.peersOf("n", now + 15))
        d.forget(p2)
        assertTrue(d.byNpub.value.isEmpty())
    }

    // ── The whole exchange ──

    private inner class Phone(val person: Person, val sim: MeshSimulator, val name: String, giza: Boolean = true) {
        val identity = MeshIdentity.generate(name, giza)
        val directory = MeshPeerDirectory()
        var contacts: List<ContactCandidate> = emptyList()
        var groupList: List<GroupCandidate> = emptyList()
        var bindingEvent: Event? = null
        val presence = MeshPresence(identity.noise.publicKey, directory, { PresenceTagger(contacts, groupList) }, { groupList }, { bindingEvent })
        val node get() = sim[name]
        fun register() = sim.node(name, identity)
        fun talksWith(other: Person) {
            contacts = contacts + ContactCandidate(other.npub, key(person, other))
        }
    }

    /** Runs the simulator, feeding every engine event through each phone's presence until nothing new happens. */
    private fun MeshSimulator.settle(phones: List<Phone>) {
        val handled = phones.associateWith { 0 }.toMutableMap()
        repeat(50) {
            run()
            var any = false
            for (p in phones) {
                val events = p.node.events
                while (handled.getValue(p) < events.size) {
                    val e = events[handled.getValue(p)]
                    handled[p] = handled.getValue(p) + 1
                    p.presence.onEvent(e, p.node.engine, nowMs, now).forEach { p.node.apply(it); any = true }
                }
            }
            if (!any) return
        }
    }

    @Test
    fun `two people who talk find each other, and learn each other's npub`() = runTest {
        val sim = MeshSimulator()
        val alice = Phone(Person(), sim, "alice").apply { register() }
        val bob = Phone(Person(), sim, "bob").apply { register() }
        alice.talksWith(bob.person); bob.talksWith(alice.person)
        alice.bindingEvent = MeshBinding.sign(alice.person.signer, alice.identity.noise.publicKey, now, now + 86_400)
        bob.bindingEvent = MeshBinding.sign(bob.person.signer, bob.identity.noise.publicKey, now, now + 86_400)
        sim.connect("alice", "bob")
        sim.settle(listOf(alice, bob))
        assertEquals(setOf(bob.node.peerId), alice.directory.peersOf(bob.person.npub, now))
        assertEquals(setOf(alice.node.peerId), bob.directory.peersOf(alice.person.npub, now))
    }

    @Test
    fun `a stranger learns no npub, and a stock phone is never sent Giza's payload`() = runTest {
        val sim = MeshSimulator()
        val alice = Phone(Person(), sim, "alice").apply { register() }
        val stranger = Phone(Person(), sim, "stranger").apply { register() }
        val stock = Phone(Person(), sim, "stock", giza = false).apply { register() }
        alice.bindingEvent = MeshBinding.sign(alice.person.signer, alice.identity.noise.publicKey, now, now + 86_400)
        stranger.bindingEvent = MeshBinding.sign(stranger.person.signer, stranger.identity.noise.publicKey, now, now + 86_400)
        sim.connect("alice", "stranger")
        sim.connect("alice", "stock")
        sim.settle(listOf(alice, stranger, stock))
        assertTrue(alice.directory.byNpub.value.isEmpty())
        assertTrue(stranger.directory.byNpub.value.isEmpty())
        // The stranger got alice's tags (a Giza peer) but never her binding.
        val toStranger = stranger.node.received<MeshEvent.PrivatePayload>().filter { it.type == NoisePayloadType.GIZA }.map { GizaPayload.decode(it.body) }
        assertTrue(toStranger.any { it is GizaPayload.Tags })
        assertTrue(toStranger.none { it is GizaPayload.Binding })
        // The unmarked phone opened a session itself, as a bitchat user's DM would, and still got
        // nothing of Giza's from alice.
        assertTrue(stock.node.received<MeshEvent.PrivatePayload>().none { it.type == NoisePayloadType.GIZA })
    }

    @Test
    fun `groupmates who are not contacts find each other through the group`() = runTest {
        val sim = MeshSimulator()
        val alice = Phone(Person(), sim, "alice").apply { register() }
        val bob = Phone(Person(), sim, "bob").apply { register() }
        val secret = Random(9).nextBytes(32)
        val members = setOf(alice.person.npub, bob.person.npub)
        alice.groupList = listOf(GroupCandidate("g", listOf(secret), members))
        bob.groupList = listOf(GroupCandidate("g", listOf(secret), members))
        alice.bindingEvent = MeshBinding.sign(alice.person.signer, alice.identity.noise.publicKey, now, now + 86_400)
        bob.bindingEvent = MeshBinding.sign(bob.person.signer, bob.identity.noise.publicKey, now, now + 86_400)
        sim.connect("alice", "bob")
        sim.settle(listOf(alice, bob))
        assertNotNull(alice.directory.peersOf(bob.person.npub, now).singleOrNull())
    }

    @Test
    fun `a matched peer who sends someone else's binding is not bound`() = runTest {
        val sim = MeshSimulator()
        val alice = Phone(Person(), sim, "alice").apply { register() }
        val bob = Phone(Person(), sim, "bob").apply { register() }
        alice.talksWith(bob.person); bob.talksWith(alice.person)
        alice.bindingEvent = MeshBinding.sign(alice.person.signer, alice.identity.noise.publicKey, now, now + 86_400)
        // Bob replays a binding made for another device's key.
        bob.bindingEvent = MeshBinding.sign(bob.person.signer, NoiseKeyPair.generate().publicKey, now, now + 86_400)
        sim.connect("alice", "bob")
        sim.settle(listOf(alice, bob))
        assertTrue(alice.directory.byNpub.value.isEmpty())
    }
}
