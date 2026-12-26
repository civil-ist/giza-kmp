package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.groups.currentGroupState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.media.GroupMediaPolicy

/**
 * docs/p2p-media-webtorrent.md, "After review": a change to peer-to-peer files in a governed room
 * waits for the group's signature, and a second one is refused while it does. A signing session
 * that failed will never sign, so its proposal must stop blocking the next one.
 */
class GovernanceMediaRetryJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `a media change waits for its signing session - and stops blocking a retry once that session fails`() = runBlocking {
        val alice = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        val roomId = alice.createGroup("governed")
        val group = assertNotNull(alice.manager.getGroup(roomId))
        val priorState = group.saveState()
        db.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = alice.hex, subject = "governed", description = null, mlsGroupState = priorState.encodeTls().toHex()))
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))

        val current = group.currentGroupState().encryptedMedia
        val change = assertNotNull(GroupMediaPolicy.change(current, allowed = !GroupMediaPolicy.allowsPeerToPeerFiles(current)))
        val staged = alice.manager.stageAppDataUpdate(roomId, EncryptedMediaPolicyV2.COMPONENT_ID, change)
        val proposal = GovernanceProposal(
            id = "a".repeat(64), chatRoomId = roomId, routingId = roomId, epoch = group.epoch,
            frostSigningSessionId = "media-1", commitEventId = "c".repeat(64), commitEventJson = "{}",
            priorStateHex = priorState.encodeTls().toHex(), pendingStateHex = staged.pendingState.encodeTls().toHex(),
        )
        suspend fun session(stage: FrostSigningStage) = db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = "media-1", chatRoomId = roomId, dkgSessionId = "d".repeat(64), coordinatorPublicKey = alice.hex,
                userPublicKey = alice.hex, threshold = 2, participantCount = 3, signerId = 0, stage = stage,
                subject = FrostSigningSubject.EVENTS,
            ),
        )
        val outbound = db.marmotOutboundDao()

        // Still collecting signatures: a second change waits.
        db.governanceProposalDao().upsert(proposal)
        session(FrostSigningStage.COLLECTING_NONCES)
        assertTrue(outbound.mediaChangeAwaitsSignature(room, group))

        // The session failed: nothing is waiting, and the proposal is stale.
        session(FrostSigningStage.FAILED)
        assertFalse(outbound.mediaChangeAwaitsSignature(room, group), "a failed session still blocks every retry")
        assertEquals(GovernanceProposalStage.STALE, db.governanceProposalDao().getForRoom(roomId).single().stage)

        // A proposal whose session is gone altogether is the same.
        db.governanceProposalDao().upsert(proposal.copy(id = "b".repeat(64), frostSigningSessionId = "never-made"))
        assertFalse(outbound.mediaChangeAwaitsSignature(room, group))
    }
}
