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
import mobi.giza.compose.nostr.inbox.InboxWrap
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeState
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A confederation signing as itself, one person per device (docs/confederation.md, Phase 14): a
 * confederation formed across nine devices, then a proposal in its room, approvals, and Option A
 * signing with every signer's nonce held in memory -- ending, on every device, in the same event,
 * signed as the room's id.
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
        network.setUp()
        network.devices.values.forEach { devices[it.person] = Device(it) }
        proposer = devices.getValue(npub(secret(11)))
        network.joinAll()
        network.pump()
        confederation = assertNotNull(proposer.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId))

        // No room of the confederation's anywhere: each group's own room on its members' devices, and
        // its inbox key on its admins' (docs/confederation-room-removal.md, Phase 4).
        network.withGroupRooms()
    }

    @AfterTest
    fun close() {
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
    private fun pump(at: Instant? = null, away: Set<Device> = emptySet(), hold: (Event) -> Boolean = { false }) = runBlocking {
        val online = devices.values.filter { it !in away }
        var moved = true
        while (moved) {
            moved = false
            for (from in online) for (group in groups) {
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationSigningEvents.CARRIED))
                    .filter { it.publicKey == from.person }.sortedWith(compareBy({ it.createdAt }, { it.id }))
                    .forEach { q ->
                        if (carriedIn(q.content).any(hold)) return@forEach
                        online.filter { it !== from }.forEach { to ->
                            val room = to.db.chatRoomDao().findChatRoomById(group) ?: return@forEach
                            if (!to.received.add(group + q.id)) return@forEach
                            moved = true
                            to.db.marmotInnerEventDao().upsert(q)
                            ConfederationSigningManager.process(to.db, room, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), to.person, to.nsec)
                        }
                    }
            }
            online.forEach { d -> if (ConfederationBridge.sweep(d.db, d.person, d.nsec, at ?: Clock.System.now()) > 0) moved = true }
            online.forEach { from ->
                from.db.groupInboxDao().observeUnpublished().first().forEach { owed ->
                    val wrap = Event.fromJson(owed.eventJson)
                    if (carriedIn(wrap).any(hold)) return@forEach
                    online.forEach { to -> GroupInboxManager.receive(to.db, wrap, to.person, to.nsec) }
                    from.db.groupInboxDao().markPublished(owed.eventId, Clock.System.now())
                    moved = true
                }
            }
        }
    }

    private fun propose(kind: Int = TextNoteEvent.KIND, content: String = "The first words of a group of groups") = runBlocking {
        ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, kind, emptyArray(), content, proposer.nsec)
    }

    private fun approve(attemptId: String, who: List<Int>) = runBlocking {
        who.map { devices.getValue(npub(secret(it))) }.forEach { ConfederationSigningManager.approve(it.db, attemptId, it.nsec) }
    }

    private fun attempts(attemptId: String) = runBlocking { devices.values.associate { it.person to it.db.confederationCeremonyDao().getAttempt(attemptId) } }

    @Test
    fun `the confederation signs a post, and every device holds it signed as the room`() {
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
                assertEquals(TextNoteEvent.KIND, d.db.confederationDao().getEvent(signed.first().id)?.kind, "filed as the confederation's post")
            }
        }
    }

    // ---- docs/confederation-profile.md, Phase 5: a profile on its groups' word ------------------

    @Test
    fun `a profile proposed in the room directly is refused, since it changes through its groups`() {
        val failure = assertFailsWith<IllegalArgumentException> { propose(kind = MetadataEvent.KIND, content = """{"name":"Atlas"}""") }
        assertEquals(ConfederationSigningManager.THROUGH_GROUPS, failure.message)
    }

    private val now get() = Clock.System.now().epochSeconds

    /** Agora proposes a profile and Polis endorses it, every device holding both, as their inboxes would. */
    private fun endorsedChange(content: String = """{"name":"Atlas","about":"A group of groups"}""", endorsers: List<Int> = listOf(1)): ConfederationProfileStatements.Change = runBlocking {
        val rumor = ConfederationProfileStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(), content, now - 5, now + 1000,
        )
        val change = ConfederationProfileStatements.parseChange(rumor)!!
        val answers = endorsers.map { i -> network.groupKeys[i] to ConfederationProfileStatements.endorsement(groups[i], change, now - 4) }
        devices.values.forEach { d ->
            ConfederationProfileManager.recordStatement(d.db, rumor, ConfederationStatementFixture.seal(network.groupKeys[0], rumor), null)
            answers.forEach { (key, answer) -> ConfederationProfileManager.recordStatement(d.db, answer, ConfederationStatementFixture.seal(key, answer), null) }
        }
        change
    }

    /** [group]'s voucher for [change], as its quorum signs it, posted into the room by its role holder [poster]. */
    private fun vouch(change: ConfederationProfileStatements.Change, group: Int, poster: Int) = runBlocking {
        val template = ConfederationProfileStatements.voucherTemplate(change, now - 3)
        val key = network.groupKeys[group]
        val id = com.vitorpamplona.quartz.nip01Core.crypto.EventHasher.hashId(groups[group], template.createdAt, template.kind, template.tags, template.content)
        val voucher = Event(id, groups[group], template.createdAt, template.kind, template.tags, template.content,
            com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto.sign(id.hexToByteArray(), key.value.toByteArray()).toHex())
        val device = devices.getValue(npub(secret(poster)))
        ConfederationProfileManager.recordVoucher(device.db, voucher)
        ConfederationSigningManager.postVoucher(device.db, device.person, voucher)
    }

    /** The role holders in the follow-through's order: the roster's people, sorted. */
    private val order get() = devices.values.sortedBy { it.person }

    private fun sweep(at: Instant = Clock.System.now(), who: List<Device> = order) = runBlocking {
        who.flatMap { ConfederationProfileFollowThrough.sweep(it.db, it.person, it.nsec, at) }
    }

    private fun profileAttempts(change: ConfederationProfileStatements.Change) = runBlocking {
        devices.values.associate { d ->
            d.person to d.db.confederationCeremonyDao().getAttempts(confederation.id, d.person)
                .filter { Event.fromJson(it.eventJson).id == change.profileId }
        }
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
            assertTrue(!ConfederationSigningManager.isAwaitingApproval(attempt), "nobody is asked")
        }
        runBlocking {
            // Ekklesia did not vouch, so its admins' seats said no.
            listOf(31, 32, 33).forEach { n ->
                val said = devices.getValue(npub(secret(n))).db.confederationCeremonyDao()
                    .getSigningMessage(profileAttempts(change).values.first().single().id, npub(secret(n)), ConfederationSigningEvents.AVAILABILITY)
                assertEquals(mapOf(groups[2] to ConfederationSigningEvents.NO), ConfederationRitualEvents.decodeByGroup(said!!.payload))
            }
            devices.values.forEach { d ->
                assertEquals(ConfederationProfileChangeState.PUBLISHED, ConfederationProfileManager.status(d.db, change.id)?.state, "on ${d.person.take(6)}")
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
    fun `an attempt lost to a restart is started again after the backoff, and signs`() {
        val change = endorsedChange()
        vouch(change, group = 0, poster = 11)
        vouch(change, group = 1, poster = 21)
        pump()
        sweep()
        pump(hold = { it.kind == ConfederationSigningEvents.NONCES })
        ConfederationSigningManager.forgetSignersForTest()
        pump()
        profileAttempts(change).values.forEach { assertEquals(ConfederationSigningStage.FAILED, it.single().stage) }

        assertEquals(emptyList(), sweep(Clock.System.now() + 5.minutes), "the backoff first")
        assertEquals(1, sweep(Clock.System.now() + 11.minutes).size)
        pump()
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
        val vouchers = runBlocking { ConfederationSigningManager.vouchersFor(proposer.db, ConfederationSigningManager.held(proposer.db, confederation.id)!!, change.profileId) }
        val a = order[0]
        val b = order[1]
        val attempts = listOf(a, b).map { d ->
            runBlocking {
                ConfederationSigningManager.propose(d.db, confederation.id, d.person, 0, change.profile.tags, change.profile.content, d.nsec, change.profile.createdAt, vouchers)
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
            listOf(21, 22, 31, 32).map { devices.getValue(npub(secret(it))) }.forEach { ConfederationSigningManager.decline(it.db, attempt.id, it.nsec) }
        }
        pump()
        val ended = attempts(attempt.id).getValue(proposer.person)
        assertEquals(ConfederationSigningStage.FAILED, ended?.stage)
        assertTrue(ended!!.failureReason!!.startsWith("Not enough admins"), ended.failureReason)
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

    @Test
    fun `a message changed after it was signed is dropped by whoever receives it`() {
        val attempt = propose()
        pump()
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
        pump()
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
        approve(attempt.id, people - 11)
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
            member.chatRoomDao().upsert(ChatRoom(id = groups[1], userPublicKey = person, subject = "#Polis", description = null, mlsGroupState = "00"))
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
    private fun carriersOutOf(group: HexKey) = runBlocking {
        devices.values.filter { d -> d.db.groupInboxDao().getPublicationsForRoom(group).isNotEmpty() }.map { it.person }
    }

    private fun stagesOf(attemptId: String, who: Collection<Device> = devices.values) = runBlocking {
        who.associate { it.person.take(6) to it.db.confederationCeremonyDao().getAttempt(attemptId)?.let { a -> a.stage to a.failureReason } }
    }

    @Test
    fun `no device holds a room of the confederation's, and the post is still signed everywhere`() {
        val attempt = propose()
        pump()
        approve(attempt.id, people - 11)
        pump()
        attempts(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        devices.values.forEach { d -> assertEquals(null, runBlocking { d.db.chatRoomDao().findChatRoomById(confederation.id) }) }
    }

    @Test
    fun `each group's messages cross once, carried by its first admin`() {
        val attempt = propose()
        pump()
        approve(attempt.id, people - 11)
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
        val attempt = runBlocking { ConfederationSigningManager.propose(proposerHere.db, confederation.id, proposerHere.person, TextNoteEvent.KIND, emptyArray(), "Said while one admin is away", proposerHere.nsec) }
        pump(away = setOf(agoraFirst))
        approve(attempt.id, people.filter { npub(secret(it)) != agoraFirst.person && npub(secret(it)) != proposerHere.person })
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

        val attempt = propose()
        pump()
        // Agora's yes is 11's and 13's: 12 says no, so 13's seat is chosen.
        runBlocking { ConfederationSigningManager.decline(devices.getValue(npub(secret(12))).db, attempt.id, devices.getValue(npub(secret(12))).nsec) }
        approve(attempt.id, listOf(13, 21, 22, 23, 31, 32, 33))
        pump()
        stagesOf(attempt.id).forEach { (who, said) -> assertEquals(ConfederationSigningStage.COMPLETE, said?.first, "$who: ${said?.second}") }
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
        approve(attempt.id, people - 11 - 13)
        pump()
        assertEquals(null, runBlocking { removed.db.confederationCeremonyDao().getAttempt(attempt.id) }, "out of Agora's room, out of the confederation's signing")
        stagesOf(attempt.id, devices.values.filter { it !== removed }).forEach { (who, said) -> assertEquals(ConfederationSigningStage.COMPLETE, said?.first, "$who: ${said?.second}") }
    }

    @Test
    fun `a confederation signs only its profile and its posts`() {
        assertFailsWith<IllegalArgumentException> { propose(kind = 30023, content = "long form") }
        assertFailsWith<IllegalArgumentException> { propose(kind = TextNoteEvent.KIND, content = "  ") }
    }

    // ---- docs/confederation-profile.md, Phase 7: rooms that say what they are ------------------

    // ---- docs/confederation-room-removal.md, Phase 6: the confederation's screen takes over ----------

    @Test
    fun `a post is asked of each role holder in their own group's room, and the ask is theirs`() = runBlocking<Unit> {
        val attempt = propose()
        pump()
        val polis = devices.getValue(npub(secret(21)))
        val asked = polis.db.chatMessageDao().getChatMessagesByChatRoomId(groups[1]).map { it.chatMessage }
            .single { it.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED }
        assertEquals(attempt.id, asked.frostSigningSessionId, "the line opens the attempt")
        assertTrue(asked.isUserMessage, "an ask is to this device's owner")
        assertEquals(polis.person, asked.senderPublicKey)
        assertTrue(mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED in mobi.giza.compose.notifications.NotificationClassifier.NEEDS_YOU)
        val proposerLines = proposer.db.chatMessageDao().getChatMessagesByChatRoomId(groups[0]).map { it.chatMessage.messageType }
        assertTrue(mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED in proposerLines, "the proposer is told, not asked: $proposerLines")
        assertTrue(mobi.giza.compose.database.model.ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED !in proposerLines)
    }

    @Test
    fun `a signed post is owed to relays by every device that signed it`() = runBlocking<Unit> {
        val attempt = propose()
        pump()
        approve(attempt.id, people - 11)
        pump()
        val signed = Event.fromJson(attempts(attempt.id).getValue(proposer.person)!!.signedEventJson!!)
        devices.values.forEach { d ->
            assertTrue(d.db.confederationDao().observeUnpublished().first().any { it.id == signed.id }, "${d.person.take(6)} owes it")
        }
    }

    @Test
    fun `the confederation's screen lists what is waiting on you first, then what is running, then the last few ended`() {
        fun attempt(id: Char, stage: ConfederationSigningStage, approved: Boolean, at: Long) = mobi.giza.compose.database.model.ConfederationSigningAttempt(
            id = id.toString().repeat(64), confederationId = confederation.id, proposerPublicKey = proposer.person, userPublicKey = proposer.person,
            eventJson = "{}", stage = stage, approvedAt = if (approved) Instant.fromEpochSeconds(at) else null,
            createdAt = Instant.fromEpochSeconds(at), updatedAt = Instant.fromEpochSeconds(at),
        )
        val shown = mobi.giza.compose.ui.view.model.ConfederationViewModel.attemptsToShow(
            listOf(attempt('a', ConfederationSigningStage.NONCES, approved = true, at = 30)) +
                attempt('b', ConfederationSigningStage.SELECTING, approved = false, at = 10) +
                (0 until 7).map { attempt('c' + it, ConfederationSigningStage.COMPLETE, approved = true, at = 100L + it) }
        )
        assertEquals(listOf('b', 'a'), shown.take(2).map { it.id.first() }, "waiting on you, then running")
        assertTrue(shown[0].awaitingYou)
        assertEquals(2 + mobi.giza.compose.ui.view.model.ConfederationViewModel.ENDED_SHOWN, shown.size)
        assertEquals('c' + 6, shown[2].id.first(), "the newest ended first")
    }

    @Test
    fun `once formed, the key ceremony's room leads to the confederation`() = runBlocking<Unit> {
        val device = devices.getValue(npub(secret(11)))
        val repository = mobi.giza.compose.database.repository.DatabaseChatRepository(device.db, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        val link = assertNotNull(repository.keyCeremonyOfRoom(device.ceremonyDevice.room.chatRoom.id))
        val formed = assertNotNull(link.formed, "the ceremony made the confederation")
        assertEquals(confederation.id, formed.confederationId)
        assertEquals("Atlas", formed.name)
    }

    // ---- Phase 15: the charter ------------------------------------------------------------

    @Test
    fun `a charter naming exactly its groups is signed, filed and owed to relays`() {
        val polisMember = devices.getValue(npub(secret(22)))
        runBlocking {
            polisMember.db.chatRoomDao().upsert(ChatRoom(id = groups[1], userPublicKey = polisMember.person, subject = "#Polis", description = null, mlsGroupState = "00"))
        }
        val (kind, tags, content) = runBlocking { assertNotNull(ConfederationSigningManager.charterTemplate(proposer.db, confederation.id)) }
        val attempt = runBlocking { ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, kind, tags, content, proposer.nsec) }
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
                ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, ConfederationCharterEvent.KIND, wrong, "x", proposer.nsec)
            }
        }
    }
}
