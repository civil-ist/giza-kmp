package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.InboxKeyCeremonyStage
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.inbox.InboxWire

/**
 * The group's inbox key ceremony across devices (docs/group-inbox.md, Phase 4): three admins
 * and a member who is not one, each on their own database, with what each sends handed to the
 * others.
 */
class InboxKeyRitualJvmTest {
    private val harness = GroupInboxHarness(watchers = listOf("dineo"))

    @AfterTest
    fun close() {
        RoomAdmins.override = null
        harness.close()
    }

    private suspend fun group() = listOf("alice", "bob", "carol", "dineo").map { harness.device(it) }

    @Test
    fun `every admin ends with the same secret, and it is the key the ceremony made`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = group()

        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        assertEquals(0, ceremony.generation)
        harness.pump()

        val keys = listOf(alice, bob, carol).map { assertNotNull(it.keys().singleOrNull(), "${it.name} holds the key") }
        assertEquals(1, keys.map { it.secretKey }.distinct().size, "every admin holds one secret")
        keys.forEach { key ->
            assertEquals(InboxKeyState.HELD, key.state, "made, not yet announced")
            assertEquals(key.publicKey, InboxWire.publicKeyOf(assertNotNull(key.secretKey).hexToByteArray()))
            assertNotNull(key.recoveryData)
        }
        listOf(alice, bob, carol).forEach {
            assertEquals(InboxKeyCeremonyStage.COMPLETE, it.ceremony(ceremony.id)?.stage)
            assertEquals(keys.first().publicKey, it.ceremony(ceremony.id)?.inboxPublicKey)
        }

