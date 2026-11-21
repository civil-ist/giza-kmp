package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.managers.ConfederationTestGroups.key
import mobi.giza.compose.managers.ConfederationTestGroups.npub
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationSeal
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Invitee
import mobi.giza.compose.nostr.confederation.tags.ConfederationCarriedProposalTag
import mobi.giza.compose.nostr.confederation.tags.ConfederationSealTag
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.text.ProposedEvent

/**
 * What a member's device does with a proposal to sign one of the confederation's events
 * (docs/confederation.md, Phase 3): a right one is put to the member, a wrong one is declined
 * out loud with its reason, and approval checks again.
 *
 * Each proposal is a real one, made on Alice's device and handed to Bob's through the inbound
 * path. Who a device sees as the group's admins is [RoomAdmins.override], per device, since the
 * harness's room has no MLS state.
 */
class ConfederationDeclineJvmTest {
    private val names = listOf(npub(31), npub(32), npub(33))
    private val harness = SigningProposalHarness(names = names)
    private val alice = harness.members[0]
    private val bob = harness.members[1]
    private val carol = harness.members[2]

    private val polis = key(2)
    private val ekklesia = key(3)

    /** Who the device being opened sees as the group's admins. */
    private var admins: Set<HexKey> = harness.members.toSet()

    @BeforeTest
    fun seeAdmins() {
        RoomAdmins.override = { id -> if (id == harness.roomId) RoomAdmins(admins, governed = false) else null }
    }

    @AfterTest
    fun close() {
        RoomAdmins.override = null
        harness.close()
    }

    private val now get() = Clock.System.now().epochSeconds

    private fun deliver(sent: SigningProposalHarness.Sent, to: HexKey, prepare: suspend (GizaDatabase) -> Unit = {}) =
        runBlocking { harness.deliver(sent, to, prepare) }

    private fun proposeHere(proposer: HexKey = alice, prepare: suspend (GizaDatabase) -> Unit = {}) = runBlocking {
        harness.propose(proposer, prepare) { db, room ->
            ConfederationManager.proposeConfederation(
                db, room, proposer,
                invitees = listOf(Invitee(npub(2)), Invitee(npub(3))),
                threshold = 2,
                name = "Atlas",
                expiresAt = now + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
            )
        }
    }

    private fun session(sent: SigningProposalHarness.Sent) = runBlocking {
        assertNotNull(harness.db.frostSigningSessionDao().getSessionById(sent.session.id))
    }

    private fun assertAsked(sent: SigningProposalHarness.Sent) = runBlocking {
        val session = session(sent)
        assertNull(session.signDeclinedAt, "not declined")
        assertTrue(FrostSigningManager.isAwaitingApproval(session, harness.db.frostSigningSessionDao().getItems(session.id)))
        assertEquals(emptyList(), harness.queued(FrostSigningEvents.DECLINE))
    }

    private fun assertDeclined(sent: SigningProposalHarness.Sent, reason: String) = runBlocking {
        val session = session(sent)
        assertNotNull(session.signDeclinedAt, "declined, and filed so the decline goes out")
        assertNull(session.signApprovedAt)
        assertEquals(listOf(reason), harness.queued(FrostSigningEvents.DECLINE).map { it.content }, "said out loud, with its reason")
        assertEquals(emptyList(), harness.queued(FrostSigningEvents.NONCE))
    }

    // --- a proposal, with the proposer's own acceptance

    @Test
    fun `a proposal sealed with the group's own admins is put to the member`() {
        val sent = proposeHere()
        deliver(sent, bob)
        assertAsked(sent)

        val proposal = runBlocking { harness.db.frostSigningSessionDao().getItems(sent.session.id) }
            .first().let { Event.fromJson(it.unsignedEventJson) }
        assertEquals("A confederation, Atlas", ProposedEvent.summarize(proposal).label)
        assertEquals(alice, ConfederationProposalEvent.parse(proposal)?.coordinator)
    }

    @Test
    fun `a member who is not an admin cannot coordinate`() {
        admins = setOf(bob, carol)
        assertFailsWith<IllegalStateException> { proposeHere() }
    }

