package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents

/**
 * A confederation whose people are seated in several of its groups, as admins of related groups
 * usually are: 11 in all three, the rest in two each. The selection picks some of a person's seats
 * and not others, so their nonce, confirmation and partial name only the chosen ones -- and have to
 * be taken as they are, not dropped for not naming every seat the person holds.
 */
class ConfederationSharedSeatsSigningJvmTest {
    private val adminsByGroup = listOf(listOf(11, 12, 13), listOf(11, 12, 14), listOf(11, 13, 14))
    private val network = ConfederationPeople(adminsByGroup, tag = 0x72)
    private val groups get() = network.groups
    private fun npub(n: Int): HexKey = network.npub(n)

    private inner class Device(val ceremonyDevice: ConfederationPeople.Device) {
        val db get() = ceremonyDevice.db
        val person get() = ceremonyDevice.person
        val nsec get() = ceremonyDevice.secret.value.toByteArray()
        val received = mutableSetOf<String>()
    }

    private val devices = linkedMapOf<HexKey, Device>()
    private lateinit var confederation: Confederation

    @BeforeTest
    fun formed() = runBlocking {
        network.setUp()
        network.devices.values.forEach { devices[it.person] = Device(it) }
        network.joinAll()
        network.pumpGroups()
        confederation = assertNotNull(devices.getValue(npub(11)).db.confederationCeremonyDao().getConfederationForProposal(network.proposalId))
        // No room of the confederation's: each group's own room, and its inbox key on its admins' devices.
        network.withGroupRooms()
    }

    @AfterTest
    fun close() {
        ConfederationSigningManager.forgetSignersForTest()
        network.close()
    }

