package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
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
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.inbox.InboxReplyManifest
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire

/**
 * What a member's device does with a proposal to sign one of its group's statements about a
 * confederation (docs/confederation-without-coordinator.md, D6, Phase 4): a right one is put to the
 * member, a wrong one is declined out loud with its reason, and approval checks again.
 *
 * Each proposal is a real one, made on one admin's device and handed to the next through the
 * group's room, its seals sealed to the other groups' real inbox keys.
 */
class ConfederationDeclineJvmTest {
    private val network = ConfederationTestGroups()
    private val agora = network.groups[0]
    private val polis = network.groups[1]
    private val ekklesia = network.groups[2]
    private val now get() = Clock.System.now().epochSeconds

    @BeforeTest
    fun setUp() = runBlocking { network.setUp() }

    @AfterTest
    fun close() = network.close()

    private val proposer get() = agora.devices[0]
    private val signer get() = agora.devices[1]

    private suspend fun proposeAtlas(createdAt: Long = now, expiresAt: Long = now + ConfederationKinds.DEFAULT_EXPIRY_SECONDS): FrostSigningSession {
        val session = ConfederationManager.proposeConfederation(
            proposer.db, proposer.room(), proposer.publicKey,
            invitees = listOf(polis.roomId, ekklesia.roomId), threshold = 2, name = "Atlas",
            expiresAt = expiresAt, createdAt = createdAt,
        )
        agora.harness.pump()
        return session
    }

