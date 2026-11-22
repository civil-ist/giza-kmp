package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * A confederation signing as itself, one person per device (docs/confederation.md, Phase 14): a
 * confederation formed across nine devices, then a proposal in its room, approvals, and Option A
 * signing with every signer's nonce held in memory -- ending, on every device, in the same event,
 * signed as the room's id.
 */
class ConfederationSigningJvmTest {
    private fun secret(n: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x71; it[31] = n.toByte() })
    private fun npub(key: PrivateKey): HexKey = key.publicKey().xOnly().value.toHex()

    private val groupKeys = (1..3).map { secret(it) }
    private val groups = groupKeys.map(::npub)
    private val people = listOf(11, 12, 13, 21, 22, 23, 31, 32, 33)
    private val admins = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33))

    private inner class Device(val secret: PrivateKey, val db: GizaDatabase) {
        val person = npub(secret)
        lateinit var ceremonyRoom: LocalChatRoom
        lateinit var room: LocalChatRoom
        val received = mutableSetOf<String>()
        val nsec get() = secret.value.toByteArray()
    }

    private val devices = linkedMapOf<HexKey, Device>()
    private lateinit var confederation: Confederation
    private lateinit var proposer: Device

    @BeforeTest
    fun formed() = runBlocking {
        val coordinator = npub(secret(11))
        val now = Clock.System.now().epochSeconds
        val proposal = ConfederationTestGroups.proposal(groupKeys[0], groups, coordinator, createdAt = now - 10, expiresAt = now + 1000)
        val acceptances = groupKeys.mapIndexed { i, key -> ConfederationTestGroups.acceptance(key, proposal, admins[i].map { npub(secret(it)) }) }

        people.map(::secret).forEach { key ->
            val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            (people.map { npub(secret(it)) } + groups).forEach { member ->
                val eventId = Crypto.sha256(member.encodeToByteArray()).toHex()
                db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = member, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
                db.profileDao().upsert(Profile(publicKey = member, nostrEventId = eventId, displayName = member.take(6), createdAt = Instant.fromEpochSeconds(1_790_000_000)))
            }
            devices[npub(key)] = Device(key, db)
        }
        proposer = devices.getValue(coordinator)
        (listOf(proposal) + acceptances).forEach { ConfederationManager.record(proposer.db, it) }

        // Part B, across the devices: the ceremony, every device joining.
        val ceremony = ConfederationRitualManager.open(proposer.db, proposal.id, proposer.secret)
        proposer.ceremonyRoom = proposer.db.chatRoomDao().findChatRoomById(ceremony.chatRoomId)!!
        devices.values.filter { it !== proposer }.forEach { d ->
            d.ceremonyRoom = d.db.nostrNip17Dao().createNip17ChatRoom(d.person, devices.keys.filter { it != d.person }, "Atlas")!!
        }
        pumpCeremony()
        devices.values.forEach { ConfederationRitualManager.join(it.db, ceremony.id, it.nsec) }
        pumpCeremony()
        confederation = assertNotNull(proposer.db.confederationCeremonyDao().getConfederationForProposal(proposal.id))

        // The confederation's room on every device. Its MLS state is not this test's business; a
        // room with group state is what makes signing travel as a group event.
        devices.values.forEach { d ->
            d.db.chatRoomDao().upsert(ChatRoom(id = confederation.id, userPublicKey = d.person, subject = "#Atlas", description = null, mlsGroupState = "00"))
            d.room = d.db.chatRoomDao().findChatRoomById(confederation.id)!!
        }
    }

    @AfterTest
    fun close() {
        ConfederationSigningManager.forgetSignersForTest()
        devices.values.forEach { it.db.close() }
    }

    private suspend fun pumpCeremony() {
        var moved = true
        while (moved) {
            moved = false
            for (from in devices.values) for (to in devices.values) {
                if (from === to) continue
                from.db.giftWrapPayloadDao().getByChatRoomAndKinds(from.ceremonyRoom.chatRoom.id, ConfederationRitualEvents.ALL.toList())
                    .filter { it.publicKey == from.person }.sortedBy { it.createdAt }
                    .forEach { q ->
                        if (!to.received.add(q.id)) return@forEach
                        moved = true
                        to.db.giftWrapPayloadDao().upsert(q.copy(chatRoomId = to.ceremonyRoom.chatRoom.id))
                        ConfederationRitualManager.process(to.db, to.ceremonyRoom, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), to.person, to.nsec)
                    }
            }
        }
    }

    /** Ferries the room's signing messages between devices until nothing moves; [hold] keeps some back. */
    private fun pump(hold: (MarmotInnerEvent) -> Boolean = { false }) = runBlocking {
        var moved = true
        while (moved) {
            moved = false
            for (from in devices.values) for (to in devices.values) {
                if (from === to) continue
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(confederation.id, ConfederationSigningEvents.ALL.toList())
                    .filter { it.publicKey == from.person }.sortedWith(compareBy({ it.createdAt }, { it.kind }))
                    .forEach { q ->
                        if (hold(q) || !to.received.add(q.id)) return@forEach
                        moved = true
                        to.db.marmotInnerEventDao().upsert(q)
                        ConfederationSigningManager.process(to.db, to.room, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), to.person, to.nsec)
                    }
            }
        }
    }

    private fun propose(kind: Int = MetadataEvent.KIND, content: String = """{"name":"Atlas","about":"A group of groups"}""") = runBlocking {
        ConfederationSigningManager.propose(proposer.db, proposer.room, proposer.person, kind, emptyArray(), content, proposer.nsec)
    }

    private fun approve(attemptId: String, who: List<Int>) = runBlocking {
        who.map { devices.getValue(npub(secret(it))) }.forEach { ConfederationSigningManager.approve(it.db, attemptId, it.nsec) }
    }

    private fun attempts(attemptId: String) = runBlocking { devices.values.associate { it.person to it.db.confederationCeremonyDao().getAttempt(attemptId) } }

    @Test
    fun `the confederation signs its profile, and every device holds it signed as the room`() {
        val attempt = propose()
        pump()
        approve(attempt.id, people - 11)
        pump()

        attempts(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        val signed = attempts(attempt.id).values.map { Event.fromJson(it!!.signedEventJson!!) }
        assertEquals(1, signed.map { it.sig }.toSet().size, "the same signature on every device")
        assertTrue(GroupKeyStateEvent.isSignedByRoom(signed.first(), confederation.id), "a plain nostr signature by the room's id")

        runBlocking {
            devices.values.forEach { d ->
                val rows = d.db.groupSignedEventDao().getByChatRoomIdAndKind(confederation.id, MetadataEvent.KIND)
                assertEquals("Atlas", assertNotNull(GroupNostrProfile.newestAmong(rows, confederation.id)).name())
            }
        }
    }

    @Test
    fun `enough willing admins in enough groups is all it takes`() {
        val attempt = propose(TextNoteEvent.KIND, "The first words of a group of groups")
        pump()
        // Two groups of three, two admins in each: Agora (11, 12) and Polis (21, 22). Nobody else answers.
        approve(attempt.id, listOf(12, 21, 22))
        pump()
        listOf(11, 12, 21, 22, 33).forEach { n ->
            assertEquals(ConfederationSigningStage.COMPLETE, attempts(attempt.id).getValue(npub(secret(n)))?.stage)
        }
    }

    @Test
    fun `a device that loses its nonces mid-attempt ends it for everybody`() {
        val attempt = propose()
        pump()
        approve(attempt.id, people - 11)
        pump(hold = { it.kind == ConfederationSigningEvents.NONCES })
        ConfederationSigningManager.forgetSignersForTest()   // every device restarts
        pump()
        attempts(attempt.id).values.forEach {
            assertEquals(ConfederationSigningStage.FAILED, it?.stage)
            assertTrue(it!!.failureReason!!.contains("restarted while signing"), it.failureReason)
        }
    }

    @Test
    fun `when too many decline, the proposer says so and it ends`() {
        val attempt = propose()
        pump()
        runBlocking {
            listOf(21, 22, 31, 32).map { devices.getValue(npub(secret(it))) }.forEach { ConfederationSigningManager.decline(it.db, attempt.id) }
        }
        pump()
        val ended = attempts(attempt.id).getValue(proposer.person)
        assertEquals(ConfederationSigningStage.FAILED, ended?.stage)
        assertTrue(ended!!.failureReason!!.startsWith("Not enough admins"), ended.failureReason)
    }

    @Test
    fun `a confederation signs only its profile and its posts`() {
        assertFailsWith<IllegalArgumentException> { propose(kind = 30023, content = "long form") }
        assertFailsWith<IllegalArgumentException> { propose(kind = TextNoteEvent.KIND, content = "  ") }
    }

    // ---- Phase 15: the charter ------------------------------------------------------------

    @Test
    fun `a charter naming exactly its groups is signed, filed and owed to relays`() {
        val polisMember = devices.getValue(npub(secret(22)))
        runBlocking {
            polisMember.db.chatRoomDao().upsert(ChatRoom(id = groups[1], userPublicKey = polisMember.person, subject = "#Polis", description = null, mlsGroupState = "00"))
        }
        val (kind, tags, content) = runBlocking { assertNotNull(ConfederationSigningManager.charterTemplate(proposer.db, confederation.id)) }
        val attempt = runBlocking { ConfederationSigningManager.propose(proposer.db, proposer.room, proposer.person, kind, tags, content, proposer.nsec) }
        pump()
        approve(attempt.id, people - 11)
        pump()

        attempts(attempt.id).values.forEach { assertEquals(ConfederationSigningStage.COMPLETE, it?.stage, it?.failureReason) }
        val signed = Event.fromJson(attempts(attempt.id).getValue(proposer.person)!!.signedEventJson!!)
        runBlocking {
            val owed = proposer.db.confederationDao().observeUnpublished().first()
            assertEquals(listOf(signed.id), owed.map { it.id }, "the proposer's device owes it to relays")
            assertEquals(groups.toSet(), proposer.db.confederationDao().getEvent(signed.id)?.let { listOf(it) }?.let {
                ConfederationCharterEvent.parse(it.single().toEvent())?.groups?.toSet()
            })
            assertTrue(
                polisMember.db.chatMessageDao().getChatMessagesByChatRoomId(groups[1])
                    .any { it.chatMessage.content.contains("signed its charter") },
                "Polis's room hears of it",
            )
        }
    }

    @Test
    fun `a charter that leaves out a group is refused`() {
        val wrong = ConfederationCharterEvent.assembleTags(confederation.name, groups.take(2))
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(proposer.db, proposer.room, proposer.person, ConfederationCharterEvent.KIND, wrong, "x", proposer.nsec)
            }
        }
    }
}