    /** Until nothing moves: each group's room between its members' devices, the admins carrying, and the inboxes. */
    private fun pump() = runBlocking {
        var moved = true
        while (moved) {
            moved = false
            for (from in devices.values) for (group in groups) {
                from.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationSigningEvents.CARRIED))
                    .filter { it.publicKey == from.person }.sortedWith(compareBy({ it.createdAt }, { it.id }))
                    .forEach { q: MarmotInnerEvent ->
                        devices.values.filter { it !== from }.forEach { to ->
                            val room = to.db.chatRoomDao().findChatRoomById(group) ?: return@forEach
                            if (!to.received.add(group + q.id)) return@forEach
                            moved = true
                            to.db.marmotInnerEventDao().upsert(q)
                            ConfederationSigningManager.process(to.db, room, Event(q.id, q.publicKey, q.createdAt.epochSeconds, q.kind, q.tags, q.content, ""), to.person, to.nsec)
                        }
                    }
            }
            devices.values.forEach { d -> if (ConfederationBridge.sweep(d.db, d.person, d.nsec) > 0) moved = true }
            devices.values.forEach { from ->
                from.db.groupInboxDao().observeUnpublished().first().forEach { owed ->
                    val wrap = Event.fromJson(owed.eventJson)
                    devices.values.forEach { to -> GroupInboxManager.receive(to.db, wrap, to.person, to.nsec) }
                    from.db.groupInboxDao().markPublished(owed.eventId, kotlin.time.Clock.System.now())
                    moved = true
                }
            }
        }
    }

    /** [group]'s voucher for [change], as its quorum signs it. */
    private fun voucher(change: ConfederationChangeStatements.Change, group: Int): Event {
        val template = ConfederationChangeStatements.voucherTemplate(change, now - 3)
        val id = EventHasher.hashId(groups[group], template.createdAt, template.kind, template.tags, template.content)
        return Event(id, groups[group], template.createdAt, template.kind, template.tags, template.content,
            Nip01Crypto.sign(id.hexToByteArray(), network.groupKeys[group].value.toByteArray()).toHex())
    }

    /**
     * A post every group endorsed (docs/confederation-proposals.md): Agora's proposal and every
     * group's voucher on every device, and the signing started by [proposer] on their word.
     */
    private fun proposePost(proposer: Device) = runBlocking {
        val content = "Words from groups that share admins"
        val rumor = ConfederationChangeStatements.change(groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(), content, now - 5, now + 1000, TextNoteEvent.KIND)
        val change = ConfederationChangeStatements.parseChange(rumor)!!
        val endorsements = listOf(1, 2).map { i -> network.groupKeys[i] to ConfederationChangeStatements.endorsement(groups[i], change, now - 4) }
        val vouchers = groups.indices.map { voucher(change, it) }
        devices.values.forEach { d ->
            ConfederationProfileManager.recordStatement(d.db, rumor, ConfederationStatementFixture.seal(network.groupKeys[0], rumor), null)
            endorsements.forEach { (key, endorsement) -> ConfederationProfileManager.recordStatement(d.db, endorsement, ConfederationStatementFixture.seal(key, endorsement), null) }
            vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) }
        }
        ConfederationSigningManager.propose(proposer.db, confederation.id, proposer.person, TextNoteEvent.KIND, emptyArray(), content, proposer.nsec, change.event.createdAt, vouchers)
    }

    @Test
    fun `someone seated in every group writes each message into every group's room`() {
        val proposer = devices.getValue(npub(11))
        proposePost(proposer)
        groups.forEach { group ->
            val written = runBlocking { proposer.db.marmotInnerEventDao().getByChatRoomAndKinds(group, listOf(ConfederationSigningEvents.CARRIED)) }
                .filter { it.publicKey == proposer.person }
                .flatMap { ConfederationSigningEvents.decodeCarried(it.content).orEmpty() }
            assertEquals(
                setOf(ConfederationSigningEvents.PROPOSAL, ConfederationSigningEvents.AVAILABILITY), written.map { it.kind }.toSet(),
                "the proposal and 11's answer are in ${group.take(6)}'s room",
            )
        }
    }

    private fun stages(attemptId: String) = runBlocking {
        devices.values.associate { it.person to it.db.confederationCeremonyDao().getAttempt(attemptId) }
    }

    @Test
    fun `a post is signed when the selection takes only some of a person's seats`() {
        val proposer = devices.getValue(npub(11))
        val attempt = proposePost(proposer)
        pump()

        stages(attempt.id).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        val selection = runBlocking {
            proposer.db.confederationCeremonyDao().getSigningMessage(attempt.id, proposer.person, ConfederationSigningEvents.SESSION)
                ?.let { ConfederationSigningEvents.Session.decode(it.payload) }
        }
        assertEquals(2, selection?.selection?.size, "two of the three groups sign, so 11 signs for fewer seats than it holds")
    }

    private val now get() = Clock.System.now().epochSeconds

    @Test
    fun `removing one shared seat revokes only that seat`() {
        val proposer = devices.getValue(npub(11))
        network.removed[0] = setOf(11)
        runBlocking { network.withGroupRooms() }
        val attempt = proposePost(proposer)
        pump()

        stages(attempt.id).forEach { (person, state) -> assertEquals(ConfederationSigningStage.COMPLETE, state?.stage, "${person.take(6)}: ${state?.failureReason}") }
        runBlocking {
            val availability = proposer.db.confederationCeremonyDao()
                .getSigningMessage(attempt.id, proposer.person, ConfederationSigningEvents.AVAILABILITY)!!
            val answers = ConfederationRitualEvents.decodeByGroup(availability.payload)!!
            assertEquals(ConfederationSigningEvents.NO, answers[groups[0]])
            assertTrue(answers.filterKeys { it != groups[0] }.values.all { it == ConfederationSigningEvents.YES })
            val nonces = proposer.db.confederationCeremonyDao()
                .getSigningMessage(attempt.id, proposer.person, ConfederationSigningEvents.NONCES)
            assertTrue(nonces == null || groups[0] !in ConfederationRitualEvents.decodeByGroup(nonces.payload).orEmpty())
        }
    }

    @Test
    fun `a profile two groups vouched for is signed, and the third group's admins answer for each of their groups`() {
        val rumor = ConfederationChangeStatements.change(groups[0], groups.drop(1), confederation.id, 2, null, emptyArray(), """{"name":"Atlas"}""", now - 5, now + 1000)
        val change = ConfederationChangeStatements.parseChange(rumor)!!
        val endorsement = ConfederationChangeStatements.endorsement(groups[1], change, now - 4)
        runBlocking {
            devices.values.forEach { d ->
                ConfederationProfileManager.recordStatement(d.db, rumor, ConfederationStatementFixture.seal(network.groupKeys[0], rumor), null)
                ConfederationProfileManager.recordStatement(d.db, endorsement, ConfederationStatementFixture.seal(network.groupKeys[1], endorsement), null)
            }
            // Agora's and Polis's vouchers; Ekklesia's has not come by the time the signing starts.
            listOf(0 to 12, 1 to 14).forEach { (group, poster) ->
                val voucher = voucher(change, group)
                val device = devices.getValue(npub(poster))
                ConfederationProfileManager.recordVoucher(device.db, voucher)
                ConfederationSigningManager.postVoucher(device.db, device.person, voucher)
            }
        }
        pump()
        val started = runBlocking {
            devices.values.sortedBy { it.person }.flatMap { ConfederationChangeFollowThrough.sweep(it.db, it.person, it.nsec) }
        }
        assertEquals(1, started.size)
        pump()

        val attemptId = started.single().id
        stages(attemptId).forEach { (person, a) -> assertEquals(ConfederationSigningStage.COMPLETE, a?.stage, "${person.take(6)}: ${a?.failureReason}") }
        runBlocking {
            val said = devices.getValue(npub(11)).db.confederationCeremonyDao().getSigningMessage(attemptId, npub(11), ConfederationSigningEvents.AVAILABILITY)
            val byGroup = assertNotNull(said?.let { ConfederationRitualEvents.decodeByGroup(it.payload) })
            assertEquals(ConfederationSigningEvents.NO, byGroup[groups[2]], "Ekklesia had not vouched")
            assertTrue(byGroup.filterKeys { it != groups[2] }.values.all { it == ConfederationSigningEvents.YES }, "yes for the groups that had")
        }
    }
}
