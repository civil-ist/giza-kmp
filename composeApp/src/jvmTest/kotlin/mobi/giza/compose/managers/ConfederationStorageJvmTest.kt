package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.managers.ConfederationTestGroups.key
import mobi.giza.compose.managers.ConfederationTestGroups.npub
import mobi.giza.compose.nostr.confederation.ConfederationProposalState

/** Filing the confederation's events, and reading a proposal's state back (docs/confederation.md, Phase 4). */
class ConfederationStorageJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() = db.close()

    private val agora = key(1)
    private val polis = key(2)
    private val ekklesia = key(3)
    private val groups = listOf(npub(1), npub(2), npub(3))
    private val coordinator = npub(9)
    private val admins = listOf(npub(21), npub(22), npub(23))

    private val proposal = ConfederationTestGroups.proposal(agora, groups, coordinator)

    @Test
    fun `a proposal is filed once, under every group it names`() = runBlocking {
        assertTrue(ConfederationManager.record(db, proposal))
        assertFalse(ConfederationManager.record(db, proposal), "a relay's second copy is the same event")

        groups.forEach { group ->
            assertEquals(listOf(proposal.id), db.confederationDao().getProposalsNaming(group).map { it.id })
        }
        assertEquals(emptyList(), db.confederationDao().getProposalsNaming(npub(4)))
    }

    @Test
    fun `an event that does not verify as its author's is not filed`() = runBlocking {
        val forged = Event(proposal.id, npub(2), proposal.createdAt, proposal.kind, proposal.tags, proposal.content, proposal.sig)
        assertFalse(ConfederationManager.record(db, forged))
        val tampered = Event(proposal.id, proposal.pubKey, proposal.createdAt, proposal.kind, proposal.tags, proposal.content + ".", proposal.sig)
        assertFalse(ConfederationManager.record(db, tampered))
        assertNull(db.confederationDao().getEvent(proposal.id))
    }

    @Test
    fun `a signed event that is not well formed is not filed`() = runBlocking {
        val oneGroup = ConfederationTestGroups.proposal(agora, listOf(npub(1)), coordinator)
        assertFalse(ConfederationManager.record(db, oneGroup))
    }

    @Test
    fun `the state is read from what is filed`() = runBlocking {
        ConfederationManager.record(db, proposal)
        val now = ConfederationTestGroups.CREATED_AT + 100
        assertEquals(ConfederationProposalState.OPEN, ConfederationManager.status(db, proposal.id, now)?.state)

        ConfederationManager.record(db, ConfederationTestGroups.acceptance(agora, proposal, admins))
        ConfederationManager.record(db, ConfederationTestGroups.acceptance(polis, proposal, admins))
        assertEquals(listOf(npub(3)), ConfederationManager.status(db, proposal.id, now)?.waitingOn)

        ConfederationManager.record(db, ConfederationTestGroups.acceptance(ekklesia, proposal, admins))
        assertEquals(ConfederationProposalState.ACCEPTED, ConfederationManager.status(db, proposal.id, now)?.state)
        assertEquals(4, db.confederationDao().observeEventsForProposal(proposal.id).first().size)
    }

    @Test
    fun `an answer that arrives before its proposal waits for it`() = runBlocking {
        assertTrue(ConfederationManager.record(db, ConfederationTestGroups.rejection(polis, proposal)))
        assertNull(ConfederationManager.status(db, proposal.id), "nothing to answer yet")

        ConfederationManager.record(db, proposal)
        assertEquals(ConfederationProposalState.REJECTED, ConfederationManager.status(db, proposal.id)?.state)
    }

    private fun session(coordinator: String, user: String) = FrostSigningSession(
        id = "s".repeat(64),
        chatRoomId = npub(1),
        coordinatorPublicKey = coordinator,
        userPublicKey = user,
        dkgSessionId = "k".repeat(64),
        threshold = 2,
        participantCount = 3,
        signerId = 1,
        derivationPath = null,
        subject = FrostSigningSubject.EVENTS,
    )

    @Test
    fun `what the group signed is filed, and owed to relays by the device that proposed it`() = runBlocking {
        ConfederationManager.onSigned(db, session(coordinator = coordinator, user = coordinator), listOf(proposal))
        val owed = db.confederationDao().observeUnpublished().first()
        assertEquals(listOf(proposal.id), owed.map { it.id })
        assertEquals("s".repeat(64), owed.single().ownSessionId)

        db.confederationDao().markPublished(proposal.id, kotlin.time.Clock.System.now())
        assertEquals(emptyList(), db.confederationDao().observeUnpublished().first())
    }

    @Test
    fun `on a device that only signed, it is filed and owed to nobody`() = runBlocking {
        ConfederationManager.onSigned(db, session(coordinator = coordinator, user = npub(10)), listOf(proposal))
        assertEquals(proposal.id, db.confederationDao().getEvent(proposal.id)?.id)
        assertEquals(emptyList(), db.confederationDao().observeUnpublished().first())
    }
}
