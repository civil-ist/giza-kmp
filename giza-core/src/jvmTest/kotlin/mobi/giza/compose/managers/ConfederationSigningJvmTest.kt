package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlin.test.assertFalse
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
import mobi.giza.compose.database.model.ConfederationSigningHeard
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.inbox.InboxWrap
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A confederation signing as itself, one person per device (docs/confederation.md, Phase 14): a
 * confederation formed across nine devices, then something its groups endorsed -- vouched for, each
 * by its quorum (docs/confederation-proposals.md) -- and Option A signing with every signer's nonce
 * held in memory, nobody asked, ending on every device in the same event, signed as its id.
 */
class ConfederationSigningJvmTest {
    private fun secret(n: Int) = PrivateKey(ByteArray(32).also { it[0] = 0x71; it[31] = n.toByte() })
    private fun npub(key: PrivateKey): HexKey = key.publicKey().xOnly().value.toHex()

    private val people = listOf(11, 12, 13, 21, 22, 23, 31, 32, 33)
    private val admins = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33))
    private val network = ConfederationPeople(admins, tag = 0x71)
    private val groups get() = network.groups

    private inner class Device(val ceremonyDevice: ConfederationPeople.Device) {
        val secret get() = ceremonyDevice.secret
        val db get() = ceremonyDevice.db
        val person get() = ceremonyDevice.person
        val received = mutableSetOf<String>()
        val nsec get() = secret.value.toByteArray()
    }

    private val devices = linkedMapOf<HexKey, Device>()
    private lateinit var confederation: Confederation
    private lateinit var proposer: Device

    @BeforeTest
    fun formed() = runBlocking {
        // Part B, across the devices: every admin holding every statement, and every one of them joining.
        network.restoreFormed(formedSnapshot)
        network.devices.values.forEach { devices[it.person] = Device(it) }
        proposer = devices.getValue(npub(secret(11)))
        confederation = formedSnapshot.confederations.getValue(proposer.person)
    }

    @AfterTest
    fun close() {
        ConfederationSigningManager.lockedForTest = null
        ConfederationSigningManager.clock = { Clock.System.now() }
        ConfederationSigningManager.forgetSignersForTest()
        network.close()
    }

    /** The signed events an envelope carries. */
    private fun carriedIn(content: String) = ConfederationSigningEvents.decodeCarried(content).orEmpty()

    /** The signed events a wrap to one of the groups' inboxes carries, opened with the fixture's inbox secrets. */
    private fun carriedIn(wrap: Event): List<Event> {
        val secrets = network.inboxSecrets.map { it.value.toByteArray() }
        val (index, seal) = InboxWrap.open(wrap, secrets) ?: return emptyList()
        val rumor = InboxSeal.open(seal, secrets[index])?.rumor ?: return emptyList()
        return if (rumor.kind == ConfederationSigningEvents.CARRIED) carriedIn(rumor.content) else emptyList()
    }

    /**
     * Until nothing moves: each group's room between its members' devices, every admin's turn at
     * carrying at [at], and every wrap owed to an inbox to every device. [hold] keeps back an envelope
     * or a wrap carrying any event it names; [away] devices neither send nor receive.
     */
    private fun pump(at: Instant? = null, away: Set<Device> = emptySet(), hold: ((Event) -> Boolean)? = null) = runBlocking {
        network.pumpGroups(at, away.map { it.ceremonyDevice }.toSet(), hold)
    }

    /**
     * Agora proposes that the confederation sign an event of [kind], the groups in [vouching] vouch
     * for it -- their vouchers held on every device, as their inboxes and rooms would carry them --
     * and [by] starts the signing on their word, as the follow-through would.
     */
    private fun propose(
        kind: Int = TextNoteEvent.KIND,
        content: String = "The first words of a group of groups",
        tags: Array<Array<String>> = emptyArray(),
        vouching: List<Int> = listOf(0, 1, 2),
        by: Device = proposer,
    ) = runBlocking {
        val change = endorsedChange(content, endorsers = vouching.filter { it != 0 }, kind = kind, tags = tags)
        val vouchers = vouching.map { voucher(change, it) }
        devices.values.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
        ConfederationSigningManager.propose(by.db, confederation.id, by.person, kind, tags, content, by.nsec, change.event.createdAt, vouchers)
    }

    private fun attempts(attemptId: String) = runBlocking { devices.values.associate { it.person to it.db.confederationCeremonyDao().getAttempt(attemptId) } }

    @Test
    fun `the confederation signs a post its groups endorsed, and every device holds it signed as itself`() {
        val attempt = propose()
        pump()

        attempts(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        val signed = attempts(attempt.id).values.map { Event.fromJson(it!!.signedEventJson!!) }
        assertEquals(1, signed.map { it.sig }.toSet().size, "the same signature on every device")
        assertTrue(GroupKeyStateEvent.isSignedByRoom(signed.first(), confederation.id), "a plain nostr signature by the room's id")

        runBlocking {
            devices.values.forEach { d ->
                assertEquals(TextNoteEvent.KIND, d.db.confederationDao().getEvent(signed.first().id)?.kind, "filed as the confederation's post")
            }
        }
    }

    // ---- docs/confederation-profile.md, Phase 5, and docs/confederation-proposals.md: on its groups' word ----

    @Test
    fun `anything asked for without its groups' vouchers is refused, whatever its kind`() {
        listOf(MetadataEvent.KIND to """{"name":"Atlas"}""", TextNoteEvent.KIND to "Straight to the signers").forEach { (kind, content) ->
            val failure = assertFailsWith<IllegalArgumentException> {
                runBlocking { ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, kind, emptyArray(), content, proposer.nsec, vouchers = emptyList()) }
            }
            assertEquals(ConfederationSigningManager.THROUGH_GROUPS, failure.message)
        }
    }

    @Test
    fun `one group's voucher is not enough for a post`() {
        val failure = assertFailsWith<IllegalArgumentException> { propose(vouching = listOf(0)) }
        assertEquals(ConfederationSigningManager.THROUGH_GROUPS, failure.message)
    }

    private val now get() = Clock.System.now().epochSeconds

    /** Agora proposes an event -- a profile unless [kind] says otherwise -- and [endorsers] endorse it, every device holding all of it, as their inboxes would. */
    private fun endorsedChange(
        content: String = """{"name":"Atlas","about":"A group of groups"}""",
        endorsers: List<Int> = listOf(1),
        kind: Int = MetadataEvent.KIND,
        tags: Array<Array<String>> = emptyArray(),
    ): ConfederationChangeStatements.Change = runBlocking {
        val rumor = ConfederationChangeStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, tags, content, now - 5, now + 1000, kind,
        )
        val change = ConfederationChangeStatements.parseChange(rumor)!!
        val answers = endorsers.map { i -> network.groupKeys[i] to ConfederationChangeStatements.endorsement(groups[i], change, now - 4) }
        devices.values.forEach { d ->
            ConfederationProfileManager.recordStatement(d.db, rumor, ConfederationStatementFixture.seal(network.groupKeys[0], rumor), null)
            answers.forEach { (key, answer) -> ConfederationProfileManager.recordStatement(d.db, answer, ConfederationStatementFixture.seal(key, answer), null) }
        }
        change
    }

    /** [group]'s voucher for [change], as its quorum signs it. */
    private fun voucher(change: ConfederationChangeStatements.Change, group: Int): Event {
        val template = ConfederationChangeStatements.voucherTemplate(change, now - 3)
        val key = network.groupKeys[group]
        val id = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(groups[group], template.createdAt, template.kind, template.tags, template.content)
        return Event(id, groups[group], template.createdAt, template.kind, template.tags, template.content,
            com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(id.hexToByteArray(), key.value.toByteArray()).toHex())
    }

    /** [group]'s voucher for [change], posted into the room by its role holder [poster]. */
    private fun vouch(change: ConfederationChangeStatements.Change, group: Int, poster: Int) = runBlocking {
        val voucher = voucher(change, group)
        val device = devices.getValue(npub(secret(poster)))
        ConfederationProfileManager.recordVoucher(device.db, voucher)
        ConfederationSigningManager.postVoucher(device.db, device.person, voucher)
    }

    /** The role holders in the follow-through's order: the roster's people, sorted. */
    private val order get() = devices.values.sortedBy { it.person }

    private fun sweep(at: Instant = Clock.System.now(), who: List<Device> = order) = runBlocking {
        who.flatMap { ConfederationChangeFollowThrough.sweep(it.db, it.person, it.nsec, at) }
    }

    private fun profileAttempts(change: ConfederationChangeStatements.Change) = runBlocking {
        devices.values.associate { d ->
            d.person to d.db.confederationCeremonyDao().getAttempts(confederation.id, d.person)
                .filter { Event.fromJson(it.eventJson).id == change.eventId }
        }
    }

    @Test
    fun `replaying a signed voucher writes no second envelope or carry`() = runBlocking {
        val change = endorsedChange()
        val voucher = voucher(change, group = 0)
        val device = devices.getValue(npub(secret(11)))
        ConfederationSigningManager.postVoucher(device.db, device.person, voucher)
        val envelopesBefore = device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(groups[0], listOf(ConfederationSigningEvents.CARRIED))
            .filter { carriedIn(it.content).any { event -> event.id == voucher.id } }
        val carriesBefore = device.db.confederationCeremonyDao().getCarries(groups[0])
        assertEquals(1, envelopesBefore.size)

        repeat(2) { ConfederationSigningManager.postVoucher(device.db, device.person, voucher) }

        val envelopesAfter = device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(groups[0], listOf(ConfederationSigningEvents.CARRIED))
            .filter { carriedIn(it.content).any { event -> event.id == voucher.id } }
        assertEquals(envelopesBefore.map { it.id }, envelopesAfter.map { it.id })
        assertEquals(carriesBefore, device.db.confederationCeremonyDao().getCarries(groups[0]))
    }

    @Test
    fun `two groups' vouchers, and the profile is signed with nobody asked`() {
        val change = endorsedChange()
        vouch(change, group = 0, poster = 11)
        vouch(change, group = 1, poster = 21)
        pump()

        val started = sweep()
        assertEquals(1, started.size, "the first in the order starts it, and only they do")
        pump()

        profileAttempts(change).forEach { (person, list) ->
            val attempt = list.single()
            assertEquals(ConfederationSigningStage.COMPLETE, attempt.stage, "${person.take(6)}: ${attempt.failureReason}")
            assertTrue(attempt.approvedAt != null || attempt.declinedAt != null, "nobody is asked: each device answered for its seats")
        }
        runBlocking {
            // Ekklesia did not vouch, so its admins' seats said no.
            listOf(31, 32, 33).forEach { n ->
                val said = devices.getValue(npub(secret(n))).db.confederationCeremonyDao()
                    .getSigningMessage(profileAttempts(change).values.first().single().id, npub(secret(n)), ConfederationSigningEvents.AVAILABILITY)
                assertEquals(mapOf(groups[2] to ConfederationSigningEvents.NO), ConfederationRitualEvents.decodeByGroup(said!!.payload))
            }
            devices.values.forEach { d ->
                assertEquals(ConfederationChangeState.PUBLISHED, ConfederationProfileManager.status(d.db, change.id)?.state, "on ${d.person.take(6)}")
                assertEquals("Atlas", ConfederationProfileManager.profiles(d.db, confederation.id).newestProfile?.name())
            }
            assertEquals(1, started.single().let { a -> devices.values.first { it.person == a.userPublicKey } }.db.confederationDao().observeUnpublished().first()
                .count { it.kind == MetadataEvent.KIND }, "the device that started it owes it to relays")
        }
    }

    @Test
    fun `with only one group's voucher there is nothing to start`() {
        val change = endorsedChange(endorsers = emptyList())
        vouch(change, group = 0, poster = 11)
        pump()
        assertEquals(emptyList(), sweep(Clock.System.now() + 1.hours))
    }

    @Test
    fun `with the first in the order away, the second starts it ten minutes later`() {
        val change = endorsedChange()
        vouch(change, group = 0, poster = 11)
        vouch(change, group = 1, poster = 21)
        pump()
        val rest = order.drop(1)
        assertEquals(emptyList(), sweep(Clock.System.now() + 5.minutes, rest), "not yet")
        val started = sweep(Clock.System.now() + 11.minutes, rest)
        assertEquals(listOf(order[1].person), started.map { it.userPublicKey })
    }

    @Test
    fun `attempt ids are fresh and bound to their confederation`() {
        val entropy = ByteArray(32) { it.toByte() }
        val first = ConfederationSigningManager.newAttemptId(confederation.id, entropy)
        val other = ConfederationSigningManager.newAttemptId("e".repeat(64), entropy)
        assertEquals(64, first.length)
        assertTrue(first != other)
        assertTrue(first != ConfederationSigningManager.newAttemptId(confederation.id))
    }

    @Test
    fun `a stalled selection expires but a recent one does not`() = runBlocking {
        val attempt = propose()
        val actor = ConfederationActor.local(proposer.nsec)
        val expiresAt = attempt.updatedAt + 11.minutes
        assertFalse(ConfederationSigningManager.expireIfStalled(proposer.db, attempt, actor, attempt.updatedAt + 5.minutes))
        assertTrue(ConfederationSigningManager.expireIfStalled(proposer.db, attempt, actor, expiresAt))
        val failed = proposer.db.confederationCeremonyDao().getAttempt(confederation.id, attempt.id)!!
        assertEquals(ConfederationSigningStage.FAILED, failed.stage)
        assertTrue(failed.failureReason!!.contains("selection"))
        assertEquals(expiresAt, failed.updatedAt)
        assertFalse(ConfederationSigningManager.expireIfStalled(proposer.db, failed, actor, failed.updatedAt + 20.minutes))
    }

    @Test
    fun `an attempt lost to a restart is started again after the backoff, with fresh nonces`() {
        val change = endorsedChange()
        vouch(change, group = 0, poster = 11)
        vouch(change, group = 1, poster = 21)
        pump()
        val first = sweep().single()
        pump(hold = { it.kind == ConfederationSigningEvents.NONCES })
        val nonceDevice = runBlocking {
            devices.values.first { device ->
                device.db.confederationCeremonyDao().getSigningMessages(first.id).any { it.kind == ConfederationSigningEvents.NONCES }
            }
        }
        val firstNonces = runBlocking {
            nonceDevice.db.confederationCeremonyDao().getSigningMessages(first.id)
                .filter { it.kind == ConfederationSigningEvents.NONCES }.map { it.payload }.toSet()
        }
        assertTrue(firstNonces.isNotEmpty())
        ConfederationSigningManager.forgetSignersForTest()
        pump()
        profileAttempts(change).values.forEach { assertEquals(ConfederationSigningStage.FAILED, it.single().stage) }

        assertEquals(emptyList(), sweep(Clock.System.now() + 5.minutes), "the backoff first")
        val second = sweep(Clock.System.now() + 11.minutes).single()
        pump()
        val secondNonces = runBlocking {
            nonceDevice.db.confederationCeremonyDao().getSigningMessages(second.id)
                .filter { it.kind == ConfederationSigningEvents.NONCES }.map { it.payload }.toSet()
        }
        assertTrue(secondNonces.isNotEmpty())
        assertTrue(firstNonces.intersect(secondNonces).isEmpty())
        profileAttempts(change).forEach { (person, list) ->
            assertEquals(ConfederationSigningStage.COMPLETE, list.last().stage, "${person.take(6)}: ${list.last().failureReason}")
        }
    }

    @Test
    fun `two attempts over one change end in the one whose id sorts first`() {
        val change = endorsedChange()
        vouch(change, group = 0, poster = 11)
        vouch(change, group = 1, poster = 21)
        pump()
        val vouchers = runBlocking { ConfederationSigningManager.vouchersFor(proposer.db, ConfederationSigningManager.held(proposer.db, confederation.id)!!, change) }
        val a = order[0]
        val b = order[1]
        val attempts = listOf(a, b).map { d ->
            runBlocking {
                ConfederationSigningManager.propose(d.db, confederation.id, d.person, 0, change.event.tags, change.event.content, d.nsec, change.event.createdAt, vouchers)
            }
        }
        pump()
        val keep = attempts.minBy { it.id }.id
        profileAttempts(change).forEach { (person, list) ->
            list.forEach { attempt ->
                if (attempt.id == keep) {
                    assertEquals(ConfederationSigningStage.COMPLETE, attempt.stage, "${person.take(6)}: ${attempt.failureReason}")
                } else {
                    assertEquals(ConfederationSigningStage.FAILED, attempt.stage)
                }
            }
        }
    }

    @Test
    fun `two groups' vouchers sign a post, and the third group's seats say no`() {
        val attempt = propose(vouching = listOf(0, 1))
        pump()
        attempts(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        runBlocking {
            listOf(31, 32, 33).forEach { n ->
                val said = proposer.db.confederationCeremonyDao().getSigningMessage(attempt.id, npub(secret(n)), ConfederationSigningEvents.AVAILABILITY)
                assertEquals(mapOf(groups[2] to ConfederationSigningEvents.NO), ConfederationRitualEvents.decodeByGroup(said!!.payload))
            }
        }
    }

    @Test
    fun `a device that loses its nonces mid-attempt ends it for everybody`() {
        val attempt = propose()
        pump(hold = { it.kind == ConfederationSigningEvents.NONCES })
        ConfederationSigningManager.forgetSignersForTest()   // every device restarts
        pump()
        attempts(attempt.id).values.forEach {
            assertEquals(ConfederationSigningStage.FAILED, it?.stage)
            assertTrue(it!!.failureReason!!.contains("restarted while signing"), it.failureReason)
        }
    }

    // ---- docs/confederation-room-removal.md, Phase 2: every message signed by its author ----------

    /** A yes for [n]'s seats in [attemptId], signed by [signer], in an envelope as [n]'s device would send it. */
    private fun envelope(attemptId: String, n: Int, signer: PrivateKey = secret(n), change: (Event) -> Event = { it }): Event = runBlocking {
        val held = assertNotNull(ConfederationSigningManager.held(proposer.db, confederation.id))
        val person = npub(secret(n))
        val tags = arrayOf(ConfederationSigningEvents.sessionTag(attemptId), ConfederationSigningEvents.confederationTag(confederation.id))
        val content = ConfederationRitualEvents.encodeByGroup(held.plan.seatsOf(person).associate { it.group to ConfederationSigningEvents.YES })
        val signed = change(
            com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync(com.vitorpamplona.quartz.nip01Core.crypto.KeyPair(signer.value.toByteArray()))
                .sign<Event>(now, ConfederationSigningEvents.AVAILABILITY, tags, content)
        )
        val outer = arrayOf(ConfederationSigningEvents.confederationTag(confederation.id))
        val carried = ConfederationSigningEvents.encodeCarried(listOf(signed))
        Event(com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(person, now, ConfederationSigningEvents.CARRIED, outer, carried), person, now, ConfederationSigningEvents.CARRIED, outer, carried, "")
    }

    private fun said(attemptId: String, by: Int, on: Device) = runBlocking {
        on.db.confederationCeremonyDao().getSigningMessage(attemptId, npub(secret(by)), ConfederationSigningEvents.AVAILABILITY)
    }

    /** Polis's 21, never online: whatever answer of theirs a test hands over is the only one. */
    private val quiet get() = devices.getValue(npub(secret(21)))

    /** The proposer's session held back: the attempt stays running, so an answer is still filed when it comes. */
    private val running: (Event) -> Boolean = { it.kind == ConfederationSigningEvents.SESSION }

    @Test
    fun `a message changed after it was signed is dropped by whoever receives it`() {
        val attempt = propose()
        pump(away = setOf(quiet), hold = running)
        val receiver = devices.getValue(npub(secret(31)))
        val changed = envelope(attempt.id, 21) { Event(it.id, it.pubKey, it.createdAt, it.kind, it.tags, it.content.replace("yes", "no"), it.sig) }
        runBlocking { ConfederationSigningManager.process(receiver.db, receiver.db.chatRoomDao().findChatRoomById(groups[2])!!, changed, receiver.person, receiver.nsec) }
        assertEquals(null, said(attempt.id, 21, receiver), "the changed answer was not filed")

        runBlocking { ConfederationSigningManager.process(receiver.db, receiver.db.chatRoomDao().findChatRoomById(groups[2])!!, envelope(attempt.id, 21), receiver.person, receiver.nsec) }
        assertNotNull(said(attempt.id, 21, receiver), "the same answer, as signed, is")
    }

    @Test
    fun `a message signed by someone who holds no seat is dropped, and so is one signed for someone else`() {
        val attempt = propose()
        pump(away = setOf(quiet), hold = running)
        val receiver = devices.getValue(npub(secret(31)))
        val outsider = PrivateKey(ByteArray(32).also { it[0] = 0x72; it[31] = 9 })
        runBlocking {
            ConfederationSigningManager.process(receiver.db, receiver.db.chatRoomDao().findChatRoomById(groups[2])!!, envelope(attempt.id, 21, signer = outsider), receiver.person, receiver.nsec)
        }
        assertEquals(null, said(attempt.id, 21, receiver), "an outsider cannot answer for Polis's seat")
        assertTrue(runBlocking { receiver.db.confederationCeremonyDao().getSigningMessages(attempt.id) }.none { it.senderPublicKey == npub(outsider) })
    }

    // ---- docs/confederation-room-removal.md, Phase 3: each group's room carries its role holders ----

    /** What [d]'s owner has written into [group]'s room for the confederation, out of its envelopes. */
    private fun writtenInto(d: Device, group: HexKey) = runBlocking {
        d.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationSigningEvents.CARRIED))
            .filter { it.publicKey == d.person }
            .flatMap { ConfederationSigningEvents.decodeCarried(it.content).orEmpty() }
    }

    @Test
    fun `every role holder's messages are also in their own group's room`() {
        val attempt = propose()
        pump()
        attempts(attempt.id).values.forEach { assertEquals(ConfederationSigningStage.COMPLETE, it?.stage, it?.failureReason) }
        devices.values.forEach { d ->
            val seatGroups = runBlocking { ConfederationSigningManager.held(d.db, confederation.id)!!.plan.seatsOf(d.person).map { it.group }.distinct() }
            seatGroups.forEach { group ->
                val kinds = writtenInto(d, group).filter { it.pubKey == d.person }.map { it.kind }.toSet()
                assertTrue(ConfederationSigningEvents.AVAILABILITY in kinds, "${d.person.take(6)} answered in ${group.take(6)}'s room: $kinds")
            }
            (groups - seatGroups.toSet()).forEach { other -> assertEquals(emptyList(), writtenInto(d, other), "nothing in a room of a group ${d.person.take(6)} has no seat in") }
        }
    }

    @Test
    fun `a member of a group who holds no seat answers nothing`() = runBlocking<Unit> {
        val attempt = propose()
        pump()
        // A member of Polis who was never one of its admins: Polis's room, and no record of the confederation.
        val member = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        try {
            val key = PrivateKey(ByteArray(32).also { it[0] = 0x73; it[31] = 1 })
            val person = npub(key)
            member.nostrEventDao().upsert(NostrEvent(id = "9".repeat(64), pubKey = person, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            member.profileDao().upsert(Profile(publicKey = person, nostrEventId = "9".repeat(64), displayName = "member", createdAt = Instant.fromEpochSeconds(1_790_000_000)))
            member.chatRoomDao().upsert(ChatRoom(id = groups[1], userPublicKey = person, subject = "Polis", description = null, mlsGroupState = "00"))
            val room = member.chatRoomDao().findChatRoomById(groups[1])!!
            val polisAdmin = devices.getValue(npub(secret(21)))
            polisAdmin.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[1], listOf(ConfederationSigningEvents.CARRIED)).forEach { q ->
                ConfederationSigningManager.process(member, room, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), person, key.value.toByteArray())
            }
            assertEquals(null, member.confederationCeremonyDao().getAttempt(attempt.id), "no record, no seat, no attempt")
            assertEquals(emptyList(), member.marmotInnerEventDao().getByChatRoomAndKinds(groups[1], listOf(ConfederationSigningEvents.CARRIED)))
        } finally {
            member.close()
        }
    }

    // ---- docs/confederation-room-removal.md, Phase 4: the bridge, and no room ---------------------

    /** The groups' admins who carried something out of [group]'s room to the inboxes. */
    /**
     * Who carried this group's signing out: the devices owing a wrap under its room that holds a signing
     * envelope. The key ceremony that formed the confederation was carried the same way
     * (docs/confederation-dkg-inboxes.md), and is not counted.
     */
    private fun carriersOutOf(group: HexKey) = runBlocking {
        devices.values.filter { d ->
            d.db.groupInboxDao().getPublicationsForRoom(group).any { owed -> carriedIn(Event.fromJson(owed.eventJson)).isNotEmpty() }
        }.map { it.person }
    }

    private fun stagesOf(attemptId: String, who: Collection<Device> = devices.values) = runBlocking {
        who.associate { it.person.take(6) to it.db.confederationCeremonyDao().getAttempt(attemptId)?.let { a -> a.stage to a.failureReason } }
    }

    @Test
    fun `no device holds a room of the confederation's, and the post is still signed everywhere`() {
        val attempt = propose()
        pump()
        attempts(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        devices.values.forEach { d -> assertEquals(null, runBlocking { d.db.chatRoomDao().findChatRoomById(confederation.id) }) }
    }

    @Test
    fun `each group's messages cross once, carried by its first admin`() {
        val attempt = propose()
        pump()
        attempts(attempt.id).values.forEach { assertEquals(ConfederationSigningStage.COMPLETE, it?.stage, it?.failureReason) }
        admins.forEachIndexed { i, members ->
            val first = members.map { npub(secret(it)) }.min()
            assertEquals(listOf(first), carriersOutOf(groups[i]), "only ${network.names[i]}'s first admin carried")
        }
    }

    @Test
    fun `with a group's first admin away, the next one carries twenty seconds later`() {
        val agoraFirst = devices.getValue(admins[0].map { npub(secret(it)) }.min())
        val proposerHere = if (agoraFirst === proposer) devices.getValue(npub(secret(21))) else proposer
        val attempt = propose(content = "Said while one admin is away", by = proposerHere)
        pump(away = setOf(agoraFirst))
        // Two groups are enough to sign, so the post is signed; but Agora's answers have not left Agora.
        val agoraRest = admins[0].map { devices.getValue(npub(secret(it))) }.filter { it !== agoraFirst }
        val polisAdmin = devices.getValue(npub(secret(21)))
        // Heard, not recorded: once Polis holds the signature, an answer arriving late is kept and not acted on.
        fun heardFromAgora() = agoraRest.map { holder ->
            runBlocking { polisAdmin.db.confederationCeremonyDao().getHeardForSession(attempt.id) }
                .firstOrNull { it.pubKey == holder.person && it.kind == ConfederationSigningEvents.AVAILABILITY }
        }
        assertEquals(listOf(null, null), heardFromAgora(), "nothing of Agora's has crossed yet")
        assertEquals(emptyList(), carriersOutOf(groups[0]))

        pump(at = Clock.System.now() + 25.seconds, away = setOf(agoraFirst))
        assertTrue(heardFromAgora().all { it != null }, "Agora's answers reached Polis once the next admin's turn came")
        stagesOf(attempt.id, devices.values.filter { it !== agoraFirst }).forEach { (who, said) -> assertEquals(ConfederationSigningStage.COMPLETE, said?.first, "$who: ${said?.second}") }
        assertEquals(1, carriersOutOf(groups[0]).size, "the next admin carried, and only they did")
    }

    @Test
    fun `a founder Agora has demoted keeps signing for their seat, through Agora's room`() {
        network.demoted[0] = setOf(13)
        runBlocking { network.withGroupRooms() }
        val demoted = devices.getValue(npub(secret(13)))
        assertTrue(runBlocking { demoted.db.inboxKeyDao().getKeys(groups[0], demoted.person) }.none { it.secretKey != null }, "no inbox key for a demoted founder")

        // Agora's yes is 11's and 13's: 12 is away, so 13's seat is chosen.
        val away = devices.getValue(npub(secret(12)))
        val attempt = propose()
        pump(away = setOf(away))
        stagesOf(attempt.id, devices.values.filter { it !== away }).forEach { (who, said) -> assertEquals(ConfederationSigningStage.COMPLETE, said?.first, "$who: ${said?.second}") }
        val session = runBlocking { proposer.db.confederationCeremonyDao().getSigningMessage(attempt.id, proposer.person, ConfederationSigningEvents.SESSION) }
        assertNotNull(runBlocking { proposer.db.confederationCeremonyDao().getSigningMessage(attempt.id, demoted.person, ConfederationSigningEvents.PARTIALS) }, "13's partial reached the proposer: ${session?.payload}")
    }

    @Test
    fun `a founder Agora has removed hears nothing, and the others sign without them`() {
        network.removed[0] = setOf(13)
        runBlocking { network.withGroupRooms() }
        val removed = devices.getValue(npub(secret(13)))
        val attempt = propose()
        pump()
        assertEquals(null, runBlocking { removed.db.confederationCeremonyDao().getAttempt(attempt.id) }, "out of Agora's room, out of the confederation's signing")
        stagesOf(attempt.id, devices.values.filter { it !== removed }).forEach { (who, said) -> assertEquals(ConfederationSigningStage.COMPLETE, said?.first, "$who: ${said?.second}") }
    }

    @Test
    fun `a confederation signs only its profile, its posts and its charter`() {
        assertFailsWith<IllegalArgumentException> { propose(kind = 30023, content = "long form") }
        assertFailsWith<IllegalArgumentException> { propose(kind = TextNoteEvent.KIND, content = "  ") }
    }

    // ---- docs/confederation-profile.md, Phase 7: rooms that say what they are ------------------

    // ---- docs/confederation-room-removal.md, Phase 6: the confederation's screen takes over ----------

    @Test
    fun `a post is asked of nobody, and each role holder's room says whose word it is signed on`() = runBlocking<Unit> {
        val attempt = propose()
        pump()
        devices.values.forEach { d ->
            val group = groups[admins.indexOfFirst { members -> members.any { npub(secret(it)) == d.person } }]
            val lines = d.db.chatMessageDao().getChatMessagesByChatRoomId(group).map { it.chatMessage }
            assertTrue(lines.none { it.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED }, "${d.person.take(6)} was not asked")
            val signing = lines.single { it.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED && it.frostSigningSessionId == attempt.id }
            assertTrue(signing.content.startsWith("Signing a post, endorsed by"), signing.content)
            assertTrue(!signing.isUserMessage)
        }
    }

    @Test
    fun `a signed post is owed to relays by every device that signed it`() = runBlocking<Unit> {
        val attempt = propose()
        pump()
        val signed = Event.fromJson(attempts(attempt.id).getValue(proposer.person)!!.signedEventJson!!)
        devices.values.forEach { d ->
            assertTrue(d.db.confederationDao().observeUnpublished().first().any { it.id == signed.id }, "${d.person.take(6)} owes it")
        }
    }

    // ---- Phase 15: the charter ------------------------------------------------------------

    @Test
    fun `a charter naming exactly its groups is signed, filed and owed to relays`() {
        val polisMember = devices.getValue(npub(secret(22)))
        runBlocking {
            polisMember.db.chatRoomDao().upsert(ChatRoom(id = groups[1], userPublicKey = polisMember.person, subject = "Polis", description = null, mlsGroupState = "00"))
        }
        val (tags, content) = runBlocking { assertNotNull(ConfederationProfileManager.charterTemplate(proposer.db, confederation.id)) }
        val attempt = propose(kind = ConfederationCharterEvent.KIND, content = content, tags = tags)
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
                ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, ConfederationCharterEvent.KIND, wrong, "x", proposer.nsec, vouchers = emptyList())
            }
        }
    }

    // ---- one round, by both ways at once -------------------------------------------------------

    /**
     * The same envelope reaching one admin through the group's room and through its inbox at the
     * same moment. The room's way files it from inside `NostrDao.storeNostrEvent`'s transaction,
     * which holds the database's one writer; the inbox's way holds nothing. When the inbox's way
     * took the signing lock first and then waited for the writer, while the room's way held the
     * writer and waited for the lock, neither moved again, and neither did any other write on the
     * device: chats and group details stopped loading on every phone in the signing.
     *
     * The inbox's way is held just past the lock until the room's way holds the writer, which is
     * the moment that deadlocked, or until two seconds have passed: with the writer taken first, as
     * now, the room's way cannot get it while the inbox's way holds the lock, and waits its turn.
     */
    @Test
    fun `a round heard in the room and through the inbox at once is filed by both, and blocks nothing`() {
        val attempt = propose()
        val admin = devices.getValue(npub(secret(12)))
        val envelope = runBlocking {
            proposer.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[0], listOf(ConfederationSigningEvents.CARRIED))
                .filter { it.publicKey == proposer.person }
                .first { q -> carriedIn(q.content).any { it.kind == ConfederationSigningEvents.PROPOSAL } }
                .let { q -> Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, "") }
        }
        val room = runBlocking { assertNotNull(admin.db.chatRoomDao().findChatRoomById(groups[0])) }

        val inboxHasLock = CompletableDeferred<Unit>()
        val roomHasWriter = CompletableDeferred<Unit>()
        ConfederationSigningManager.lockedForTest = {
            if (currentCoroutineContext()[CoroutineName]?.name == INBOX_WAY) {
                inboxHasLock.complete(Unit)
                withTimeoutOrNull(2.seconds) { roomHasWriter.await() }
            }
        }

        // Not runBlocking's children: two deadlocked ways never finish, even cancelled, and the test
        // has to fail rather than wait on them for ever.
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val inboxWay = scope.async(CoroutineName(INBOX_WAY)) {
                ConfederationSigningManager.receiveFromInbox(admin.db, groups[0], envelope, admin.person, admin.nsec)
            }
            val roomWay = scope.async {
                inboxHasLock.await()
                admin.db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        roomHasWriter.complete(Unit)
                        ConfederationSigningManager.process(admin.db, room, envelope, admin.person, admin.nsec)
                    }
                }
            }
            val finished = runBlocking { withTimeoutOrNull(30.seconds) { roomWay.await(); inboxWay.await(); true } }
            assertNotNull(finished, "the room's way and the inbox's way are deadlocked on the writer and the signing lock")
        } finally {
            scope.cancel()
        }

        runBlocking {

            val accepted = assertNotNull(admin.db.confederationCeremonyDao().getAttempt(attempt.id), "the proposal is accepted on the admin's device")
            assertTrue(accepted.isRunning, accepted.failureReason)
        }
    }

    // ---- M4: withdrawn, expired, and cross-change voucher reuse guards ---------------------------

    @Test
    fun `M4 - a change withdrawn after collecting vouchers is refused at proposal and aborts mid-signing`() {
        // 1. Withdrawn before proposal.
        val change1 = endorsedChange(content = "Will be withdrawn before signing", kind = TextNoteEvent.KIND)
        val vouchers1 = listOf(0, 1, 2).map { voucher(change1, it) }
        val withdrawal1 = ConfederationChangeStatements.objection(groups[0], change1, "changed mind", now - 2)
        runBlocking {
            devices.values.forEach { d ->
                vouchers1.forEach { ConfederationProfileManager.recordVoucher(d.db, it) }
                ConfederationProfileManager.recordStatement(d.db, withdrawal1, ConfederationStatementFixture.seal(network.groupKeys[0], withdrawal1), null)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(
                    proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                    change1.event.content, proposer.nsec, change1.event.createdAt, vouchers1,
                )
            }
        }

        // 2. Withdrawn mid-signing (after proposal & nonces, before completion).
        val change2 = endorsedChange(content = "Will be withdrawn mid-signing", kind = TextNoteEvent.KIND)
        val vouchers2 = listOf(0, 1, 2).map { voucher(change2, it) }
        val attempt = runBlocking {
            devices.values.forEach { d -> vouchers2.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
            ConfederationSigningManager.propose(
                proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                change2.event.content, proposer.nsec, change2.event.createdAt, vouchers2,
            )
        }
        pump(hold = { it.kind == ConfederationSigningEvents.PARTIALS })
        val withdrawal2 = ConfederationChangeStatements.objection(groups[0], change2, "withdrawn mid-flight", now)
        runBlocking {
            devices.values.forEach { d ->
                ConfederationProfileManager.recordStatement(d.db, withdrawal2, ConfederationStatementFixture.seal(network.groupKeys[0], withdrawal2), null)
            }
        }
        pump()
        attempts(attempt.id).values.forEach { a ->
            assertEquals(ConfederationSigningStage.FAILED, a?.stage, "withdrawn change must not complete")
            assertEquals(null, a?.signedEventJson)
        }
    }

    @Test
    fun `M4 - an expired change is refused at proposal and fails before completion if expiry passes mid-signing`() {
        val change = endorsedChange(content = "Short-lived post", kind = TextNoteEvent.KIND)
        val vouchers = listOf(0, 1, 2).map { voucher(change, it) }
        val attempt = runBlocking {
            devices.values.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
            ConfederationSigningManager.propose(
                proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                change.event.content, proposer.nsec, change.event.createdAt, vouchers,
            )
        }
        pump(hold = { it.kind == ConfederationSigningEvents.PARTIALS })

        // Advance wall clock past change.expiresAt before partials complete.
        ConfederationSigningManager.clock = { Instant.fromEpochSeconds(change.expiresAt + 10) }
        pump()
        attempts(attempt.id).values.forEach { a ->
            assertEquals(ConfederationSigningStage.FAILED, a?.stage, "expired change must not complete")
            assertEquals(null, a?.signedEventJson)
        }

        // Proposing after expiry is also refused.
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(
                    proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                    change.event.content, proposer.nsec, change.event.createdAt, vouchers,
                )
            }
        }
    }

    @Test
    fun `R14 - exact expiry second is refused at proposal and fails before completion`() {
        val change = endorsedChange(content = "Exact-expiry boundary post", kind = TextNoteEvent.KIND)
        val vouchers = listOf(0, 1, 2).map { voucher(change, it) }
        val attempt = runBlocking {
            devices.values.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
            ConfederationSigningManager.propose(
                proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                change.event.content, proposer.nsec, change.event.createdAt, vouchers,
            )
        }
        pump(hold = { it.kind == ConfederationSigningEvents.PARTIALS })

        // Pin wall clock to the exact expiry second (now == change.expiresAt).
        ConfederationSigningManager.clock = { Instant.fromEpochSeconds(change.expiresAt) }
        pump()
        attempts(attempt.id).values.forEach { a ->
            assertEquals(ConfederationSigningStage.FAILED, a?.stage, "change at exact expiry second must not complete")
            assertEquals(null, a?.signedEventJson)
        }

        // Proposing at the exact expiry second is also refused.
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(
                    proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                    change.event.content, proposer.nsec, change.event.createdAt, vouchers,
                )
            }
        }
    }

    @Test
    fun `M4 - vouchers from two different changes naming the same event id cannot be combined`() {
        val createdAt = now - 5
        val content = "Same event under two change ids"
        // Change A (expiresAt = now + 1000) and Change B (expiresAt = now + 2000) produce the EXACT same unsigned eventId!
        val rumorA = ConfederationChangeStatements.change(groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(), content, createdAt, now + 1000, TextNoteEvent.KIND)
        val rumorB = ConfederationChangeStatements.change(groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(), content, createdAt, now + 2000, TextNoteEvent.KIND)
        val changeA = ConfederationChangeStatements.parseChange(rumorA)!!
        val changeB = ConfederationChangeStatements.parseChange(rumorB)!!
        assertEquals(changeA.eventId, changeB.eventId)
        assertTrue(changeA.id != changeB.id)

        // Endorse both changes, but give group 0's voucher to changeA and group 1's voucher to changeB (only 1 voucher each!).
        val endorseA = ConfederationChangeStatements.endorsement(groups[1], changeA, now - 4)
        val endorseB = ConfederationChangeStatements.endorsement(groups[1], changeB, now - 4)
        val voucherA0 = voucher(changeA, 0)
        val voucherB1 = voucher(changeB, 1)
        runBlocking {
            devices.values.forEach { d ->
                ConfederationProfileManager.recordStatement(d.db, rumorA, ConfederationStatementFixture.seal(network.groupKeys[0], rumorA), null)
                ConfederationProfileManager.recordStatement(d.db, endorseA, ConfederationStatementFixture.seal(network.groupKeys[1], endorseA), null)
                ConfederationProfileManager.recordStatement(d.db, rumorB, ConfederationStatementFixture.seal(network.groupKeys[0], rumorB), null)
                ConfederationProfileManager.recordStatement(d.db, endorseB, ConfederationStatementFixture.seal(network.groupKeys[1], endorseB), null)
                ConfederationProfileManager.recordVoucher(d.db, voucherA0)
                ConfederationProfileManager.recordVoucher(d.db, voucherB1)
            }
        }

        // Neither mixed vouchers nor either single-voucher change meets threshold T = 2.
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(
                    proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                    content, proposer.nsec, createdAt, listOf(voucherA0, voucherB1),
                )
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                ConfederationSigningManager.propose(
                    proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                    content, proposer.nsec, createdAt, listOf(voucherA0), changeId = changeA.id,
                )
            }
        }
    }

    @Test
    fun `M4 - refused proposal pairing a valid event with an unknown change tag fails closed and never blocks follow-through`() {
        val change = endorsedChange(content = "Legitimate post under spoofed proposal attack", kind = TextNoteEvent.KIND)
        val vouchers = listOf(0, 1, 2).map { voucher(change, it) }
        runBlocking {
            devices.values.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
        }

        // A rogue role holder pairs the legitimate change's unsigned event with an unknown change tag
        // and delivers it to every other role holder's inbox.
        val attacker = devices.values.last()
        val bogusAttemptId = "deadbeef".repeat(8)
        val fakeChangeId = "cafebabe".repeat(8)
        val bogusTags = arrayOf(
            ConfederationSigningEvents.sessionTag(bogusAttemptId),
            ConfederationSigningEvents.confederationTag(confederation.id),
            ConfederationSigningEvents.changeTag(fakeChangeId),
        )
        val bogusContent = change.event.toJson()
        val bogusId = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
            attacker.person, now, ConfederationSigningEvents.PROPOSAL, bogusTags, bogusContent
        )
        val bogusProposal = Event(
            id = bogusId,
            pubKey = attacker.person,
            createdAt = now,
            kind = ConfederationSigningEvents.PROPOSAL,
            tags = bogusTags,
            content = bogusContent,
            sig = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
                bogusId.hexToByteArray(), attacker.nsec
            ).toHex(),
        )
        val envelope = Event(
            id = "e".repeat(64),
            pubKey = attacker.person,
            createdAt = now,
            kind = ConfederationSigningEvents.CARRIED,
            tags = arrayOf(ConfederationSigningEvents.confederationTag(confederation.id)),
            content = ConfederationSigningEvents.encodeCarried(listOf(bogusProposal)),
            sig = "",
        )
        runBlocking {
            devices.values.forEach { d ->
                ConfederationSigningManager.receiveFromInbox(d.db, groups[0], envelope, d.person, d.nsec)
                val refused = assertNotNull(
                    d.db.confederationCeremonyDao().getAttempt(bogusAttemptId),
                    "refused attempt should be recorded as FAILED to avoid reprocessing",
                )
                assertEquals(ConfederationSigningStage.FAILED, refused.stage, "refused proposal must not stay running")
                assertFalse(refused.isRunning)
            }
        }

        // Follow-through must STILL start immediately (zero DoS, zero backoff from the bogus change tag)
        // and sign the legitimate change to completion across all devices.
        val started = sweep(at = Clock.System.now())
        assertEquals(1, started.size, "first role holder in order must start legitimate signing immediately")
        pump()
        attempts(started.single().id).forEach { (person, a) ->
            assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}")
        }
    }

    @Test
    fun `M4 - out-of-order valid proposal arriving before 9435 change is deferred and completes once endorsement arrives`() {
        val rumor = ConfederationChangeStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(),
            "Out-of-order endorsed post", now - 5, now + 1000, TextNoteEvent.KIND,
        )
        val change = ConfederationChangeStatements.parseChange(rumor)!!
        val sealRumor = ConfederationStatementFixture.seal(network.groupKeys[0], rumor)
        val endorsement = ConfederationChangeStatements.endorsement(groups[1], change, now - 4)
        val sealEndorsement = ConfederationStatementFixture.seal(network.groupKeys[1], endorsement)
        val vouchers = listOf(0, 1).map { voucher(change, it) }

        // Deliver 9435 + 9436 + vouchers to everyone EXCEPT one Polis admin (`lateDevice`),
        // simulating the signing proposal overtaking the 9435/9436 statements over the network.
        val lateDevice = devices.getValue(npub(secret(21)))
        runBlocking {
            devices.values.filter { it != lateDevice }.forEach { d ->
                ConfederationProfileManager.recordStatement(d.db, rumor, sealRumor, null)
                ConfederationProfileManager.recordStatement(d.db, endorsement, sealEndorsement, null)
                vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) }
            }
        }

        val attempt = runBlocking {
            ConfederationSigningManager.propose(
                proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
                change.event.content, proposer.nsec, change.event.createdAt, vouchers, changeId = change.id,
            )
        }
        // Hold Polis's other admins away so lateDevice's seat is required to meet Polis's inner threshold,
        // and pump only the proposal to lateDevice first.
        val proposalEnvelope = runBlocking {
            proposer.db.marmotInnerEventDao().getByChatRoomAndKinds(groups[0], listOf(ConfederationSigningEvents.CARRIED))
                .filter { it.publicKey == proposer.person }
                .first { q -> carriedIn(q.content).any { it.kind == ConfederationSigningEvents.PROPOSAL } }
                .let { q -> Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, "") }
        }
        runBlocking {
            ConfederationSigningManager.receiveFromInbox(
                lateDevice.db, groups[1], proposalEnvelope, lateDevice.person, lateDevice.nsec
            )
            // Must be deferred in ConfederationSigningHeard (no attempt yet, no premature NO availability).
            assertEquals(
                null,
                lateDevice.db.confederationCeremonyDao().getAttempt(attempt.id),
                "out-of-order valid proposal must be deferred until 9435/9436 arrive",
            )
            assertEquals(
                null,
                lateDevice.db.confederationCeremonyDao().getSigningMessage(
                    attempt.id, lateDevice.person, ConfederationSigningEvents.AVAILABILITY
                ),
                "deferred proposal must not broadcast premature AVAILABILITY = NO",
            )

            // Now 9435 + 9436 arrive on lateDevice; follow-through / reopen picks up the deferred proposal.
            ConfederationProfileManager.recordStatement(lateDevice.db, rumor, sealRumor, null)
            ConfederationProfileManager.recordStatement(lateDevice.db, endorsement, sealEndorsement, null)
        }

        val startedOnLate = sweep(at = Clock.System.now(), who = listOf(lateDevice))
        assertEquals(emptyList(), startedOnLate, "reopening deferred proposal should join it instead of starting a duplicate")
        pump()
        attempts(attempt.id).forEach { (person, a) ->
            assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}")
        }
    }

    @Test
    fun `M4 - exact-change ingress refusal with no vouchers causes zero backoff while operational failure preserves backoff across sweepHeard`() {
        // Part 1: Before vouchers arrive, a rogue role holder sends an exact-change PROPOSAL carrying
        // no vouchers (ingress refusal). Once vouchers arrive, follow-through must start immediately
        // with zero backoff penalty.
        val change1 = endorsedChange(content = "Exact-change ingress refusal test", kind = TextNoteEvent.KIND)
        val attacker = devices.values.last()
        val refusedAttemptId = "1234abcd".repeat(8)
        val refusedTags = arrayOf(
            ConfederationSigningEvents.sessionTag(refusedAttemptId),
            ConfederationSigningEvents.confederationTag(confederation.id),
            ConfederationSigningEvents.changeTag(change1.id),
        )
        val refusedContent = change1.event.toJson()
        val refusedId = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
            attacker.person, now, ConfederationSigningEvents.PROPOSAL, refusedTags, refusedContent
        )
        val refusedProposal = Event(
            id = refusedId,
            pubKey = attacker.person,
            createdAt = now,
            kind = ConfederationSigningEvents.PROPOSAL,
            tags = refusedTags,
            content = refusedContent,
            sig = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(
                refusedId.hexToByteArray(), attacker.nsec
            ).toHex(),
        )
        val refusedEnvelope = Event(
            id = "f".repeat(64),
            pubKey = attacker.person,
            createdAt = now,
            kind = ConfederationSigningEvents.CARRIED,
            tags = arrayOf(ConfederationSigningEvents.confederationTag(confederation.id)),
            content = ConfederationSigningEvents.encodeCarried(listOf(refusedProposal)),
            sig = "",
        )
        val vouchers1 = listOf(0, 1, 2).map { voucher(change1, it) }
        runBlocking {
            devices.values.forEach { d ->
                ConfederationSigningManager.receiveFromInbox(d.db, groups[0], refusedEnvelope, d.person, d.nsec)
                val row = assertNotNull(d.db.confederationCeremonyDao().getAttempt(refusedAttemptId))
                assertEquals(ConfederationSigningStage.FAILED, row.stage)
                assertEquals(null, ConfederationSigningManager.acceptedChangeId(d.db, row))
            }
            devices.values.forEach { d ->
                vouchers1.forEach { ConfederationProfileManager.recordVoucher(d.db, it) }
            }
        }
        val started = sweep(at = Clock.System.now())
        assertEquals(1, started.size, "ingress-refused proposal must not trigger exponential backoff")
        pump()
        attempts(started.single().id).forEach { (person, a) ->
            assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}")
        }

        // Part 2: A genuine accepted attempt that fails operationally MUST retain its changeId and
        // enforce backoff even after sweepHeard() deletes ConfederationSigningHeard for FAILED attempts.
        val change2 = endorsedChange(content = "Operational failure backoff across sweepHeard", kind = TextNoteEvent.KIND)
        val vouchers2 = listOf(0, 1, 2).map { voucher(change2, it) }
        val firstInOrder = order.first()
        val failedAttempt = runBlocking {
            devices.values.forEach { d -> vouchers2.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
            val a = ConfederationSigningManager.propose(
                firstInOrder.db, confederation.id, firstInOrder.person, TextNoteEvent.KIND, emptyArray(),
                change2.event.content, firstInOrder.nsec, change2.event.createdAt, vouchers2, changeId = change2.id,
            )
            // Simulate operational failure (e.g. lost nonce after restart) and heard-table sweep.
            firstInOrder.db.confederationCeremonyDao().upsertAttempt(
                a.copy(stage = ConfederationSigningStage.FAILED, failureReason = "restarted while signing", updatedAt = Clock.System.now())
            )
            firstInOrder.db.confederationCeremonyDao().sweepHeard(Clock.System.now())
            assertEquals(
                emptyList(),
                firstInOrder.db.confederationCeremonyDao().getHeardForSession(a.id),
                "sweepHeard should have removed ConfederationSigningHeard rows for the failed attempt",
            )
            a
        }
        val retryTooEarly = runBlocking {
            ConfederationChangeFollowThrough.takeNextStep(
                firstInOrder.db, change2.id, firstInOrder.person, firstInOrder.nsec,
                now = Clock.System.now() + kotlin.time.Duration.parse("1m"),
            )
        }
        assertEquals(null, retryTooEarly, "operational failure backoff must survive sweepHeard() (${failedAttempt.id})")
    }

    @Test
    fun `a removed founder FAILURE via record-only hear or pre-removal backlog replay cannot abort signing while a demoted founder stays eligible`() = runBlocking<Unit> {
        val targetDevice = devices.getValue(npub(secret(13)))
        val now = Clock.System.now().epochSeconds

        fun signedFailure(attemptId: HexKey, reason: String): Event {
            val tags = arrayOf(
                ConfederationSigningEvents.sessionTag(attemptId),
                ConfederationSigningEvents.confederationTag(confederation.id),
            )
            val id = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(
                targetDevice.person, now, ConfederationSigningEvents.FAILURE, tags, reason,
            )
            val sig = com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(id.hexToByteArray(), targetDevice.nsec).toHex()
            return Event(id, targetDevice.person, now, ConfederationSigningEvents.FAILURE, tags, reason, sig)
        }

        // Case 1: Record-only hear after founder 13 has been removed from Agora.
        val attempt1 = propose()
        val postRemovalFailure = signedFailure(attempt1.id, "post-removal forged abort")
        val envelope1 = Event(
            id = "e1".padEnd(64, '0'),
            pubKey = targetDevice.person,
            createdAt = now,
            kind = ConfederationSigningEvents.CARRIED,
            tags = arrayOf(ConfederationSigningEvents.confederationTag(confederation.id)),
            content = ConfederationSigningEvents.encodeCarried(listOf(postRemovalFailure)),
            sig = "",
        )
        network.removed[0] = setOf(13)
        network.withGroupRooms()

        ConfederationSigningManager.receiveFromInbox(
            proposer.db, groups[0], envelope1, proposer.person, actor = null,
        )
        assertTrue(proposer.db.confederationCeremonyDao().getHeardForSession(attempt1.id).none { it.id == postRemovalFailure.id })
        ConfederationSigningManager.drainHeard(proposer.db, proposer.person, ConfederationActor.local(proposer.nsec))
        assertTrue(
            proposer.db.confederationCeremonyDao().getAttempt(attempt1.id)?.stage !in setOf(
                null,
                ConfederationSigningStage.FAILED,
                ConfederationSigningStage.COMPLETE,
            ),
        )

        // Case 2: Pre-removal FAILURE stored in ConfederationSigningHeard BEFORE removal must not apply on drainHeard after removal.
        val backlogFailure = signedFailure(attempt1.id, "pre-removal backlog abort")
        proposer.db.confederationCeremonyDao().insertHeard(
            ConfederationSigningHeard(
                backlogFailure.id, confederation.id, attempt1.id, backlogFailure.kind, backlogFailure.pubKey, backlogFailure.toJson(),
            )
        )
        ConfederationSigningManager.drainHeard(proposer.db, proposer.person, ConfederationActor.local(proposer.nsec))
        assertTrue(
            proposer.db.confederationCeremonyDao().getAttempt(attempt1.id)?.stage !in setOf(
                null,
                ConfederationSigningStage.FAILED,
                ConfederationSigningStage.COMPLETE,
            ),
        )
        pump()
        stagesOf(attempt1.id, devices.values.filter { it !== targetDevice }).forEach { (_, said) ->
            assertEquals(ConfederationSigningStage.COMPLETE, said?.first)
        }

        // Case 3: Demoted-but-still-member founder remains eligible and their FAILURE aborts the attempt.
        network.removed.clear()
        network.demoted[0] = setOf(13)
        network.withGroupRooms()
        val change2 = endorsedChange(content = "Demoted founder remains eligible", kind = TextNoteEvent.KIND)
        val vouchers2 = listOf(0, 1, 2).map { voucher(change2, it) }
        devices.values.forEach { d -> vouchers2.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } }
        val attempt2 = ConfederationSigningManager.propose(
            proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(),
            change2.event.content, proposer.nsec, change2.event.createdAt, vouchers2, changeId = change2.id,
        )
        val demotedFailure = signedFailure(attempt2.id, "demoted member legitimate abort")
        val envelope2 = Event(
            id = "e2".padEnd(64, '0'),
            pubKey = targetDevice.person,
            createdAt = now,
            kind = ConfederationSigningEvents.CARRIED,
            tags = arrayOf(ConfederationSigningEvents.confederationTag(confederation.id)),
            content = ConfederationSigningEvents.encodeCarried(listOf(demotedFailure)),
            sig = "",
        )
        ConfederationSigningManager.receiveFromInbox(
            proposer.db, groups[0], envelope2, proposer.person, actor = null,
        )
        assertTrue(proposer.db.confederationCeremonyDao().getHeardForSession(attempt2.id).any { it.id == demotedFailure.id })
        ConfederationSigningManager.drainHeard(proposer.db, proposer.person, ConfederationActor.local(proposer.nsec))
        assertEquals(ConfederationSigningStage.FAILED, proposer.db.confederationCeremonyDao().getAttempt(attempt2.id)?.stage)
    }

    private companion object {
        const val INBOX_WAY = "inbox-way"

        val formedSnapshot: ConfederationPeople.FormedSnapshot by lazy {
            runBlocking {
                val seed = ConfederationPeople(
                    listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33)),
                    tag = 0x71,
                )
                try {
                    seed.setUp()
                    seed.joinAll()
                    seed.pumpGroups()
                    seed.captureFormedSnapshot()
                } finally {
                    seed.close()
                }
            }
        }
    }
}