    private suspend fun at(device: GroupInboxHarness.Device, sessionId: String) =
        assertNotNull(device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey), "the session reached ${device.name}")

    private suspend fun declines(device: GroupInboxHarness.Device, roomId: HexKey) =
        device.db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.DECLINE))
            .filter { it.publicKey == device.publicKey }.map { it.content }

    private suspend fun assertAsked(device: GroupInboxHarness.Device, sessionId: String) {
        val session = at(device, sessionId)
        assertNull(session.signDeclinedAt, "not declined: ${ConfederationRefusal.reasonFor(device.db, sessionId, device.publicKey)}")
        assertTrue(FrostSigningManager.isAwaitingApproval(session, device.db.frostSigningSessionDao().getItems(sessionId, device.publicKey)))
    }

    private suspend fun assertDeclined(device: GroupInboxHarness.Device, roomId: HexKey, sessionId: String, reason: String) {
        val session = at(device, sessionId)
        assertNotNull(session.signDeclinedAt, "declined, and filed so the decline goes out")
        assertNull(session.signApprovedAt)
        assertEquals(listOf(reason), declines(device, roomId), "said out loud, with its reason")
    }

    // --- a proposal

    @Test
    fun `a proposal with the group's own admins is put to the member, who reads it`() = runBlocking {
        val session = proposeAtlas()
        assertAsked(signer, session.id)
        val notes = ConfederationRefusal.notes(signer.db, agora.roomId, session.id, signer.publicKey, signer.db.frostSigningSessionDao().getItems(session.id, signer.publicKey).map { Event.fromJson(it.unsignedEventJson) })
        assertTrue(notes.any { it.startsWith("Groups: This group, Polis, Ekklesia") }, "$notes")
        assertTrue(notes.any { it.contains("to the admins of Polis, Ekklesia") }, "$notes")
    }

    @Test
    fun `a member who is not an admin cannot propose`() = runBlocking<Unit> {
        agora.harness.admins = agora.members.drop(1).toSet()
        assertFailsWith<IllegalStateException> { proposeAtlas() }
    }

    @Test
    fun `admins who change before approval make approval a decline`() = runBlocking {
        val session = proposeAtlas()
        assertAsked(signer, session.id)

        agora.harness.admins = agora.members.take(2).toSet()
        FrostSigningManager.approve(signer.db, signer.room(), session.id, signer.publicKey)
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.ADMINS)
    }

    @Test
    fun `an expired proposal is declined`() = runBlocking {
        val session = proposeAtlas(createdAt = now - 100, expiresAt = now - 50)
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.EXPIRY)
    }

    /** A statement's seals built by hand, so one thing about them can be wrong. */
    private suspend fun proposeBuilt(
        rumor: Event,
        recipients: suspend () -> List<InboxReplies.Recipient> = { listOf(polis.roomId, ekklesia.roomId).sorted().map { InboxReplies.recipientOf(proposer.db, it) } },
        tamper: (InboxReplies.Built, ByteArray) -> InboxReplies.Built = { built, _ -> built },
    ): FrostSigningSession {
        val key = assertNotNull(ConfederationManager.announcedInboxKey(proposer.db, agora.roomId, proposer.publicKey))
        val secret = key.secretKey!!.hexToByteArray()
        val built = tamper(InboxReplies.sealRumor(agora.roomId, rumor, recipients(), secret, key.generation), secret)
        val session = ConfederationManager.proposeSealed(proposer.db, proposer.room(), proposer.publicKey, rumor, built, secret, null)
        agora.harness.pump()
        return session
    }

    private fun rumor(admins: Collection<HexKey> = agora.members) = ConfederationStatements.proposal(
        agora.roomId, listOf(polis.roomId, ekklesia.roomId), 2, "Atlas", "ab".repeat(32), now + 1000,
        ConfederationAdminList.ofV2(null, agora.roomId, 2, admins)!!, now,
    )

    @Test
    fun `an admin list that is not this group's is declined`() = runBlocking {
        val stranger = ConfederationStatementFixture.npub(77)
        val session = proposeBuilt(rumor(agora.members + stranger))
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.ADMINS)
    }

    @Test
    fun `seals that do not all hold the statement are declined`() = runBlocking {
        val other = rumor().let { ConfederationStatements.proposal(agora.roomId, listOf(polis.roomId, ekklesia.roomId), 2, "Another", "cd".repeat(32), now + 1000, ConfederationAdminList.ofV2(null, agora.roomId, 2, agora.members)!!, now) }
        val session = proposeBuilt(rumor()) { built, secret ->
            // Ekklesia's copy says something else.
            val index = built.manifest.seals.indexOfFirst { it.recipient == ekklesia.roomId }
            val swapped = InboxSeal.template(other, secret, built.manifest.seals[index].key, built.seals[index].createdAt)
            built.copy(seals = built.seals.toMutableList().also { it[index] = swapped })
        }
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.SEALS)
    }

    @Test
    fun `a seal to a key the group did not announce is declined`() = runBlocking {
        val session = proposeBuilt(rumor(), recipients = {
            listOf(polis.roomId, ekklesia.roomId).sorted().map { group ->
                val real = InboxReplies.recipientOf(proposer.db, group)
                if (group == polis.roomId) real.copy(encryptionKey = InboxWire.publicKeyOf(ByteArray(32) { 7 })) else real
            }
        })
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.SEALS)
    }

    @Test
    fun `a share-holder without the inbox key cannot read it, and says so`() = runBlocking {
        signer.db.inboxKeyDao().wipeKeys(agora.roomId, signer.publicKey, Clock.System.now())
        val session = proposeAtlas()
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.CANNOT_READ)
    }

    @Test
    fun `a statement as a public event is declined`() = runBlocking {
        val session = FrostSigningManager.proposeSigningBatch(
            proposer.db, proposer.room(), proposer.publicKey,
            events = listOf(EventTemplate<Event>(now, ConfederationKinds.PROPOSAL, rumor().tags, rumor().content)),
        )
        agora.harness.pump()
        assertDeclined(signer, agora.roomId, session.id, ConfederationRefusal.PUBLIC)
    }

    @Test
    fun `a resent proposal carries its statement and its manifest again`() = runBlocking {
        val session = proposeAtlas()
        val tags = ConfederationRefusal.carriedTagsFor(proposer.db, session.id, proposer.publicKey) + InboxRefusal.carriedTagsFor(proposer.db, session.id)
        assertEquals(1, tags.count { it[0] == ConfederationRefusal.RUMOR_TAG })
        assertEquals(1, tags.count { it[0] == InboxReplyManifest.TAG_NAME })
    }

    // --- answers

    private suspend fun atlas(): HexKey {
        network.signed(agora) { proposeAtlas().id }
        return agora.devices[0].db.confederationDao().getProposals().single().id
    }

    private suspend fun answerOn(group: ConfederationTestGroups.Group, propose: suspend (GroupInboxHarness.Device) -> FrostSigningSession): String {
        val session = propose(group.devices[0])
        group.harness.pump()
        return session.id
    }

    @Test
    fun `an acceptance is put to the member`() = runBlocking {
        val proposalId = atlas()
        val sessionId = answerOn(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId) }
        assertAsked(polis.devices[1], sessionId)
    }

    @Test
    fun `a second answer from the same group is declined`() = runBlocking {
        val proposalId = atlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        val sessionId = answerOn(polis) { ConfederationManager.proposeRejection(it.db, it.room(), it.publicKey, proposalId) }
        assertDeclined(polis.devices[1], polis.roomId, sessionId, ConfederationRefusal.ANSWERED)
    }

    @Test
    fun `an answer to a proposal another group has rejected is declined`() = runBlocking {
        val proposalId = atlas()
        network.signed(polis) { ConfederationManager.proposeRejection(it.db, it.room(), it.publicKey, proposalId).id }
        val sessionId = answerOn(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId) }
        assertDeclined(ekklesia.devices[1], ekklesia.roomId, sessionId, ConfederationRefusal.CLOSED)
    }

    @Test
    fun `only the proposing group can withdraw`() = runBlocking {
        val proposalId = atlas()
        val sessionId = answerOn(polis) { ConfederationManager.proposeWithdrawal(it.db, it.room(), it.publicKey, proposalId) }
        assertDeclined(polis.devices[1], polis.roomId, sessionId, ConfederationRefusal.NOT_PROPOSER)
    }

    @Test
    fun `the proposing group withdraws, and every group hears it`() = runBlocking {
        val proposalId = atlas()
        network.signed(agora) { ConfederationManager.proposeWithdrawal(it.db, it.room(), it.publicKey, proposalId).id }
        network.everyDevice.forEach {
            assertEquals(mobi.giza.compose.nostr.confederation.ConfederationProposalState.WITHDRAWN, ConfederationManager.status(it.db, proposalId)?.state)
        }
    }
}