        // The member who is not an admin watched it happen and holds nothing.
        assertEquals(emptyList(), dineo.keys())
        assertEquals(InboxKeyCeremonyStage.COMPLETE, dineo.ceremony(ceremony.id)?.stage)
        assertEquals(1, dineo.lines(setOf(ChatMessage.TYPE_INBOX_KEY_STARTED)).size)
        assertEquals(1, dineo.lines(setOf(ChatMessage.TYPE_INBOX_KEY_COMPLETE)).size)
    }

    @Test
    fun `nobody is asked, and each device says it once`() = runBlocking<Unit> {
        val (alice, bob, carol, _) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        harness.pump() // redelivery changes nothing

        listOf(alice, bob, carol).forEach { device ->
            assertEquals(1, device.lines(setOf(ChatMessage.TYPE_INBOX_KEY_STARTED)).size)
            assertEquals(1, device.lines(setOf(ChatMessage.TYPE_INBOX_KEY_COMPLETE)).size)
            assertEquals(0, device.lines(setOf(ChatMessage.TYPE_INBOX_KEY_FAILED)).size)
        }
    }

    @Test
    fun `a proposal that leaves out an admin fails out loud on every device`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = group()
        // Alice's device does not yet see Carol as an admin; everyone else does.
        harness.admins = setOf(alice.publicKey, bob.publicKey)
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.admins = setOf(alice.publicKey, bob.publicKey, carol.publicKey)
        harness.pump()

        listOf(alice, bob, carol, dineo).forEach { device ->
            val seen = assertNotNull(device.ceremony(ceremony.id))
            assertEquals(InboxKeyCeremonyStage.FAILED, seen.stage, "${device.name} sees it failed")
            assertTrue(seen.failureReason.orEmpty().contains("leaves out 1 admin"), seen.failureReason)
            assertEquals(emptyList(), device.keys())
        }
    }

    @Test
    fun `a proposal that names someone who is not an admin fails out loud`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = group()
        harness.admins = setOf(alice.publicKey, bob.publicKey, carol.publicKey, dineo.publicKey)
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.admins = setOf(alice.publicKey, bob.publicKey, carol.publicKey)
        harness.pump()

        listOf(bob, carol).forEach { device ->
            val seen = assertNotNull(device.ceremony(ceremony.id))
            assertEquals(InboxKeyCeremonyStage.FAILED, seen.stage)
            assertTrue(seen.failureReason.orEmpty().contains("is not an admin"), seen.failureReason)
        }
        assertEquals(emptyList(), dineo.keys())
    }

    @Test
    fun `a ceremony interrupted mid-round finishes when its admins come back`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        // Carol is offline for the first rounds: the rest can go no further than her host key.
        harness.pump(except = setOf(carol))
        assertEquals(emptyList(), alice.keys())
        assertTrue(assertNotNull(alice.ceremony(ceremony.id)).isRunning)

        harness.pump()
        assertEquals(1, alice.keys().size)
        assertEquals(alice.keys().single().publicKey, carol.keys().single().publicKey)
        assertEquals(alice.keys().single().publicKey, bob.keys().single().publicKey)
        assertEquals(emptyList(), dineo.keys())
    }

    @Test
    fun `a message delivered before its proposal is replayed, not lost`() = runBlocking<Unit> {
        val (alice, bob, _, _) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)

        // Bob gets Alice's host key ahead of her proposal.
        val rows = alice.db.marmotInnerEventDao().getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
        val hostKey = rows.single { it.kind == InboxKeyRitualEvents.HOST_KEY }
        val proposal = rows.single { it.kind == InboxKeyRitualEvents.PROPOSAL }
        listOf(hostKey, proposal).forEach { row ->
            bob.db.marmotInnerEventDao().upsert(row)
            bob.received += row.id
            InboxKeyRitualManager.process(
                bob.db, bob.room(),
                com.vitorpamplona.quartz.nip01Core.core.Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, ""),
                bob.publicKey, bob.secret,
            )
        }
        val ceremonyOnBob = assertNotNull(bob.db.inboxKeyDao().getLatestCeremony(harness.roomId, bob.publicKey))
        assertNotNull(bob.db.inboxKeyDao().getMessage(ceremonyOnBob.id, bob.publicKey, alice.publicKey, InboxKeyRitualEvents.HOST_KEY))

        harness.pump()
        assertEquals(alice.keys().single().publicKey, bob.keys().single().publicKey)
    }

    @Test
    fun `an admin can abandon a ceremony, and nobody else can`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump(except = setOf(carol))

        assertTrue(!InboxKeyRitualManager.abandon(dineo.db, dineo.room(), ceremony.id, dineo.publicKey), "a member who is not in it cannot end it")
        assertTrue(InboxKeyRitualManager.abandon(bob.db, bob.room(), ceremony.id, bob.publicKey))
        harness.pump()

        listOf(alice, bob, carol, dineo).forEach {
            assertEquals(InboxKeyCeremonyStage.FAILED, it.ceremony(ceremony.id)?.stage, "${it.name} sees it ended")
            assertEquals(emptyList(), it.keys())
        }
    }

    @Test
    fun `only an admin can start one, one at a time`() = runBlocking<Unit> {
        val (alice, _, _, dineo) = group()

        assertNotNull(InboxKeyRitualManager.refusal(dineo.db, dineo.room(), dineo.publicKey))
        assertFailsWith<IllegalStateException> { InboxKeyRitualManager.propose(dineo.db, dineo.room(), dineo.publicKey, dineo.secret) }

        assertNull(InboxKeyRitualManager.refusal(alice.db, alice.room(), alice.publicKey))
        val first = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        val again = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        assertEquals(first.id, again.id, "a running ceremony is handed back, not doubled")
    }

    @Test
    fun `a second ceremony makes the next generation, and a different key`() = runBlocking<Unit> {
        val (alice, bob, _, _) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val second = InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        assertEquals(1, second.generation)
        harness.pump()

        val keys = alice.keys()
        assertEquals(listOf(1, 0), keys.map { it.generation })
        assertTrue(keys[0].publicKey != keys[1].publicKey)
        assertEquals(bob.keys().map { it.publicKey }, keys.map { it.publicKey })
    }

    @Test
    fun `a remote proposal without admin policy generates no participant material`() = runBlocking<Unit> {
        val (alice, bob, _, _) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        val proposal = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(InboxKeyRitualEvents.PROPOSAL))
            .single()
        RoomAdmins.override = { null }

        InboxKeyRitualManager.process(
            bob.db,
            bob.room(),
            com.vitorpamplona.quartz.nip01Core.core.Event(
                proposal.id,
                proposal.publicKey,
                proposal.createdAt.epochSeconds,
                proposal.kind,
                proposal.tags,
                proposal.content,
                "",
            ),
            bob.publicKey,
            bob.secret,
        )

        assertNull(bob.ceremony(ceremony.id))
        assertEquals(emptyList(), bob.keys())
        assertEquals(emptyList(), bob.db.inboxKeyDao().getMessages(ceremony.id, bob.publicKey))
    }

    @Test
    fun `host keys are bound to the room and come from the nsec alone`() {
        val secret = harness.secrets.getValue("alice")
        val here = InboxKeyRitualManager.deriveHostPublicKey(secret, harness.roomId)
        assertEquals(here, InboxKeyRitualManager.deriveHostPublicKey(secret, harness.roomId))
        assertTrue(here != InboxKeyRitualManager.deriveHostPublicKey(secret, "1".repeat(64)))
        assertTrue(here != ChillDkgRitualManager.deriveHostPublicKey(secret), "not the signing ceremony's host key")
    }

    @Test
    fun `a watcher shareholder with a pending announcement becomes actionable on certificate and cold resume recovers never-requested sessions`() = runBlocking<Unit> {
        val (alice, bob, carol, _) = group()
        RoomAdmins.override = { RoomAdmins(setOf(alice.publicKey, bob.publicKey), governed = false) }
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)

        // Alice and Bob complete the ceremony and propose the FROST key announcement; Carol is not online yet.
        harness.pump(alice, bob)
        val certRow = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(InboxKeyRitualEvents.CERTIFICATE))
            .single()
        val frostProposalRow = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(FrostSigningEvents.PROPOSAL))
            .single()

        // Carol receives the ceremony proposal and pre-certificate messages (no CERTIFICATE yet), then receives the FROST proposal.
        val preCertKinds = listOf(
            InboxKeyRitualEvents.PROPOSAL,
            InboxKeyRitualEvents.HOST_KEY,
            InboxKeyRitualEvents.ROUND_1,
            InboxKeyRitualEvents.COORDINATOR_ROUND_1,
            InboxKeyRitualEvents.ROUND_2,
        )
        val preCertRows = alice.db.marmotInnerEventDao().getByChatRoomAndKinds(harness.roomId, preCertKinds) +
            bob.db.marmotInnerEventDao().getByChatRoomAndKinds(harness.roomId, preCertKinds)
        preCertRows.distinctBy { it.id }.sortedBy { it.kind }.forEach { row ->
            carol.db.marmotInnerEventDao().upsert(row.copy())
            InboxKeyRitualManager.process(
                carol.db, carol.room(),
                Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, ""),
                carol.publicKey, carol.secret,
            )
        }
        assertTrue(assertNotNull(carol.ceremony(ceremony.id)).isRunning)

        // Carol receives the FROST key announcement while her watched ceremony is still running -> Pending with approvalRequestedAt == null.
        carol.db.marmotInnerEventDao().upsert(frostProposalRow.copy())
        val frostProposalEvent = Event(
            frostProposalRow.id, frostProposalRow.publicKey, frostProposalRow.createdAt.epochSeconds,
            frostProposalRow.kind, frostProposalRow.tags, frostProposalRow.content, "",
        )
        FrostSigningManager.processSigningPayload(carol.db, carol.room(), frostProposalEvent, carol.publicKey)
        val sessionId = assertNotNull(FrostSigningEvents.parseSessionId(frostProposalEvent.tags))
        val session = assertNotNull(carol.db.frostSigningSessionDao().getSessionById(sessionId, carol.publicKey))
        assertNull(session.approvalRequestedAt)

        // Cold resume while still running keeps Pending safely.
        FrostSigningManager.resumeAnswered(carol.db, carol.room(), carol.publicKey)
        assertNull(assertNotNull(carol.db.frostSigningSessionDao().getSessionById(session.id, carol.publicKey)).approvalRequestedAt)

        // Delivering CERTIFICATE to watcher Carol marks ceremony COMPLETE AND immediately makes the pending announcement actionable.
        carol.db.marmotInnerEventDao().upsert(certRow.copy())
        InboxKeyRitualManager.process(
            carol.db, carol.room(),
            Event(certRow.id, certRow.publicKey, certRow.createdAt.epochSeconds, certRow.kind, certRow.tags, certRow.content, ""),
            carol.publicKey, carol.secret,
        )
        assertEquals(InboxKeyCeremonyStage.COMPLETE, carol.ceremony(ceremony.id)?.stage)
        val actionable = assertNotNull(carol.db.frostSigningSessionDao().getSessionById(session.id, carol.publicKey))
        assertNotNull(actionable.approvalRequestedAt)

        // Also verify cold resume recovers a never-requested session (approvalRequestedAt == null) once watched key is COMPLETE.
        carol.db.frostSigningSessionDao().upsert(actionable.copy(approvalRequestedAt = null))
        FrostSigningManager.resumeAnswered(carol.db, carol.room(), carol.publicKey)
        val recovered = assertNotNull(carol.db.frostSigningSessionDao().getSessionById(session.id, carol.publicKey))
        assertNotNull(recovered.approvalRequestedAt)
        assertEquals(FrostSigningStage.COLLECTING_NONCES, recovered.stage)
    }
}
