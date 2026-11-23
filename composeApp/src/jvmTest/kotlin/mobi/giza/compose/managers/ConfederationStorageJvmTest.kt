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
import mobi.giza.compose.nostr.confederation.ConfederationProposalState

/**
 * Filing the confederation's statements, and reading a proposal's state back
 * (docs/confederation.md, Phase 4, with docs/confederation-without-coordinator.md's statements).
 */
class ConfederationStorageJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() = db.close()

    private fun key(n: Int) = ConfederationStatementFixture.key(n)
    private fun npub(n: Int) = ConfederationStatementFixture.npub(n)

    private val agora = key(1)
    private val polis = key(2)
    private val ekklesia = key(3)
    private val groups = listOf(npub(1), npub(2), npub(3))
    private val admins = listOf(npub(21), npub(22), npub(23))

    private val proposal = ConfederationStatementFixture.proposal(agora, groups, admins)

    private suspend fun file(by: fr.acinq.bitcoin.PrivateKey, rumor: Event) = ConfederationStatementFixture.file(db, by, rumor)

    @Test
    fun `a proposal is filed once, under every group it names, beside its seal`() = runBlocking {
        assertTrue(file(agora, proposal))
        assertFalse(file(agora, proposal), "a second wrap of it is the same statement")

        groups.forEach { group ->
            assertEquals(listOf(proposal.id), db.confederationDao().getProposalsNaming(group).map { it.id })
        }
        assertEquals(emptyList(), db.confederationDao().getProposalsNaming(npub(4)))
        assertTrue(db.confederationDao().getEvent(proposal.id)!!.sealJson!!.isNotEmpty())
    }

    @Test
    fun `a statement in a seal that is not its author's is not filed`() = runBlocking {
        assertFalse(ConfederationManager.recordStatement(db, proposal, ConfederationStatementFixture.seal(polis, proposal), null), "Polis's seal")
        val seal = ConfederationStatementFixture.seal(agora, proposal)
        val tampered = Event(seal.id, seal.pubKey, seal.createdAt, seal.kind, seal.tags, seal.content + ".", seal.sig)
        assertFalse(ConfederationManager.recordStatement(db, proposal, tampered, null), "a seal that does not verify")
        assertNull(db.confederationDao().getEvent(proposal.id))
    }

    @Test
    fun `a statement that is not well formed is not filed, nor a public one`() = runBlocking {
        val oneGroup = ConfederationStatementFixture.proposal(agora, listOf(npub(1)), admins)
        assertFalse(file(agora, oneGroup))
        assertFalse(ConfederationManager.record(db, proposal), "statements never come in as public events")
    }

    @Test
    fun `the state is read from what is filed`() = runBlocking {
        file(agora, proposal)
        val now = ConfederationStatementFixture.CREATED_AT + 100
        assertEquals(ConfederationProposalState.OPEN, ConfederationManager.status(db, proposal.id, now)?.state)

        file(polis, ConfederationStatementFixture.acceptance(polis, proposal, admins))
        assertEquals(listOf(npub(3)), ConfederationManager.status(db, proposal.id, now)?.waitingOn)

        file(ekklesia, ConfederationStatementFixture.acceptance(ekklesia, proposal, admins))
        assertEquals(ConfederationProposalState.ACCEPTED, ConfederationManager.status(db, proposal.id, now)?.state)
        assertEquals(3, db.confederationDao().observeEventsForProposal(proposal.id).first().size)
    }

    @Test
    fun `an answer that arrives before its proposal waits for it`() = runBlocking {
        assertTrue(file(polis, ConfederationStatementFixture.rejection(polis, proposal)))
        assertNull(ConfederationManager.status(db, proposal.id), "nothing to answer yet")

        file(agora, proposal)
        assertEquals(ConfederationProposalState.REJECTED, ConfederationManager.status(db, proposal.id)?.state)
    }

    private suspend fun room(group: String) {
        val eventId = "e".repeat(64)
        val owner = npub(9)
        db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = owner, nostrEventId = eventId))
        db.chatRoomDao().upsert(ChatRoom(id = group, userPublicKey = owner, subject = "&Polis", description = null, mlsGroupState = "state"))
    }

    private suspend fun lines(group: String) = db.chatMessageDao().getChatMessagesByChatRoomId(group)
        .map { it.chatMessage }
        .filter { it.messageType in ChatMessage.CONFEDERATION_TYPES }
        .sortedBy { it.createdAt }

    @Test
    fun `an invitation and its answers are lines in the invited room, once each`() = runBlocking {
        room(npub(2))
        file(agora, proposal)
        file(agora, proposal)
        file(polis, ConfederationStatementFixture.acceptance(polis, proposal, admins))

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
        file(agora, proposal)
        assertEquals(emptyList(), lines(npub(4)))
    }

    @Test
    fun `an answer filed before its proposal gets its line when the proposal comes`() = runBlocking {
        room(npub(2))
        file(ekklesia, ConfederationStatementFixture.acceptance(ekklesia, proposal, admins))
        assertEquals(emptyList(), lines(npub(2)))

        file(agora, proposal)
        assertEquals(
            listOf(ChatMessage.TYPE_CONFEDERATION_PROPOSED, ChatMessage.TYPE_CONFEDERATION_ACCEPTED),
            lines(npub(2)).map { it.messageType },
        )
    }

    @Test
    fun `a proposal heard from an inbox asks the relays about every group's inbox it has not heard`() = runBlocking {
        file(agora, proposal)
        ConfederationManager.askAboutGroups(db, proposal.id, npub(9))
        val asked = db.synchronizeNostrEventRequestDao().getAll()
        val authors = asked.flatMap { it.synchronizationFilters.flatMap { f -> f.authors.orEmpty().toList() } }.toSet()
        assertEquals(groups.toSet(), authors)
        asked.forEach { request ->
            assertEquals(listOf(0, 10044, 10050), request.synchronizationFilters.single().kinds!!.toList())
            assertEquals(npub(9), request.ownerPublicKey)
        }
    }

    @Test
    fun `an admin of two groups is counted twice, and said so, on any device`() = runBlocking {
        val shared = npub(21)
        file(agora, proposal)
        file(polis, ConfederationStatementFixture.acceptance(polis, proposal, listOf(shared, npub(31), npub(32))))
        file(ekklesia, ConfederationStatementFixture.acceptance(ekklesia, proposal, listOf(npub(41), npub(42), npub(43))))

        val outcome = kotlin.test.assertNotNull(ConfederationManager.outcome(db, proposal.id))
        assertEquals(9, outcome.roleCount)
        assertEquals(listOf(npub(1), npub(2)), outcome.overlaps[shared])
        assertTrue(outcome.notes.any { it.contains("would hold a key for each") })
    }
}
