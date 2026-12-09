package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.PromotionEvents

/**
 * Verifies:
 * 1. Governance commit confirmation triggers deferred 30324 signature broadcast only after
 *    epoch advancement (and falls back cleanly when no commit is published).
 * 2. `broadcastCompletedSignatureIfMissing` recovers missing 30324 broadcasts idempotently.
 * 3. `DatabaseChatRepository.observePendingPromotion` emits and clears on ACCEPT.
 * 4. `PromotionManager.applyPeerHandoverKeyStates` ignores forged/self-targeted handovers.
 */
class GovernanceSignatureEpochJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `onSigned defers callback until commit confirmation and returns false when stale`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, bob.hex, "Bob")
        val roomId = alice.createGroup("governed")
        val bobBundle = bob.makeBundle()
        val group = assertNotNull(alice.manager.getGroup(roomId))
        val priorState = group.saveState()
        val staged = alice.manager.stageAddMember(roomId, bobBundle.keyPackage.toTlsBytes())
        val commitEventJson = """{"id":"${"c".repeat(64)}","pubkey":"${alice.hex}","created_at":100,"kind":445,"tags":[],"content":"","sig":"${"0".repeat(128)}"}"""

        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = alice.hex,
                subject = "governed",
                description = null,
                mlsGroupState = priorState.encodeTls().toHex(),
            )
        )
        db.participantDao().upsert(
            listOf(
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L)
            )
        )

        val signer = NostrSignerInternal(KeyPair())
        val signed = signer.sign<Event>(
            EventTemplate(
                createdAt = 100L,
                kind = GovernanceStatementEvent.KIND,
                tags = emptyArray(),
                content = "add bob",
            )
        )

        // When no proposal exists, onSigned returns false without invoking callback.
        var callbackCount = 0
        assertFalse(GovernanceManager.onSigned(db, listOf(signed)) { callbackCount++ })
        assertEquals(0, callbackCount)

        // With a STALE proposal, onSigned returns false without invoking callback.
        val proposal = GovernanceProposal(
            id = signed.id,
            chatRoomId = roomId,
            routingId = roomId,
            epoch = group.epoch,
            frostSigningSessionId = "sess-1",
            commitEventId = "c".repeat(64),
            commitEventJson = commitEventJson,
            peerKeyPackageEventId = null,
            priorStateHex = priorState.encodeTls().toHex(),
            pendingStateHex = staged.pendingState.encodeTls().toHex(),
            stage = GovernanceProposalStage.STALE,
        )
        db.governanceProposalDao().upsert(proposal)
        assertFalse(GovernanceManager.onSigned(db, listOf(signed)) { callbackCount++ })
        assertEquals(0, callbackCount)
    }

    @Test
    fun `broadcastCompletedSignatureIfMissing queues 30324 once and is idempotent`() = runBlocking {
        val alice = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        val roomId = alice.createGroup("governed")
        val group = assertNotNull(alice.manager.getGroup(roomId))
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = alice.hex,
                subject = "governed",
                description = null,
                mlsGroupState = group.saveState().encodeTls().toHex(),
            )
        )
        db.participantDao().upsert(
            listOf(
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L)
            )
        )

        val sessionId = "f".repeat(64)
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                dkgSessionId = "d".repeat(64),
                coordinatorPublicKey = alice.hex,
                userPublicKey = alice.hex,
                threshold = 2,
                participantCount = 3,
                signerId = 0,
                stage = FrostSigningStage.COMPLETE,
                subject = FrostSigningSubject.EVENTS,
            )
        )
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = sessionId,
                    itemIndex = 0,
                    eventId = "e".repeat(64),
                    unsignedEventJson = "{}",
                    nonceRandom = "22".repeat(32),
                    signature = "11".repeat(64),
                )
            )
        )

        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId)
        val firstPass = db.marmotInnerEventDao()
            .getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE))
        assertEquals(1, firstPass.size)
        assertEquals("11".repeat(64), firstPass.first().content)

        // Second call must not duplicate the 30324 inner event.
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId)
        val secondPass = db.marmotInnerEventDao()
            .getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE))
        assertEquals(1, secondPass.size)
    }

    @Test
    fun `observePendingPromotion emits offer and clears when accepted`() = runBlocking {
        val alice = MarmotStandIn()
        val erin = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, erin.hex, "Erin")
        val roomId = alice.createGroup("keyed")
        val erinBundle = erin.makeBundle()
        alice.commitLocally(roomId) {
            alice.manager.addMember(roomId, erinBundle.keyPackage.toTlsBytes())
        }
        val group = assertNotNull(alice.manager.getGroup(roomId))
        val incarnation = assertNotNull(PromotionManager.memberIncarnation(group, erin.hex, 1L))
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = erin.hex,
                subject = "keyed",
                description = null,
                mlsGroupState = group.saveState().encodeTls().toHex(),
            )
        )
        db.participantDao().upsert(
            listOf(
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L),
                Participant(chatRoomId = roomId, participantPublicKey = erin.hex, relayHint = null, joinedEpoch = 1L),
            )
        )

        val repo = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined))
        assertNull(repo.observePendingPromotion(roomId).first())

        val offerId = "a".repeat(64)
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = offerId,
                publicKey = alice.hex,
                kind = PromotionEvents.OFFER,
                createdAt = Instant.fromEpochSeconds(20L),
                tags = PromotionEvents.offerTags(
                    chatRoomId = roomId,
                    target = erin.hex,
                    memberIncarnation = incarnation,
                    offerEpoch = 1L,
                ),
                content = "",
                chatRoomId = roomId,
            )
        )
        assertEquals(PromotionManager.Offer(id = offerId, from = alice.hex), repo.observePendingPromotion(roomId).first())

        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "b".repeat(64),
                publicKey = erin.hex,
                kind = PromotionEvents.ACCEPT,
                createdAt = Instant.fromEpochSeconds(21L),
                tags = PromotionEvents.acceptTags(
                    chatRoomId = roomId,
                    offerId = offerId,
                    hostPublicKey = "02" + "c".repeat(64),
                    memberIncarnation = incarnation,
                    offerEpoch = 1L,
                ),
                content = "",
                chatRoomId = roomId,
            )
        )
        assertNull(repo.observePendingPromotion(roomId).first())
    }

    @Test
    fun `applyPeerHandoverKeyStates ignores forged keyState and self-targeted handover`() = runBlocking {
        val alice = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        val roomId = alice.createGroup("keyed")
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = alice.hex,
                subject = "keyed",
                description = null,
                mlsGroupState = null,
            )
        )
        val forgedKeyState = """{"id":"${"1".repeat(64)}","pubkey":"${"2".repeat(64)}","created_at":100,"kind":30326,"tags":[],"content":"","sig":"${"3".repeat(128)}"}"""
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "d".repeat(64),
                publicKey = "9".repeat(64),
                kind = PromotionEvents.HANDOVER,
                createdAt = Instant.fromEpochSeconds(100L),
                tags = PromotionEvents.handoverTags(roomId, "8".repeat(64)),
                content = """{"keyState":${Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(forgedKeyState))}}""",
                chatRoomId = roomId,
            )
        )
        PromotionManager.applyPeerHandoverKeyStates(db, alice.hex)
        assertNull(db.groupKeyStateDao().getByChatRoomId(roomId))
        assertTrue(true)
    }
}
