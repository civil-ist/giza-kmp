package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents

/**
 * D1 of docs/group-stored-secrets.md, Phase 3: a dealt key sits beside the room's ceremony key
 * and no lookup of "the room's key" or "a ceremony" ever returns it. Each lookup is asked with
 * a dealt key present that is newer than the ceremony, holds a share, and is filed against the
 * room -- every reason a lookup could have for preferring it.
 */
class StoredSecretKeyGuardJvmTest {
    private val harness = SigningProposalHarness()

    @AfterTest
    fun close() = harness.close()

    private val dealtId: HexKey = "dea1".padEnd(64, '0')

    private suspend fun withDealtKey(): GizaDatabase = harness.openDevice(harness.members[0]) { db ->
        val dealt = Frost.trustedDealerKeygen(PrivateKey(ByteVector32("5ec1e7".padEnd(64, '1'))), 3, 2)
        val later = Clock.System.now() + 1.hours
        db.dkgSessionDao().upsert(
            DkgSession(
                id = dealtId,
                chatRoomId = harness.roomId,
                coordinatorPublicKey = harness.members[0],
                userPublicKey = harness.members[0],
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "2a".padEnd(66, '0'),
                round1Random = "",
                round2AuxRandom = "",
                thresholdPublicKey = dealt.thresholdPublicKey.value.toHex(),
                secretShare = dealt.secretShares[0].value.toHex(),
                publicShares = dealt.publicShares.joinToString(",") { it.value.toHex() },
                participantPublicKeys = DkgSession.formatParticipants(harness.members.toSet()),
                hostKeyApprovedAt = later,
                origin = KeyOrigin.DEALT,
                createdAt = later,
            )
        )
        harness.members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(sessionId = dealtId, userPublicKey = harness.members[0], participantPublicKey = member, kind = DkgRitualEvents.HOST_KEY, payload = "2${('a' + i)}".padEnd(66, '0'))
            )
        }
    }

    @Test
    fun `no ceremony lookup returns a dealt key`() = runBlocking<Unit> {
        val db = withDealtKey()
        val dao = db.dkgSessionDao()
        val owner = harness.members[0]
        val room = harness.roomId

        // It is there, by its id.
        assertEquals(KeyOrigin.DEALT, assertNotNull(dao.getSessionById(dealtId, owner)).origin)

        val answers: Map<String, List<String>> = mapOf(
            "getLatestSessionForChatRoom" to listOfNotNull(dao.getLatestSessionForChatRoom(room, owner)?.id),
            "observeLatestSessionForChatRoom" to listOfNotNull(dao.observeLatestSessionForChatRoom(room, owner).first()?.id),
            "getOwnSessionsForChatRoom" to dao.getOwnSessionsForChatRoom(room, owner).map { it.id },
            "observeOwnSessionsForChatRoom" to dao.observeOwnSessionsForChatRoom(room, owner).first().map { it.id },
            "getRunningOwnSessionsFor" to dao.getRunningOwnSessionsFor(room, owner).map { it.id },
            "getLatestSessionFor" to listOfNotNull(dao.getLatestSessionFor(room, null, owner)?.id),
            "observeSessionsForChatRoom" to dao.observeSessionsForChatRoom(room, owner).first().map { it.id },
            "getKeyHoldingSessions" to dao.getKeyHoldingSessions(owner).map { it.id },
            "getRunningSessionsFor" to dao.getRunningSessionsFor(owner).map { it.id },
            "observeCompletedSessionsCoordinatedBy" to dao.observeCompletedSessionsCoordinatedBy(owner).first().map { it.id },
            "getLatestSubgroupSessionFor" to listOfNotNull(
                dao.getLatestSubgroupSessionFor(room, room, DkgSession.formatParticipants(harness.members.toSet())!!, owner)?.id
            ),
            "getByParentChatRoomId" to dao.getByParentChatRoomId(room, owner).map { it.id },
        )
        answers.forEach { (lookup, ids) -> assertTrue(dealtId !in ids, "$lookup returned the dealt key: $ids") }

        // And the managers' own answers, built on them.
        assertEquals(harness.ceremonyId, FrostSigningManager.completedKey(db, room, owner)?.id)
        assertTrue(FrostSigningManager.canSign(db, room, owner))
    }
}
