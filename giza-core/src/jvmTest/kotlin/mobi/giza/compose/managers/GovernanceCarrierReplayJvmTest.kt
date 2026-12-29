package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath

class GovernanceCarrierReplayJvmTest {
    private val directory: File = Files.createTempDirectory("giza-governance-carrier-replay").toFile()
    private lateinit var db: GizaDatabase
    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val dana = MarmotStandIn()
    private val roomKey = KeyPair()
    private val roomId = roomKey.pubKey.toHexKey()
    private lateinit var routingId: String

    @BeforeTest
    fun openDatabase() {
        JvmKeyStore.unlock("governance-carrier-replay".toCharArray(), directory)
        db = openDatabaseFile()
    }

    @AfterTest
    fun closeDatabase() {
        if (::db.isInitialized) {
            db.marmotEngine.beforeEnvelopePreparationRecheckForTest = null
            db.close()
        }
        JvmKeyStore.lock()
        directory.deleteRecursively()
    }

    private fun openDatabaseFile(): GizaDatabase = getRoomDatabase(
        builder = Room.databaseBuilder<GizaDatabase>(name = File(directory, "aux.db").absolutePath),
        secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(directory.absolutePath.toPath()),
    )

    private fun restart() {
        db.close()
        db = openDatabaseFile()
    }

