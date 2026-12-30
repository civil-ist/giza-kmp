package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * Two profiles on one phone, in one ceremony and one signing session: the same ids, a row each
 * (docs/two-profiles-in-one-group.md, D3). Every list, latest and tally read hands each profile
 * its own row and nothing of the other's, so a read that dropped its owner predicate fails here
 * rather than staying green on a database that only ever held one owner.
 */
class SessionReadsPerProfileJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val alice = KeyPair().pubKey.toHexKey()
    private val bob = KeyPair().pubKey.toHexKey()
    private val room = "11".repeat(32)
    private val ceremony = "c1".repeat(32)
    private val signing = "51".repeat(32)
    private val hostKeyKind = 1

    private suspend fun seed() {
        listOf(alice, bob).forEachIndexed { index, owner ->
            val eventId = "${index}e".repeat(32)
            db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = owner, userName = "p$index", nostrEventId = eventId))
        }
        db.chatRoomDao().upsert(ChatRoom(id = room, userPublicKey = alice, subject = null, description = null, mlsGroupState = null))

        // Alice's ceremony is done and she holds a share of a rotated generation; Bob's is still collecting.
        listOf(alice to DkgRitualStage.COMPLETE, bob to DkgRitualStage.COLLECTING_HOST_KEYS).forEach { (owner, stage) ->
            db.dkgSessionDao().upsert(
                DkgSession(
                    id = ceremony,
                    chatRoomId = room,
                    coordinatorPublicKey = alice,
                    userPublicKey = owner,
                    threshold = 2,
                    participantCount = 3,
                    stage = stage,
                    hostPublicKey = owner,
                    round1Random = "aa".repeat(32),
                    round2AuxRandom = "bb".repeat(32),
                    thresholdPublicKey = if (owner == alice) "02" + "33".repeat(32) else null,
                    createdAt = Instant.fromEpochSeconds(1_000),
                )
            )
        }
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = ceremony,
                userPublicKey = alice,
                generation = 1,
                secretShare = "44".repeat(32),
                publicShares = "",
                state = ShareGenerationState.ACTIVE,
            )
        )
        db.dkgSessionDao().upsert(
            DkgParticipantMessage(sessionId = ceremony, userPublicKey = alice, participantPublicKey = alice, kind = hostKeyKind, payload = "aa".repeat(32))
        )

        // Alice's copy of the signing session has a signed item; Bob's does not.
        listOf(alice, bob).forEach { owner ->
            db.frostSigningSessionDao().upsert(
                FrostSigningSession(
                    id = signing,
                    chatRoomId = room,
                    coordinatorPublicKey = alice,
                    userPublicKey = owner,
                    dkgSessionId = ceremony,
                    threshold = 2,
                    participantCount = 3,
                    signerId = if (owner == alice) 0 else 1,
                    stage = FrostSigningStage.COLLECTING_NONCES,
                    createdAt = Instant.fromEpochSeconds(2_000),
                )
            )
            db.frostSigningSessionDao().upsertItems(
                listOf(
                    FrostSigningItem(
                        sessionId = signing,
                        userPublicKey = owner,
                        itemIndex = 0,
                        unsignedEventJson = "{}",
                        eventId = "f0".repeat(32),
                        nonceRandom = if (owner == alice) "a0".repeat(32) else "b0".repeat(32),
                        signature = if (owner == alice) "5".repeat(128) else null,
                    )
                )
            )
        }
    }

    @Test
    fun `each profile reads its own ceremony`() = runBlocking {
        seed()
        val dao = db.dkgSessionDao()

        assertEquals(alice, dao.getLatestSessionForChatRoom(room, alice)?.userPublicKey)
        assertEquals(bob, dao.getLatestSessionForChatRoom(room, bob)?.userPublicKey)
        assertEquals(listOf(alice), dao.getOwnSessionsForChatRoom(room, alice).map { it.userPublicKey })
        assertEquals(listOf(bob), dao.getOwnSessionsForChatRoom(room, bob).map { it.userPublicKey })
        assertEquals(listOf(ceremony), dao.getKeyHoldingSessions(alice).map { it.id }, "Alice's share is hers")
        assertEquals(emptyList(), dao.getKeyHoldingSessions(bob).map { it.id }, "and gives Bob no key to sign with")
        assertEquals(listOf(ceremony), dao.getCompletedSessionsForUser(alice).map { it.id })
        assertEquals(emptyList(), dao.getCompletedSessionsForUser(bob).map { it.id })
        assertEquals(listOf(bob), dao.getUnapprovedRunningSessionsFor(bob).map { it.userPublicKey })
        assertEquals(emptyList(), dao.getUnapprovedRunningSessionsFor(alice))
        assertEquals(1, dao.countMessagesByKind(ceremony, alice, hostKeyKind))
        assertEquals(0, dao.countMessagesByKind(ceremony, bob, hostKeyKind), "Alice's host key is not one Bob has heard")
        assertEquals(listOf(alice, bob).sorted(), dao.getOwnersOf(ceremony).sorted())
    }

    @Test
    fun `each profile reads its own signing session`() = runBlocking {
        seed()
        val dao = db.frostSigningSessionDao()

        assertEquals(0, dao.getLatestSessionForChatRoom(room, alice)?.signerId)
        assertEquals(1, dao.getLatestSessionForChatRoom(room, bob)?.signerId)
        assertEquals(listOf(alice), dao.getSessionsForChatRoom(room, alice).map { it.userPublicKey })
        assertEquals(listOf(bob), dao.getSessionsForChatRoom(room, bob).map { it.userPublicKey })
        assertEquals(listOf(bob), dao.getOpenSessionsForKey(ceremony, bob).map { it.userPublicKey })
        assertEquals(listOf("a0".repeat(32)), dao.getItems(signing, alice).map { it.nonceRandom })
        assertEquals(listOf("b0".repeat(32)), dao.getItems(signing, bob).map { it.nonceRandom }, "each signs with its own nonce")
        assertEquals(1, dao.countSignedItems(signing, alice))
        assertEquals(0, dao.countSignedItems(signing, bob), "Alice's signature is not a tally of Bob's")
        assertEquals(1, dao.countItems(signing, bob))
        assertEquals(listOf(alice, bob).sorted(), dao.getOwnersOfSession(signing).sorted())
    }
}
