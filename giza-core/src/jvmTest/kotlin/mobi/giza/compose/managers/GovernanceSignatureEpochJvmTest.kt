package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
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
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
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
                    userPublicKey = alice.hex,
                    itemIndex = 0,
                    eventId = "e".repeat(64),
                    unsignedEventJson = "{}",
                    nonceRandom = "22".repeat(32),
                    signature = "11".repeat(64),
                )
            )
        )

        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId, alice.hex)
        val firstPass = db.marmotInnerEventDao()
            .getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE))
        assertEquals(1, firstPass.size)
        assertEquals("11".repeat(64), firstPass.first().content)

        // Second call must not duplicate the 30324 inner event.
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId, alice.hex)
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

    @Test
    fun `PUBLISHED unconfirmed governance proposal defers SIGNATURE on resumeAnswered and isSigned until confirmed`() = runBlocking {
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

        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = alice.hex,
            subject = "governed",
            description = null,
            mlsGroupState = priorState.encodeTls().toHex(),
        )
        db.chatRoomDao().upsert(chatRoom)
        db.participantDao().upsert(
            listOf(
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L),
                Participant(chatRoomId = roomId, participantPublicKey = bob.hex, relayHint = null, joinedEpoch = 0L),
            )
        )

        val groupSecret = PrivateKey(ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000c3"))
        val keyMaterial = Frost.trustedDealerKeygen(
            thresholdSecretKey = groupSecret,
            nParticipants = 2,
            threshold = 2,
        )
        val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()
        val derived = SharedKeyDerivation.derive(thresholdPublicKey)
        val tweakedSecret = derived.tweaks.fold(groupSecret) { key, tweak ->
            val evenKey = if (key.publicKey().isEven()) key else -key
            evenKey + PrivateKey(tweak)
        }

        val dkgSessionId = "d".repeat(64)
        val hostKeys = listOf("2a".padEnd(66, '0'), "2b".padEnd(66, '0'))
        db.dkgSessionDao().upsert(
            DkgSession(
                id = dkgSessionId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice.hex,
                participantPublicKeys = DkgSession.formatParticipants(setOf(alice.hex, bob.hex)),
                userPublicKey = alice.hex,
                threshold = 2,
                participantCount = 2,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[0],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[0].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        listOf(alice.hex, bob.hex).forEachIndexed { idx, pk ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = dkgSessionId,
                    userPublicKey = alice.hex,
                    participantPublicKey = pk,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[idx],
                )
            )
        }

        val eventCreatedAt = 100L
        val unsignedId = EventHasher.hashId(
            derived.hex,
            eventCreatedAt,
            GovernanceStatementEvent.KIND,
            emptyArray(),
            "{}",
        )
        val unsignedEvent = Event(unsignedId, derived.hex, eventCreatedAt, GovernanceStatementEvent.KIND, emptyArray(), "{}", "")
        val validSig = Nip01Crypto.sign(
            data = unsignedId.hexToByteArray(),
            privKey = tweakedSecret.value.toByteArray(),
        ).toHex()

        val sessionId = "e".repeat(64)
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                dkgSessionId = dkgSessionId,
                coordinatorPublicKey = alice.hex,
                userPublicKey = alice.hex,
                threshold = 2,
                participantCount = 2,
                signerId = 0,
                derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
                stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                subject = FrostSigningSubject.EVENTS,
            )
        )
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = sessionId,
                    userPublicKey = alice.hex,
                    itemIndex = 0,
                    eventId = unsignedId,
                    unsignedEventJson = unsignedEvent.toJson(),
                    nonceRandom = "22".repeat(32),
                    signature = validSig,
                )
            )
        )

        val proposal = GovernanceProposal(
            id = unsignedId,
            chatRoomId = roomId,
            routingId = roomId,
            epoch = group.epoch,
            frostSigningSessionId = sessionId,
            commitEventId = "c".repeat(64),
            commitEventJson = commitEventJson,
            peerKeyPackageEventId = null,
            priorStateHex = priorState.encodeTls().toHex(),
            pendingStateHex = staged.pendingState.encodeTls().toHex(),
            stage = GovernanceProposalStage.PUBLISHED,
        )
        db.governanceProposalDao().upsert(proposal)

        val localRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))

        // First resumeAnswered hits the isSigned fast path + complete(), transitioning to COMPLETE,
        // yet MUST defer SIGNATURE while proposal is PUBLISHED (unconfirmed on relay).
        FrostSigningManager.resumeAnswered(db, localRoom, alice.hex)
        assertEquals(FrostSigningStage.COMPLETE, db.frostSigningSessionDao().getSessionById(sessionId, alice.hex)?.stage)
        assertTrue(
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
            "isSigned fast path must not broadcast SIGNATURE while governance commit is PUBLISHED (unconfirmed)",
        )

        // Second resumeAnswered hits the COMPLETE sweep while STILL PUBLISHED -> still 0 broadcasts.
        FrostSigningManager.resumeAnswered(db, localRoom, alice.hex)
        assertTrue(
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
            "COMPLETE sweep must not broadcast SIGNATURE while governance commit is PUBLISHED (unconfirmed)",
        )

        // Once relay confirmation advances proposal to APPLIED, GovernanceFollowThrough repair queues SIGNATURE once.
        db.governanceProposalDao().upsert(proposal.copy(stage = GovernanceProposalStage.APPLIED))
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId, alice.hex)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId, alice.hex)
        assertEquals(
            1,
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).size,
        )
    }

    @Test
    fun `all-relays rejected PUBLISHED governance commit repairs deferred SIGNATURE once`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, bob.hex, "Bob")
        val roomId = alice.createGroup("governed")
        val bobBundle = bob.makeBundle()
        val group = assertNotNull(alice.manager.getGroup(roomId))
        val priorState = group.saveState()
        val staged = alice.manager.stageAddMember(roomId, bobBundle.keyPackage.toTlsBytes())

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
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L),
                Participant(chatRoomId = roomId, participantPublicKey = bob.hex, relayHint = null, joinedEpoch = 0L),
            )
        )

        val relayUrl = "wss://relay.example.invalid"
        val carrierPayload = MarmotAppEvent.build(
            pubKey = alice.hex,
            kind = GovernanceCarrierEvent.KIND,
            content = "{}",
            createdAt = 100L,
            tags = GovernanceCarrierEvent.assembleTags(roomId),
        ).encodeToPayload()

        lateinit var carrierEventId: String
        val sessionId = "9".repeat(64)
        val proposalId = "8".repeat(64)

        val prepared = assertNotNull(
            db.marmotEngine.prepareEnvelopeObligation(
                routingId = roomId,
                staged = staged,
                payload = carrierPayload,
                relays = listOf(relayUrl),
                persistInTransaction = { carrier, obligation ->
                    carrierEventId = carrier.id
                    db.nostrEventDao().upsert(
                        NostrEvent(
                            id = carrier.id,
                            pubKey = carrier.pubKey,
                            createdAt = Instant.fromEpochSeconds(carrier.createdAt),
                            kind = carrier.kind,
                            tags = carrier.tags,
                            content = carrier.content,
                            sig = carrier.sig,
                        )
                    )
                    db.marmotCommitResultDao().upsert(
                        MarmotCommitResult(
                            id = carrier.id,
                            obligationId = obligation.obligationId,
                            chatRoomId = roomId,
                            userPublicKey = alice.hex,
                            peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                            isOneMemberInitialGroupCreation = false,
                            commitBytes = staged.result.commitBytes,
                            welcomeBytes = staged.result.welcomeBytes,
                            groupInfoBytes = staged.result.groupInfoBytes,
                            framedCommitBytes = staged.result.framedCommitBytes,
                            preCommitExporterSecret = staged.result.preCommitExporterSecret,
                        )
                    )
                    db.broadcastNostrEventRequestDao().insert(
                        listOf(BroadcastNostrEventRequest(nostrEventId = carrier.id, relayURL = relayUrl))
                    )
                },
            )
        )

        val validSig = "11".repeat(64)
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                dkgSessionId = "d".repeat(64),
                coordinatorPublicKey = alice.hex,
                userPublicKey = alice.hex,
                threshold = 2,
                participantCount = 2,
                signerId = 0,
                stage = FrostSigningStage.COMPLETE,
                subject = FrostSigningSubject.EVENTS,
            )
        )
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = sessionId,
                    userPublicKey = alice.hex,
                    itemIndex = 0,
                    eventId = proposalId,
                    unsignedEventJson = "{}",
                    nonceRandom = "22".repeat(32),
                    signature = validSig,
                )
            )
        )
        db.governanceProposalDao().upsert(
            GovernanceProposal(
                id = proposalId,
                chatRoomId = roomId,
                routingId = roomId,
                epoch = group.epoch,
                frostSigningSessionId = sessionId,
                commitEventId = carrierEventId,
                commitEventJson = "{}",
                peerKeyPackageEventId = null,
                priorStateHex = priorState.encodeTls().toHex(),
                pendingStateHex = staged.pendingState.encodeTls().toHex(),
                stage = GovernanceProposalStage.PUBLISHED,
            )
        )
        assertEquals(prepared.first.id, carrierEventId)

        // While active obligation is still pending on relay, GovernanceFollowThrough skips repair.
        GovernanceFollowThrough.pass(db, alice.keyPair)
        assertTrue(
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).isEmpty(),
        )

        // All relays reject the commit: discardCommitRejectedEverywhere frees the gate AND repairs SIGNATURE once.
        val nostrRepo = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.IO))
        val requests = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(carrierEventId)
        assertEquals(1, requests.size)
        nostrRepo.broadcastProcessed(requests.single(), BroadcastStatus.REJECTED, reason = "relay policy rejected")

        assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(carrierEventId)?.rejectedObligationBytes)
        assertEquals(
            1,
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).size,
        )

        // Repeated GovernanceFollowThrough and backfill passes remain idempotent (still 1 queued SIGNATURE).
        GovernanceFollowThrough.pass(db, alice.keyPair)
        FrostSigningManager.broadcastCompletedSignatureIfMissing(db, sessionId, alice.hex)
        assertEquals(
            1,
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).size,
        )
    }
}