    private suspend fun governedRoom() {
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        routingId = dana.createGroup("keyed", GovernanceMarker.describe(keyed, minimumAdmins = 1))
        dana.inviteApp(
            db,
            DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName),
            user,
            routingId,
            roomId = roomId,
        )
    }

    private suspend fun appGroup() = assertNotNull(db.marmotEngine.groupFor(routingId))

    private suspend fun room(): LocalChatRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))

    private fun statement(commit: GroupEvent, change: GovernanceChange, epoch: Long): Event =
        NostrSignerSync(roomKey).signNormal<Event>(
            createdAt = 1_700_000_000,
            kind = GovernanceStatementEvent.KIND,
            tags = GovernanceStatementEvent.assembleTags(roomId, epoch, change, proposer = dana.hex),
            content = commit.toJson(),
        )

    private suspend fun danaCarries(statement: Event) {
        val payload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = GovernanceCarrierEvent.KIND,
            content = statement.toJson(),
            createdAt = 1_700_000_001,
            tags = GovernanceCarrierEvent.assembleTags(roomId),
        ).encodeToPayload()
        MarmotStandIn.storeInApp(db, user, dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent)
    }

    private suspend fun appIsAdmin() {
        val staged = dana.manager.stageAppDataUpdate(
            routingId,
            AdminPolicyV1.COMPONENT_ID,
            AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode(),
        )
        val commit = dana.outbound.buildCommitEvent(
            routingId,
            staged.result.framedCommitBytes,
            staged.result.preCommitExporterSecret,
        ).signedEvent
        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), appGroup().epoch))
        dana.manager.installState(routingId, staged.pendingState)
        assertTrue(appGroup().isLocalAdmin())
    }

    private suspend fun proposal(): Pair<GovernanceProposal, Event> {
        val prepared = GovernanceManager.prepare(appGroup(), routingId) { copy ->
            copy.proposeAppDataUpdate(
                AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.ofHex(listOf(userHex)).encode(),
            )
        }
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        val sessionId = KeyPair().pubKey.toHexKey()
        return GovernanceManager.record(db, room(), userHex, prepared, signed.id, sessionId) to signed
    }

    private suspend fun seedCompletedSession(proposal: GovernanceProposal, signed: Event, complete: Boolean = true) {
        val dkgSessionId = KeyPair().pubKey.toHexKey()
        db.dkgSessionDao().upsert(
            DkgSession(
                id = dkgSessionId,
                chatRoomId = roomId,
                coordinatorPublicKey = userHex,
                participantPublicKeys = DkgSession.formatParticipants(setOf(userHex, dana.hex)),
                userPublicKey = userHex,
                threshold = 2,
                participantCount = 2,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "02" + "01".repeat(32),
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = roomId,
            )
        )
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = proposal.frostSigningSessionId,
                chatRoomId = roomId,
                dkgSessionId = dkgSessionId,
                coordinatorPublicKey = userHex,
                userPublicKey = userHex,
                threshold = 2,
                participantCount = 2,
                signerId = 0,
                stage = if (complete) FrostSigningStage.COMPLETE else FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                subject = FrostSigningSubject.EVENTS,
            )
        )
        db.frostSigningSessionDao().upsertItems(
            listOf(
                FrostSigningItem(
                    sessionId = proposal.frostSigningSessionId,
                    userPublicKey = userHex,
                    itemIndex = 0,
                    eventId = signed.id,
                    unsignedEventJson = Event(
                        signed.id, signed.pubKey, signed.createdAt, signed.kind, signed.tags, signed.content, "",
                    ).toJson(),
                    nonceRandom = "22".repeat(32),
                    signature = signed.sig,
                )
            )
        )
    }

    private suspend fun signatures(sessionId: String) = db.marmotInnerEventDao()
        .getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE))
        .filter { FrostSigningEvents.parseSessionId(it.tags) == sessionId }

    @Test
    fun `all carrier rejections after restart queue exactly one fallback with distinct commit and carrier ids`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val (proposal, signed) = proposal()
        seedCompletedSession(proposal, signed)
        val originalCommitId = proposal.commitEventId
        val relays = listOf("wss://one.example.invalid", "wss://two.example.invalid")

        assertTrue(GovernanceManager.publish(db, proposal, signed, relays = relays))
        val published = assertNotNull(db.governanceProposalDao().getById(proposal.id))
        val carrierId = published.commitEventId
        assertNotEquals(originalCommitId, carrierId)
        assertEquals(originalCommitId, Event.fromJson(published.commitEventJson).id)
        val obligationId = assertNotNull(
            db.marmotCommitResultDao().getMarmotCommitRequestById(carrierId)?.obligationId
        )
        assertNull(db.marmotCommitResultDao().getMarmotCommitRequestById(originalCommitId)?.obligationId)
        assertEquals(0, signatures(proposal.frostSigningSessionId).size)

        restart()

        val restored = assertNotNull(db.governanceProposalDao().getById(proposal.id))
        assertEquals(carrierId, restored.commitEventId)
        assertEquals(
            obligationId,
            db.marmotCommitResultDao().getMarmotCommitRequestById(restored.commitEventId)?.obligationId,
        )
        val requests = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(carrierId)
        assertEquals(2, requests.size)
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        requests.forEach {
            repository.broadcastProcessed(it, BroadcastStatus.REJECTED, reason = "relay policy rejected")
        }
        assertEquals(1, signatures(proposal.frostSigningSessionId).size)
        assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(carrierId)?.rejectedObligationBytes)

        GovernanceFollowThrough.pass(db, user)
        GovernanceFollowThrough.pass(db, user)

        assertEquals(1, signatures(proposal.frostSigningSessionId).size)
        assertEquals(
            setOf(BroadcastStatus.REJECTED),
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(carrierId)
                .map { it.status }
                .toSet(),
        )
    }

    @Test
    fun `lost preparation race to STALE queues fallback once`() = runBlocking {
        lostPreparationRace(GovernanceProposalStage.STALE, expectedFallbacks = 1)
    }

    @Test
    fun `lost preparation race to APPLIED queues fallback once`() = runBlocking {
        lostPreparationRace(GovernanceProposalStage.APPLIED, expectedFallbacks = 1)
    }

    @Test
    fun `lost preparation race to DONE queues fallback once`() = runBlocking {
        lostPreparationRace(GovernanceProposalStage.DONE, expectedFallbacks = 1)
    }

    @Test
    fun `lost preparation race to PUBLISHED keeps fallback deferred`() = runBlocking {
        lostPreparationRace(GovernanceProposalStage.PUBLISHED, expectedFallbacks = 0)
    }

    private suspend fun lostPreparationRace(stage: GovernanceProposalStage, expectedFallbacks: Int) {
        governedRoom()
        appIsAdmin()
        val (proposal, signed) = proposal()
        seedCompletedSession(proposal, signed, complete = false)
        val broadcastsBefore = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size
        var hooked = false
        db.marmotEngine.beforeEnvelopePreparationRecheckForTest = {
            if (!hooked) {
                hooked = true
                val current = assertNotNull(db.governanceProposalDao().getById(proposal.id))
                db.governanceProposalDao().upsert(current.copy(stage = stage))
            }
        }

        try {
            FrostSigningManager.resumeAnswered(db, room(), userHex)
        } finally {
            db.marmotEngine.beforeEnvelopePreparationRecheckForTest = null
        }

        assertTrue(hooked)
        assertEquals(stage, db.governanceProposalDao().getById(proposal.id)?.stage)
        assertEquals(FrostSigningStage.COMPLETE, db.frostSigningSessionDao().getSessionById(proposal.frostSigningSessionId, userHex)?.stage)
        assertEquals(expectedFallbacks, signatures(proposal.frostSigningSessionId).size)
        assertTrue(db.marmotPublishObligationDao().getAll().isEmpty())
        assertEquals(
            broadcastsBefore,
            db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size,
        )

        GovernanceFollowThrough.pass(db, user)
        if (expectedFallbacks > 0) {
            FrostSigningManager.broadcastCompletedSignatureIfMissing(db, proposal.frostSigningSessionId, userHex)
        }

        assertEquals(expectedFallbacks, signatures(proposal.frostSigningSessionId).size)
    }
}