    @Test
    fun `a coordinator the group does not have as an admin is declined`() {
        val sent = proposeHere()
        admins = setOf(bob, carol)
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.COORDINATOR_NOT_ADMIN)
    }

    @Test
    fun `a seal over admins this device does not see is declined`() {
        admins = harness.members.toSet() + npub(40)
        val sent = proposeHere()
        admins = harness.members.toSet()
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.SEAL)
    }

    @Test
    fun `a proposal that leaves out the seal's secret is declined`() {
        val sent = proposeHere().let { it.copy(tags = it.tags.filterNot { t -> t[0] == ConfederationSealTag.TAG_NAME }.toTypedArray()) }
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.SEAL)
    }

    @Test
    fun `admins who change before approval make approval a decline`() = runBlocking {
        val sent = proposeHere()
        deliver(sent, bob)
        assertAsked(sent)

        admins = setOf(alice, bob)
        FrostSigningManager.approve(harness.db, harness.room, sent.session.id)
        assertDeclined(sent, ConfederationRefusal.SEAL)
    }

    /** A batch built by hand, so one thing about it can be wrong: [coordinator] names someone else. */
    private fun batch(coordinator: HexKey, withAcceptance: Boolean = true) = runBlocking {
        harness.propose(alice) { db, room ->
            val disclosure = assertNotNull(ConfederationManager.disclosureFor(db, room.chatRoom.id))
            val secret = ByteArray(32) { 9 }
            FrostSigningManager.proposeSigningBatch(
                db, room, alice,
                lead = EventTemplate<Event>(
                    now, ConfederationKinds.PROPOSAL,
                    ConfederationProposalEvent.assembleTags(
                        listOf(Invitee(room.chatRoom.id), Invitee(npub(2))), coordinator, 2, "Atlas", "ab".repeat(32),
                        now + 1000,
                    ),
                    "",
                ),
                dependents = { lead ->
                    if (!withAcceptance) return@proposeSigningBatch emptyList()
                    val sealed = ConfederationSeal.seal(secret, coordinator, disclosure.listFor(lead.id)!!)
                    listOf(
                        EventTemplate<Event>(
                            now, ConfederationKinds.ACCEPTANCE,
                            ConfederationProposalAcceptanceEvent.assembleTags(lead.id, null, room.chatRoom.id, coordinator, sealed.ephemeralPublicKey),
                            sealed.content,
                        )
                    )
                },
                proposalTags = ConfederationRefusal.Carried(secret.toHex(), null).toTags(),
            )
        }
    }

    @Test
    fun `a coordinator who is not the proposer is declined`() {
        val sent = batch(coordinator = carol)
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.COORDINATOR)
    }

    @Test
    fun `the same batch naming its proposer is put to the member`() {
        val sent = batch(coordinator = alice)
        deliver(sent, bob)
        assertAsked(sent)
    }

    @Test
    fun `a proposal without its proposer's acceptance is declined`() {
        val sent = batch(coordinator = alice, withAcceptance = false)
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.SHAPE)
    }

    @Test
    fun `a confederation event batched with anything else is declined`() {
        val sent = runBlocking {
            harness.propose(alice) { db, room ->
                FrostSigningManager.proposeSigningBatch(
                    db, room, alice,
                    events = listOf(
                        EventTemplate<Event>(now, TextNoteEvent.KIND, arrayOf(), "hello"),
                        EventTemplate<Event>(now, ConfederationKinds.REJECTION, arrayOf(arrayOf("e", "a".repeat(64))), ""),
                    ),
                )
            }
        }
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.SHAPE)
    }

    // --- answering another group's proposal

    private fun inviting(expiresAt: Long = now + 1000) = ConfederationTestGroups.proposal(
        polis, listOf(npub(2), harness.roomId, npub(3)), coordinator = npub(9),
        createdAt = now - 10, expiresAt = expiresAt,
    )

    private fun answer(proposal: Event, how: suspend (GizaDatabase, mobi.giza.compose.database.model.intermdiate.LocalChatRoom) -> mobi.giza.compose.database.model.FrostSigningSession) =
        runBlocking { harness.propose(alice, prepare = { ConfederationManager.record(it, proposal) }, propose = how) }

    @Test
    fun `an acceptance is put to the member, with the proposal it answers carried`() {
        val proposal = inviting()
        val sent = answer(proposal) { db, room -> ConfederationManager.proposeAcceptance(db, room, alice, proposal.id) }
        deliver(sent, bob)
        assertAsked(sent)
        runBlocking { assertNotNull(harness.db.confederationDao().getEvent(proposal.id), "the carried proposal is filed") }
    }

    @Test
    fun `an answer to a proposal this device has not seen is declined`() {
        val proposal = inviting()
        val sent = answer(proposal) { db, room -> ConfederationManager.proposeRejection(db, room, alice, proposal.id) }
            .let { it.copy(tags = it.tags.filterNot { t -> t[0] == ConfederationCarriedProposalTag.TAG_NAME }.toTypedArray()) }
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.UNKNOWN_PROPOSAL)
    }

    @Test
    fun `an answer to a proposal another group has rejected is declined`() {
        val proposal = inviting()
        val sent = answer(proposal) { db, room -> ConfederationManager.proposeAcceptance(db, room, alice, proposal.id) }
        deliver(sent, bob, prepare = { ConfederationManager.record(it, ConfederationTestGroups.rejection(ekklesia, proposal)) })
        assertDeclined(sent, ConfederationRefusal.CLOSED)
    }

    @Test
    fun `an answer to an expired proposal is declined`() {
        val proposal = inviting(expiresAt = now - 1)
        val sent = answer(proposal) { db, room -> ConfederationManager.proposeRejection(db, room, alice, proposal.id) }
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.EXPIRY)
    }

    @Test
    fun `only the proposing group can withdraw`() {
        val proposal = inviting()
        val sent = answer(proposal) { db, room -> ConfederationManager.proposeWithdrawal(db, room, alice, proposal.id) }
        deliver(sent, bob)
        assertDeclined(sent, ConfederationRefusal.NOT_PROPOSER)
    }

    @Test
    fun `a resent proposal carries its seal again`() = runBlocking {
        val sent = proposeHere()
        val tags = ConfederationRefusal.carriedTagsFor(harness.db, sent.session.id)
        assertEquals(1, tags.count { it[0] == ConfederationSealTag.TAG_NAME })
    }
}
