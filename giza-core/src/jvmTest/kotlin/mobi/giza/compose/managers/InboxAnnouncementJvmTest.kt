package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.text.ProposedEvent

/**
 * The group announcing its inbox (docs/group-inbox.md, Phase 5): the first announcement is asked,
 * a rotation's is vouched for, a wrong one is declined out loud, and the device that asked owes
 * what was signed to relays.
 */
class InboxAnnouncementJvmTest {
    private val harness = GroupInboxHarness()

    @AfterTest
    fun close() = harness.close()

    private suspend fun group() = listOf("alice", "bob", "carol").map { harness.device(it) }

    private val now get() = Clock.System.now().epochSeconds

    private fun signedAsGroup(template: EventTemplate<Event>): Event = GroupFixtures.signedAsRoom(
        harness.keyMaterial,
        template.kind,
        template.tags,
        template.content,
        template.createdAt,
    )

    private suspend fun GroupInboxHarness.Device.storeAnnouncement(event: Event, local: Boolean = false) {
        if (local) {
            db.groupSignedEventDao().upsert(GroupSignedEvent.fromEvent(event, harness.roomId))
        } else {
            db.nostrEventDao().upsert(assertNotNull(NostrEvent.fromEvent(event)))
        }
    }

    private suspend fun GroupInboxHarness.Device.sessions(): List<FrostSigningSession> =
        db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, publicKey)

    private suspend fun GroupInboxHarness.Device.events(session: FrostSigningSession): List<Event> =
        db.frostSigningSessionDao().getItems(session.id, publicKey).map { Event.fromJson(it.unsignedEventJson) }

    private suspend fun GroupInboxHarness.Device.awaiting(session: FrostSigningSession): Boolean {
        val current = assertNotNull(db.frostSigningSessionDao().getSessionById(session.id, publicKey))
        return FrostSigningManager.isAwaitingApproval(current, db.frostSigningSessionDao().getItems(session.id, publicKey))
    }

    private suspend fun deliver(row: MarmotInnerEvent, to: GroupInboxHarness.Device) {
        check(to.received.add(row.id))
        to.db.marmotInnerEventDao().upsert(row.copy())
        val event = Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, "")
        when {
            FrostSigningEvents.isFrostSigningKind(row.kind) ->
                FrostSigningManager.processSigningPayload(to.db, to.room(), event, to.publicKey)
            InboxKeyRitualEvents.isInboxKeyKind(row.kind) ->
                InboxKeyRitualManager.process(to.db, to.room(), event, to.publicKey, to.secret)
        }
    }

    /** Makes the first key and has Bob approve its announcement. */
    private suspend fun announced(alice: GroupInboxHarness.Device, bob: GroupInboxHarness.Device): FrostSigningSession {
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val session = alice.sessions().single()
        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)
        harness.pump()
        return session
    }

    @Test
    fun `the first key's announcement is the group deciding to have an inbox, and is asked`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()

        val session = alice.sessions().single()
        val kinds = alice.events(session).map { it.kind }
        assertEquals(listOf(10044, 10050), kinds, "the key and where mail goes, in one batch")
        assertEquals(alice.keys().single().publicKey, InboxAnnouncement.groupKeyOf(alice.events(session)[0]))

        listOf(bob, carol).forEach { assertTrue(it.awaiting(session), "${it.name} is asked") }
        assertEquals("The group's inbox key", ProposedEvent.summarize(bob.events(session)[0]).label)
        assertEquals("Where the group receives private messages", ProposedEvent.summarize(bob.events(session)[1]).label)

        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)
        harness.pump()

        listOf(alice, bob).forEach { device ->
            assertEquals(FrostSigningStage.COMPLETE, device.db.frostSigningSessionDao().getSessionById(session.id, device.publicKey)?.stage)
            assertEquals(InboxKeyState.ANNOUNCED, device.keys().single().state)
            assertEquals(1, device.lines(setOf(ChatMessage.TYPE_INBOX_ANNOUNCED)).size)
            assertEquals(1, device.lines(setOf(ChatMessage.TYPE_INBOX_RELAYS_ANNOUNCED)).size)
        }
    }

    @Test
    fun `a rotation's announcement is signed by every admin's device unasked`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        announced(alice, bob)

        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()

        val rotation = bob.sessions().first { s -> bob.events(s).singleOrNull()?.kind == 10044 }
        listOf(alice, bob, carol).forEach { device ->
            assertEquals(FrostSigningStage.COMPLETE, device.db.frostSigningSessionDao().getSessionById(rotation.id, device.publicKey)?.stage, "${device.name} signed it unasked")
            val keys = device.keys()
            assertEquals(listOf(1, 0), keys.map { it.generation })
            assertEquals(InboxKeyState.ANNOUNCED, keys[0].state)
            assertEquals(InboxKeyState.RETIRED, keys[1].state)
            assertNotNull(keys[1].secretKey, "a retired key is kept, to open with")
        }
        assertTrue(alice.lines(setOf(ChatMessage.TYPE_INBOX_ANNOUNCED)).any { it.content.startsWith("The group changed its inbox key") })
    }

    @Test
    fun `an unrelated key cannot be approved while any ceremony is running`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump(except = setOf(carol))
        val session = proposeByHand(alice, InboxAnnouncement.keyTemplate("e".repeat(64), now))
        harness.pump(except = setOf(carol))

        val pending = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(session.id, bob.publicKey))
        val items = bob.db.frostSigningSessionDao().getItems(session.id, bob.publicKey)
        assertNull(pending.approvalRequestedAt)
        assertFalse(bob.awaiting(session))
        assertFalse(InboxRefusal.vouchesFor(bob.db, bob.room(), pending, items))

        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)
        harness.pump(except = setOf(carol))

        val after = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(session.id, bob.publicKey))
        assertNull(after.signApprovedAt)
        assertNull(after.signDeclinedAt)
        val ownSigningMessages = bob.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(FrostSigningEvents.NONCE, FrostSigningEvents.PARTIAL_SIGNATURE))
            .filter { it.publicKey == bob.publicKey }
        assertEquals(emptyList(), ownSigningMessages)
    }

    @Test
    fun `a held rotation key is not vouched for without admin policy`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announced(alice, bob)
        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()
        val rotatedKey = bob.keys().first { it.generation == 1 }.publicKey
        val session = proposeByHand(alice, InboxAnnouncement.keyTemplate(rotatedKey, now))
        RoomAdmins.override = { null }
        harness.pump()

        val stored = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(session.id, bob.publicKey))
        val items = bob.db.frostSigningSessionDao().getItems(session.id, bob.publicKey)
        assertFalse(InboxRefusal.vouchesFor(bob.db, bob.room(), stored, items))
    }

    @Test
    fun `a legitimate early announcement becomes actionable when its ceremony completes`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        while (alice.keys().isEmpty()) {
            var moved = false
            for (from in listOf(alice, bob, carol)) for (to in listOf(alice, bob, carol)) {
                if (from === to) continue
                val rows = from.db.marmotInnerEventDao()
                    .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
                    .filter { it.publicKey == from.publicKey }
                    .sortedWith(compareBy({ it.createdAt }, { it.kind }))
                for (row in rows) {
                    if (row.id in to.received || (row.kind == InboxKeyRitualEvents.CERTIFICATE && to === bob)) continue
                    deliver(row, to)
                    moved = true
                }
            }
            assertTrue(moved, "Alice can finish without Bob receiving the certificate")
        }
        assertTrue(assertNotNull(bob.ceremony(ceremony.id)).isRunning)
        val announcement = alice.sessions().single()
        val proposal = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(FrostSigningEvents.PROPOSAL))
            .single { FrostSigningEvents.parseSessionId(it.tags) == announcement.id }

        deliver(proposal, bob)

        val pending = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(announcement.id, bob.publicKey))
        assertNull(pending.approvalRequestedAt)
        assertFalse(bob.awaiting(announcement))
        val certificate = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, listOf(InboxKeyRitualEvents.CERTIFICATE))
            .single()

        deliver(certificate, bob)

        val ready = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(announcement.id, bob.publicKey))
        assertNotNull(ready.approvalRequestedAt)
        assertTrue(bob.awaiting(announcement))
        FrostSigningManager.approve(bob.db, bob.room(), announcement.id, bob.publicKey)
        harness.pump()
        assertEquals(FrostSigningStage.COMPLETE, alice.db.frostSigningSessionDao().getSessionById(announcement.id, alice.publicKey)?.stage)
        assertEquals(FrostSigningStage.COMPLETE, bob.db.frostSigningSessionDao().getSessionById(announcement.id, bob.publicKey)?.stage)
        assertEquals(InboxKeyState.ANNOUNCED, bob.keys().single().state)
        assertEquals(ceremony.id, bob.keys().single().ceremonyId)
    }

    private suspend fun proposeByHand(from: GroupInboxHarness.Device, vararg templates: EventTemplate<Event>): FrostSigningSession =
        FrostSigningManager.proposeSigningBatch(from.db, from.room(), from.publicKey, events = templates.toList())

    private suspend fun declineReason(on: GroupInboxHarness.Device, session: FrostSigningSession): String? {
        val current = assertNotNull(on.db.frostSigningSessionDao().getSessionById(session.id, on.publicKey))
        assertNotNull(current.signDeclinedAt, "${on.name} declined")
        return on.db.marmotInnerEventDao().getByChatRoomAndKinds(harness.roomId, listOf(FrostSigningEvents.DECLINE))
            .firstOrNull { it.publicKey == on.publicKey }?.content
    }

    @Test
    fun `an inbox key the admins never made is declined out loud`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        val session = proposeByHand(alice, InboxAnnouncement.keyTemplate("e".repeat(64), 1_700_000_000L))
        harness.pump()
        assertEquals(InboxRefusal.KEY_NOT_MADE, declineReason(bob, session))
    }

    @Test
    fun `a key the group has since replaced is declined`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announced(alice, bob)
        val old = alice.keys().single().publicKey
        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()

        val revert = proposeByHand(alice, InboxAnnouncement.keyTemplate(old, 1_700_000_000L))
        harness.pump()
        assertEquals(InboxRefusal.KEY_NOT_NEWEST, declineReason(bob, revert))
    }

    @Test
    fun `a key made by admins the room no longer has is declined`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val session = alice.sessions().single()
        // Carol stops being an admin before Bob decides.
        harness.admins = setOf(alice.publicKey, bob.publicKey)
        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)
        assertEquals(InboxRefusal.KEY_NOT_ADMINS, declineReason(bob, session))
    }

    @Test
    fun `relays a stranger could not reach are declined`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        val session = proposeByHand(alice, EventTemplate(1_700_000_000L, 10050, arrayOf(arrayOf("relay", "ws://localhost:7777")), ""))
        harness.pump()
        assertEquals(InboxRefusal.RELAYS_SHAPE, declineReason(bob, session))
    }

    @Test
    fun `a future-dated inbox key announcement is declined on arrival`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announced(alice, bob)
        val currentKey = alice.keys().single().publicKey
        val session = proposeByHand(alice, InboxAnnouncement.keyTemplate(currentKey, now + 3600))
        harness.pump()
        assertEquals(InboxRefusal.ANNOUNCEMENT_TIME, declineReason(bob, session))
    }

    @Test
    fun `a future-dated inbox relay announcement is declined on arrival`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        val session = proposeByHand(
            alice,
            InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl("wss://future.example")), now + 3600),
        )
        harness.pump()
        assertEquals(InboxRefusal.ANNOUNCEMENT_TIME, declineReason(bob, session))
    }

    @Test
    fun `approving a stored future-dated announcement declines it again`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        val session = proposeByHand(
            alice,
            InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl("wss://current.example")), now),
        )
        harness.pump()
        val item = bob.db.frostSigningSessionDao().getItems(session.id, bob.publicKey).single()
        val future = signedAsGroup(
            InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl("wss://future.example")), now + 3600),
        )
        val unsigned = Event(future.id, future.pubKey, future.createdAt, future.kind, future.tags, future.content, "")
        bob.db.frostSigningSessionDao().upsertItems(
            listOf(item.copy(unsignedEventJson = unsigned.toJson(), eventId = unsigned.id)),
        )

        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)

        assertEquals(InboxRefusal.ANNOUNCEMENT_TIME, declineReason(bob, session))
    }

    @Test
    fun `a future-dated rotation announcement is not vouched for`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announced(alice, bob)
        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()
        val rotatedKey = alice.keys().first { it.generation == 1 }.publicKey
        val session = proposeByHand(alice, InboxAnnouncement.keyTemplate(rotatedKey, now + 3600))
        val items = alice.db.frostSigningSessionDao().getItems(session.id, alice.publicKey)

        assertFalse(InboxRefusal.vouchesFor(alice.db, alice.room(), session, items))
    }

    @Test
    fun `an already signed future-dated announcement is not applied or owed`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announced(alice, bob)
        val originalAnnouncement = alice.keys().single().announcementEventId
        val template = InboxAnnouncement.keyTemplate(alice.keys().single().publicKey, now + 3600)
        val session = proposeByHand(alice, template)

        InboxAnnouncements.onSigned(alice.db, session, listOf(signedAsGroup(template)))

        assertEquals(originalAnnouncement, alice.keys().single().announcementEventId)
        assertEquals(emptyList(), alice.db.groupInboxDao().getPublicationsFor(session.id))
    }

    @Test
    fun `equal timestamps across relay and local announcements choose the lowest id`() = runBlocking<Unit> {
        val (alice, _, _) = group()
        val first = signedAsGroup(InboxAnnouncement.keyTemplate("1".repeat(64), now - 60))
        val second = signedAsGroup(InboxAnnouncement.keyTemplate("2".repeat(64), now - 60))
        val (lower, higher) = if (first.id < second.id) first to second else second to first
        alice.storeAnnouncement(lower)
        alice.storeAnnouncement(higher, local = true)

        val recipient = InboxReplies.recipientOf(alice.db, harness.roomId)

        assertEquals(lower.id, recipient.announcement?.id)
        assertEquals(InboxAnnouncement.announcedKeyOf(lower), recipient.encryptionKey)
    }

    @Test
    fun `future-dated key and relay announcements fall back to valid older ones`() = runBlocking<Unit> {
        val (alice, _, _) = group()
        val oldKey = signedAsGroup(InboxAnnouncement.keyTemplate("3".repeat(64), now - 120))
        val futureKey = signedAsGroup(InboxAnnouncement.keyTemplate("4".repeat(64), now + 3600))
        val oldRelays = signedAsGroup(
            InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl("wss://old.example")), now - 120),
        )
        val futureRelays = signedAsGroup(
            InboxAnnouncement.relaysTemplate(listOf(NormalizedRelayUrl("wss://future.example")), now + 3600),
        )
        listOf(oldKey, futureKey, oldRelays, futureRelays).forEach { alice.storeAnnouncement(it) }

        assertEquals(InboxAnnouncement.announcedKeyOf(oldKey), InboxReplies.recipientOf(alice.db, harness.roomId).encryptionKey)
        assertEquals(
            listOf("wss://old.example/"),
            InboxReplies.announcedRelaysOf(alice.db, harness.roomId).map { it.url },
        )
    }

    @Test
    fun `a legitimate rotation supersedes a stored future-pin attempt`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        announced(alice, bob)
        val oldKey = alice.keys().single().publicKey
        val futurePin = signedAsGroup(InboxAnnouncement.keyTemplate(oldKey, now + 3600))
        listOf(alice, bob, carol).forEach { it.storeAnnouncement(futurePin, local = true) }

        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()

        val rotated = alice.keys().first { it.generation == 1 }
        assertEquals(InboxKeyState.ANNOUNCED, rotated.state)
        assertEquals(rotated.publicKey, InboxAnnouncements.announcedKey(alice.db, harness.roomId))
        assertEquals(rotated.publicKey, InboxReplies.recipientOf(alice.db, harness.roomId).encryptionKey)
    }

    /** Answers every relay with an OK, and keeps what it was handed. */
    private class Transport : EventPublishTransport {
        val sent = mutableListOf<NostrEvent>()
        override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> {
            sent += nostrEvent
            return flowOf(*relays.map { NostrPublishResult(result = NostrIncomingMessage.OkMessage(eventId = nostrEvent.id, success = true), relayUrl = it.url) }.toTypedArray())
        }
    }

    @Test
    fun `the device that asked owes what was signed, and sends it as signed without a feed row`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        val session = announced(alice, bob)

        assertEquals(emptyList(), bob.db.groupInboxDao().getPublicationsFor(session.id), "only the proposer sends")
        val owed = alice.db.groupInboxDao().getPublicationsFor(session.id)
        assertEquals(setOf(10044, 10050), owed.map { it.kind }.toSet())

        val transport = Transport()
        val publisher = GroupInboxPublisher(DatabaseGroupInboxRepository(alice.db, this), transport)
        owed.forEach { assertTrue(publisher.publish(it)) }

        val signed = alice.db.groupSignedEventDao().getByChatRoomIdAndKind(harness.roomId, 10044).single()
        val wire = transport.sent.single { it.kind == 10044 }
        assertEquals(signed.id, wire.id)
        assertEquals(signed.signature, wire.sig)
        assertNull(alice.db.nostrEventDao().getNostrEventById(signed.id), "no feed row for the group's event")
        assertTrue(alice.db.groupInboxDao().getPublicationsFor(session.id).all { it.publishedAt != null })
    }
}
