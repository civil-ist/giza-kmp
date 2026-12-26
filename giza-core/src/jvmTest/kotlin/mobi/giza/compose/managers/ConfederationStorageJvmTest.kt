package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.ConfederationCeremonyIngressLimits
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCarry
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
        assertEquals(ConfederationProposalState.REJECTED, ConfederationManager.status(db, proposal.id, ConfederationStatementFixture.CREATED_AT + 100)?.state)
    }

    @Test
    fun `an answer from outside the proposal is rejected once the proposal is held`() = runBlocking {
        file(agora, proposal)
        val answer = ConfederationStatementFixture.rejection(key(4), proposal)
        assertFalse(file(key(4), answer))
        assertNull(db.confederationDao().getEvent(answer.id))
        assertEquals(ConfederationProposalState.OPEN, ConfederationManager.status(db, proposal.id, ConfederationStatementFixture.CREATED_AT + 100)?.state)
    }

    @Test
    fun `an outside answer held before its proposal never counts or gets a line`() = runBlocking {
        room(npub(2))
        val answer = ConfederationStatementFixture.rejection(key(4), proposal)
        assertTrue(file(key(4), answer))
        file(agora, proposal)
        assertEquals(ConfederationProposalState.OPEN, ConfederationManager.status(db, proposal.id, ConfederationStatementFixture.CREATED_AT + 100)?.state)
        assertEquals(listOf(ChatMessage.TYPE_CONFEDERATION_PROPOSED), lines(npub(2)).map { it.messageType })
    }

    private suspend fun room(group: String) {
        val eventId = "e".repeat(64)
        val owner = npub(9)
        db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = owner, nostrEventId = eventId))
        // `&Polis` on purpose: the legacy stored mark, which a room keeps until v55 runs and is
        // drawn the same as a bare name (docs/group-name-braces.md).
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
        assertTrue(written[0].content.endsWith("invited this group to a confederation, {{Atlas}}"))
        assertEquals("This group accepted the confederation {{Atlas}}", written[1].content)
    }

    @Test
    fun `a group with no profile is named in a line by its room's name, drawn in braces`() = runBlocking {
        // `&Polis` on purpose: a room stored under the old mark is drawn the same as one
        // stored bare (docs/group-name-braces.md, D3).
        room(npub(2))

        assertEquals("{Polis}", ConfederationManager.nameOf(db, npub(2)))
        assertEquals("This group", ConfederationManager.nameOf(db, npub(2), inRoom = npub(2)))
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

    // ---- docs/confederation-dkg-inboxes.md, Phase 2: what a ceremony hears -------------------

    private fun heard(id: Char, session: Char, at: kotlin.time.Instant) = mobi.giza.compose.database.model.ConfederationCeremonyHeard(
        id = id.toString().repeat(64), proposalId = proposal.id, sessionId = session.toString().repeat(64),
        kind = mobi.giza.compose.nostr.confederation.ConfederationRitualEvents.HOST_KEYS, pubKey = npub(21), eventJson = "{}", heardAt = at,
    )

    @Test
    fun `a ceremony's heard messages stay while it runs, and go once it ends or is long unclaimed`() = runBlocking<Unit> {
        val dao = db.confederationCeremonyDao()
        fun ceremony(id: Char, stage: mobi.giza.compose.database.model.ConfederationCeremonyStage) = mobi.giza.compose.database.model.ConfederationCeremony(
            id = id.toString().repeat(64), proposalId = proposal.id, userPublicKey = npub(21), basisJson = "{}", stage = stage,
        )
        dao.upsert(ceremony('1', mobi.giza.compose.database.model.ConfederationCeremonyStage.DEALING))
        dao.upsert(ceremony('2', mobi.giza.compose.database.model.ConfederationCeremonyStage.FAILED))

        val now = kotlin.time.Instant.fromEpochSeconds(1_800_000_000)
        val old = now - with(kotlin.time.Duration) { (mobi.giza.compose.nostr.DisappearingMessages.CEREMONY_FLOOR + 3_600).seconds }
        dao.insertCeremonyHeard(heard('a', '1', old))
        dao.insertCeremonyHeard(heard('b', '2', now))
        dao.insertCeremonyHeard(heard('c', '3', old))
        dao.insertCeremonyHeard(heard('d', '4', now))
        assertEquals(-1L, dao.insertCeremonyHeard(heard('a', '1', now)), "a repeat changes nothing")

        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now = now)
        kotlin.test.assertNotNull(dao.getCeremonyHeardForSession("1".repeat(64)).singleOrNull(), "its ceremony is still running, however old")
        assertEquals(emptyList(), dao.getCeremonyHeardForSession("2".repeat(64)), "its ceremony has ended")
        assertEquals(emptyList(), dao.getCeremonyHeardForSession("3".repeat(64)), "no ceremony here claimed it within the floor")
        kotlin.test.assertNotNull(dao.getCeremonyHeardForSession("4".repeat(64)).singleOrNull(), "no ceremony yet, but recent: its owner may still join")
        assertEquals(2, dao.getCeremonyHeardForProposal(proposal.id).size)
    }

    @Test
    fun `heard row budgets are per proposal and global, preserve early messages, and ignore duplicates`() = runBlocking<Unit> {
        val dao = db.confederationCeremonyDao()
        val limits = ConfederationCeremonyIngressLimits(proposalRows = 2, proposalBytes = 100, globalRows = 3, globalBytes = 100)
        val now = Instant.fromEpochSeconds(2_000_000_000)
        val otherProposal = "9".repeat(64)
        fun row(id: Char, proposalId: String = proposal.id, at: Instant) = heard(id, id, at).copy(proposalId = proposalId)

        assertTrue(dao.insertCeremonyHeard(row('a', at = now), limits) > 0)
        assertTrue(dao.insertCeremonyHeard(row('b', at = now + 1.seconds), limits) > 0)
        assertEquals(-1L, dao.insertCeremonyHeard(row('c', at = now + 2.seconds), limits))
        assertEquals(setOf("a".repeat(64), "b".repeat(64)), dao.getCeremonyHeardForProposal(proposal.id).map { it.id }.toSet())
        assertEquals(2, dao.ceremonyHeardProposalCount(proposal.id))

        assertEquals(-1L, dao.insertCeremonyHeard(row('a', at = now + 3.seconds).copy(eventJson = "é".repeat(100)), limits))
        assertEquals(setOf("a".repeat(64), "b".repeat(64)), dao.getCeremonyHeardForProposal(proposal.id).map { it.id }.toSet())

        assertTrue(dao.insertCeremonyHeard(row('d', otherProposal, now + 3.seconds), limits) > 0)
        assertEquals(-1L, dao.insertCeremonyHeard(row('e', otherProposal, now + 4.seconds), limits))
        assertEquals(3, dao.ceremonyHeardGlobalCount())
        assertNotNull(dao.getCeremonyHeard("a".repeat(64)))
        assertNotNull(dao.getCeremonyHeard("d".repeat(64)))
    }

    @Test
    fun `heard byte budgets count UTF-8 and reject an individually oversized row`() = runBlocking<Unit> {
        val dao = db.confederationCeremonyDao()
        val limits = ConfederationCeremonyIngressLimits(proposalRows = 10, proposalBytes = 5, globalRows = 10, globalBytes = 10)
        val now = Instant.fromEpochSeconds(2_000_000_000)
        val otherProposal = "9".repeat(64)

        assertEquals(-1L, dao.insertCeremonyHeard(heard('x', 'x', now).copy(eventJson = "ééé"), limits))
        assertTrue(dao.insertCeremonyHeard(heard('a', 'a', now).copy(eventJson = "éé"), limits) > 0)
        assertEquals(-1L, dao.insertCeremonyHeard(heard('b', 'b', now + 1.seconds).copy(eventJson = "éé"), limits))
        assertEquals(4L, dao.ceremonyHeardProposalBytes(proposal.id))
        assertTrue(dao.insertCeremonyHeard(heard('c', 'c', now + 2.seconds).copy(proposalId = otherProposal, eventJson = "éé"), limits) > 0)
        assertEquals(-1L, dao.insertCeremonyHeard(heard('d', 'd', now + 3.seconds).copy(proposalId = "8".repeat(64), eventJson = "éé"), limits))
        assertEquals(8L, dao.ceremonyHeardGlobalBytes())
        assertNotNull(dao.getCeremonyHeard("a".repeat(64)))
    }

    @Test
    fun `heard and carry eviction prefer terminal and newer unresolved rows over running and early work`() = runBlocking {
        val dao = db.confederationCeremonyDao()
        val limits = ConfederationCeremonyIngressLimits(proposalRows = 2, proposalBytes = 100, globalRows = 2, globalBytes = 100)
        val now = Instant.fromEpochSeconds(2_000_000_000)
        fun ceremony(id: Char, stage: mobi.giza.compose.database.model.ConfederationCeremonyStage) = mobi.giza.compose.database.model.ConfederationCeremony(
            id = id.toString().repeat(64), proposalId = proposal.id, userPublicKey = npub(21), basisJson = "{}", stage = stage,
        )
        dao.upsert(ceremony('1', mobi.giza.compose.database.model.ConfederationCeremonyStage.DEALING))
        dao.upsert(ceremony('2', mobi.giza.compose.database.model.ConfederationCeremonyStage.FAILED))
        dao.upsert(ceremony('3', mobi.giza.compose.database.model.ConfederationCeremonyStage.DEALING))
        dao.upsert(ceremony('4', mobi.giza.compose.database.model.ConfederationCeremonyStage.DEALING))

        assertTrue(dao.insertCeremonyHeard(heard('a', '1', now), limits) > 0)
        assertTrue(dao.insertCeremonyHeard(heard('b', '2', now + 1.seconds), limits) > 0)
        assertTrue(dao.insertCeremonyHeard(heard('c', 'c', now + 2.seconds), limits) > 0)
        assertNull(dao.getCeremonyHeard("b".repeat(64)), "the terminal ceremony is evicted first")
        assertEquals(-1L, dao.insertCeremonyHeard(heard('d', 'd', now + 3.seconds), limits))
        assertNotNull(dao.getCeremonyHeard("c".repeat(64)), "the earlier unresolved row wins over newer work")
        assertTrue(dao.insertCeremonyHeard(heard('e', '3', now + 4.seconds), limits) > 0)
        assertNull(dao.getCeremonyHeard("c".repeat(64)), "unresolved work goes before a running ceremony")
        assertEquals(-1L, dao.insertCeremonyHeard(heard('f', '4', now + 5.seconds), limits))
        assertEquals(setOf("a".repeat(64), "e".repeat(64)), dao.getCeremonyHeardForProposal(proposal.id).map { it.id }.toSet())

        dao.getCeremonyHeardForProposal(proposal.id).forEach { dao.deleteCeremonyHeard(it.id) }
        val carryProposal = "8".repeat(64)
        fun carry(id: Char, at: Instant, done: Boolean = false, scope: String = ConfederationCarry.CEREMONY) = ConfederationCarry(
            eventId = id.toString().repeat(64), groupRoomId = groups[0], direction = ConfederationCarry.OUT,
            confederationId = carryProposal, eventJson = "{}", dueAt = at, doneAt = if (done) at else null, scope = scope,
        )
        assertTrue(dao.insertCarry(carry('a', now), limits) > 0)
        assertTrue(dao.insertCarry(carry('b', now + 1.seconds, done = true), limits) > 0)
        assertTrue(dao.insertCarry(carry('c', now + 2.seconds), limits) > 0)
        assertNull(dao.getCarry("b".repeat(64), groups[0], ConfederationCarry.OUT), "completed work is evicted first")
        assertEquals(-1L, dao.insertCarry(carry('d', now + 3.seconds), limits))
        assertNotNull(dao.getCarry("a".repeat(64), groups[0], ConfederationCarry.OUT), "the earliest pending carry stays")
        assertTrue(dao.insertCarry(carry('e', now + 4.seconds, scope = ConfederationCarry.SIGNING), limits) > 0)
        assertEquals(2, dao.carryGlobalCount(), "signing carries do not consume ceremony budgets")
        dao.upsert(
            mobi.giza.compose.database.model.ConfederationCeremony(
                id = "r".repeat(64), proposalId = carryProposal, userPublicKey = npub(21), basisJson = "{}",
                stage = mobi.giza.compose.database.model.ConfederationCeremonyStage.DEALING,
            )
        )
        assertEquals(-1L, dao.insertCarry(carry('f', now + 5.seconds), limits))
        assertEquals(setOf("a".repeat(64), "c".repeat(64)), dao.getCarries(groups[0]).filter { it.scope == ConfederationCarry.CEREMONY }.map { it.eventId }.toSet())
    }

    @Test
    fun `carry retention applies the signing and ceremony floors independently`() = runBlocking<Unit> {
        val dao = db.confederationCeremonyDao()
        val now = Instant.fromEpochSeconds(2_000_000_000)
        val doneAt = now - (mobi.giza.compose.nostr.DisappearingMessages.SIGNING_FLOOR + 3_600).seconds
        listOf(ConfederationCarry.SIGNING, ConfederationCarry.CEREMONY).forEachIndexed { index, scope ->
            dao.insertCarry(
                ConfederationCarry(
                    eventId = (index + 1).toString().repeat(64), groupRoomId = groups[0], direction = ConfederationCarry.OUT,
                    confederationId = proposal.id, eventJson = "", dueAt = doneAt, doneAt = doneAt, scope = scope,
                )
            )
        }
        DisappearingMessageSweeper.sweep(db, ProtocolRetention, now)
        assertNull(dao.getCarry("1".repeat(64), groups[0], ConfederationCarry.OUT))
        assertNotNull(dao.getCarry("2".repeat(64), groups[0], ConfederationCarry.OUT))
    }

    private fun signedAnnouncement(groupKey: fr.acinq.bitcoin.PrivateKey, inboxKeyHex: String, createdAt: Long): Event {
        val pubKey = groupKey.xOnlyPublicKey().value.toHex()
        val template = InboxAnnouncement.keyTemplate(inboxKeyHex, createdAt)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        val sig = Nip01Crypto.sign(id.hexToByteArray(), groupKey.value.toByteArray()).toHex()
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, sig)
    }

    private fun signedRelays(groupKey: fr.acinq.bitcoin.PrivateKey, relay: String, createdAt: Long): Event {
        val pubKey = groupKey.xOnlyPublicKey().value.toHex()
        val template = InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl(relay)), createdAt)
        val id = EventHasher.hashId(pubKey, template.createdAt, template.kind, template.tags, template.content)
        val sig = Nip01Crypto.sign(id.hexToByteArray(), groupKey.value.toByteArray()).toHex()
        return Event(id, pubKey, template.createdAt, template.kind, template.tags, template.content, sig)
    }

    @Test
    fun `InboxReplies recipientOf prefers newer verified GroupSignedEvent 10044 over stale NostrEvent`() = runBlocking {
        room(npub(1))
        val gen0Key = npub(91)
        val gen1Key = npub(92)
        val old10044 = signedAnnouncement(agora, gen0Key, createdAt = 1_795_400_000)
        val new10044 = signedAnnouncement(agora, gen1Key, createdAt = 1_795_500_000)

        db.nostrEventDao().upsert(NostrEvent.fromEvent(old10044)!!)
        assertEquals(gen0Key, InboxReplies.recipientOf(db, npub(1)).encryptionKey)

        db.groupSignedEventDao().upsert(
            GroupSignedEvent(
                id = new10044.id,
                chatRoomId = npub(1),
                publicKey = new10044.pubKey,
                kind = new10044.kind,
                tags = new10044.tags,
                content = new10044.content,
                signature = new10044.sig,
                createdAt = Instant.fromEpochSeconds(new10044.createdAt),
            )
        )
        val recipient = InboxReplies.recipientOf(db, npub(1))
        assertEquals(gen1Key, recipient.encryptionKey, "newer rotated GroupSignedEvent 10044 must override stale NostrEvent")
        assertEquals(new10044.id, recipient.announcement?.id)
    }

    @Test
    fun `InboxReplies recipientOf skips an invalid newest relay announcement`() = runBlocking {
        val valid = signedAnnouncement(agora, npub(91), createdAt = 1_795_400_000)
        val invalidNewest = signedAnnouncement(agora, npub(92), createdAt = 1_795_500_000).let {
            Event(it.id, it.pubKey, it.createdAt, it.kind, it.tags, it.content, valid.sig)
        }
        db.nostrEventDao().upsert(NostrEvent.fromEvent(valid)!!)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = invalidNewest.id,
                pubKey = invalidNewest.pubKey,
                kind = invalidNewest.kind,
                tags = invalidNewest.tags,
                content = invalidNewest.content,
                sig = invalidNewest.sig,
                createdAt = Instant.fromEpochSeconds(invalidNewest.createdAt),
            )
        )

        assertEquals(npub(91), InboxReplies.recipientOf(db, npub(1)).encryptionKey)
    }

    @Test
    fun `InboxReplies recipientOf skips an invalid newest local announcement`() = runBlocking {
        room(npub(1))
        val valid = signedAnnouncement(agora, npub(91), createdAt = 1_795_400_000)
        val invalidNewest = signedAnnouncement(agora, npub(92), createdAt = 1_795_500_000).let {
            Event(it.id, it.pubKey, it.createdAt, it.kind, it.tags, it.content, valid.sig)
        }
        listOf(valid, invalidNewest).forEach { event ->
            db.groupSignedEventDao().upsert(
                GroupSignedEvent(
                    id = event.id,
                    chatRoomId = npub(1),
                    publicKey = event.pubKey,
                    kind = event.kind,
                    tags = event.tags,
                    content = event.content,
                    signature = event.sig,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                )
            )
        }

        assertEquals(npub(91), InboxReplies.recipientOf(db, npub(1)).encryptionKey)
    }

    @Test
    fun `InboxReplies recipientOf breaks equal timestamp ties by event id`() = runBlocking {
        val first = signedAnnouncement(agora, npub(91), createdAt = 1_795_400_000)
        val second = signedAnnouncement(agora, npub(92), createdAt = 1_795_400_000)
        listOf(first, second).forEach { db.nostrEventDao().upsert(NostrEvent.fromEvent(it)!!) }
        val expected = listOf(first, second).minBy { it.id }

        assertEquals(expected.let { InboxAnnouncement.announcedKeyOf(it) }, InboxReplies.recipientOf(db, npub(1)).encryptionKey)
    }

    @Test
    fun `InboxReplies announcedRelaysOf uses the newer relay generation over a stale local one`() = runBlocking {
        room(npub(1))
        val oldLocal = signedRelays(agora, "wss://old.example", createdAt = 1_795_400_000)
        val newRelay = signedRelays(agora, "wss://new.example", createdAt = 1_795_500_000)
        db.groupSignedEventDao().upsert(
            GroupSignedEvent(
                id = oldLocal.id,
                chatRoomId = npub(1),
                publicKey = oldLocal.pubKey,
                kind = oldLocal.kind,
                tags = oldLocal.tags,
                content = oldLocal.content,
                signature = oldLocal.sig,
                createdAt = Instant.fromEpochSeconds(oldLocal.createdAt),
            )
        )
        db.nostrEventDao().upsert(NostrEvent.fromEvent(newRelay)!!)

        assertEquals(listOf("wss://new.example/"), InboxReplies.announcedRelaysOf(db, npub(1)).map { it.url })
    }

    @Test
    fun `askAboutGroups still refreshes relays when an older 10044 is already cached`() = runBlocking {
        val stale10044 = signedAnnouncement(agora, npub(91), createdAt = 1_795_400_000)
        db.nostrEventDao().upsert(NostrEvent.fromEvent(stale10044)!!)
        assertTrue(InboxReplies.hasAnnouncedKey(db, npub(1)))

        file(agora, proposal)
        ConfederationManager.askAboutGroups(db, proposal.id, npub(9))
        val authors = db.synchronizeNostrEventRequestDao().getAll()
            .flatMap { it.synchronizationFilters.flatMap { f -> f.authors.orEmpty().toList() } }
            .toSet()
        assertTrue(npub(1) in authors, "askAboutGroups must still refresh groups with cached 10044 in case of inbox key rotation")
    }
}
