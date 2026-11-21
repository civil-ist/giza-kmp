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
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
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

    private suspend fun room(group: String) {
        val eventId = "e".repeat(64)
        db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = coordinator, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = coordinator, nostrEventId = eventId))
        db.chatRoomDao().upsert(ChatRoom(id = group, userPublicKey = coordinator, subject = "#Polis", description = null, mlsGroupState = "state"))
    }

    private suspend fun lines(group: String) = db.chatMessageDao().getChatMessagesByChatRoomId(group)
        .map { it.chatMessage }
        .filter { it.messageType in ChatMessage.CONFEDERATION_TYPES }
        .sortedBy { it.createdAt }

    @Test
    fun `an invitation and its answers are lines in the invited room, once each`() = runBlocking {
        room(npub(2))
        ConfederationManager.record(db, proposal)
        ConfederationManager.record(db, proposal)
        ConfederationManager.record(db, ConfederationTestGroups.acceptance(polis, proposal, admins))

        val written = lines(npub(2))
        assertEquals(
            listOf(ChatMessage.TYPE_CONFEDERATION_PROPOSED, ChatMessage.TYPE_CONFEDERATION_ACCEPTED),
            written.map { it.messageType },
            "a redelivered proposal writes no second line",
        )
        assertTrue(written[0].content.endsWith("invited this group to a confederation, Atlas"))
        assertEquals("This group accepted the confederation Atlas", written[1].content)
    }

    @Test
    fun `a room the proposal does not name gets no line`() = runBlocking {
        room(npub(4))
        ConfederationManager.record(db, proposal)
        assertEquals(emptyList(), lines(npub(4)))
    }

    @Test
    fun `an answer filed before its proposal gets its line when the proposal comes`() = runBlocking {
        room(npub(2))
        ConfederationManager.record(db, ConfederationTestGroups.acceptance(agora, proposal, admins))
        assertEquals(emptyList(), lines(npub(2)))

        ConfederationManager.record(db, proposal)
        assertEquals(
            listOf(ChatMessage.TYPE_CONFEDERATION_PROPOSED, ChatMessage.TYPE_CONFEDERATION_ACCEPTED),
            lines(npub(2)).map { it.messageType },
        )
    }

    @Test
    fun `an admin of two groups is counted twice, and said so`() = runBlocking {
        val shared = npub(21)
        listOf(proposal,
            ConfederationTestGroups.acceptance(agora, proposal, admins),
            ConfederationTestGroups.acceptance(polis, proposal, listOf(shared, npub(31), npub(32))),
            ConfederationTestGroups.acceptance(ekklesia, proposal, listOf(npub(41), npub(42), npub(43))),
        ).forEach { ConfederationManager.record(db, it) }

        val outcome = kotlin.test.assertNotNull(ConfederationManager.outcome(db, proposal.id, key(9)))
        assertEquals(9, outcome.roleCount)
        assertEquals(listOf(npub(1), npub(2)), outcome.overlaps[shared])
        assertTrue(outcome.notes.any { it.contains("would hold a key for each") })
    }
}
