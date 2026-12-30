package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.PromotionEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents

class ShareRepairReplayJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() {
        RoomAdmins.override = null
        db.close()
    }

    @Test
    fun `replayPending accepts REQUEST once table extends and replays out-of-order SHARE`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        val aliceKeyPair = KeyPair()
        val bobKeyPair = KeyPair()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, bob.hex, "Bob")
        val roomId = alice.createGroup("governed")
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = alice.hex,
                subject = "governed",
                description = null,
                mlsGroupState = null,
            )
        )
        db.participantDao().upsert(
            listOf(
                Participant(chatRoomId = roomId, participantPublicKey = alice.hex, relayHint = null, joinedEpoch = 0L),
                Participant(chatRoomId = roomId, participantPublicKey = bob.hex, relayHint = null, joinedEpoch = 1L),
            )
        )

        val keyId = "a".repeat(64)
        val pk = "02" + "1".repeat(64)
        val aliceHost = ChillDkgRitualManager.deriveHostPublicKey(aliceKeyPair.privKey!!).value.toHex()
        val bobHost = ChillDkgRitualManager.deriveHostPublicKey(bobKeyPair.privKey!!).value.toHex()
        db.dkgSessionDao().upsert(
            DkgSession(
                id = keyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice.hex,
                userPublicKey = alice.hex,
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = aliceHost,
                round1Random = "00".repeat(32),
                round2AuxRandom = "00".repeat(32),
                thresholdPublicKey = pk,
                publicShares = listOf(pk, pk, pk).joinToString(","),
            )
        )
        listOf(
            alice.hex to aliceHost,
            "b".repeat(64) to ("02" + "2".repeat(64)),
            "c".repeat(64) to ("02" + "3".repeat(64)),
        ).forEach { (memberHex, memberHost) ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = keyId,
                    userPublicKey = alice.hex,
                    participantPublicKey = memberHex,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = memberHost,
                ),
            )
        }
        // Initially only 3 entries in the table (pre-promotion table).
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = keyId,
                userPublicKey = alice.hex,
                generation = 1,
                secretShare = null,
                publicShares = listOf(pk, pk, pk).joinToString(","),
                state = ShareGenerationState.ACTIVE,
                activatedAt = Instant.fromEpochSeconds(10L),
            )
        )
        db.keyShareDao().upsert(
            listOf(
                KeyShareMember(keyId, alice.hex, 1, 0, alice.hex, aliceHost, ShareStanding.LIVE),
                KeyShareMember(keyId, alice.hex, 1, 1, "b".repeat(64), "02" + "2".repeat(64), ShareStanding.LIVE),
                KeyShareMember(keyId, alice.hex, 1, 2, "c".repeat(64), "02" + "3".repeat(64), ShareStanding.LIVE),
            )
        )

        val sessionId = "d".repeat(64)
        val requestId = "e".repeat(64)
        val requestTags = arrayOf(
            arrayOf(ShareRepairEvents.SESSION_TAG, sessionId),
            arrayOf(ShareRepairEvents.KEY_TAG, keyId),
            arrayOf(ShareRepairEvents.GENERATION_TAG, "1"),
            arrayOf(ShareRepairEvents.TARGET_TAG, "3"),
            arrayOf(ShareRepairEvents.HELPERS_TAG, "1,2"),
            arrayOf(ShareRepairEvents.HOST_KEY_TAG, bobHost),
            arrayOf(ShareRepairEvents.N_TAG, "3"),
        )
        val shareId = "f".repeat(64)
        val shareTags = arrayOf(
            arrayOf(ShareRepairEvents.SESSION_TAG, sessionId),
            arrayOf(ShareRepairEvents.TO_TAG, alice.hex),
        )
        // Store out-of-order SHARE before REQUEST, and store REQUEST while table only has 3 entries.
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = shareId,
                publicKey = "b".repeat(64),
                kind = ShareRepairEvents.SHARE,
                createdAt = Instant.fromEpochSeconds(100L),
                tags = shareTags,
                content = "encrypted-share",
                chatRoomId = roomId,
            )
        )
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = requestId,
                publicKey = bob.hex,
                kind = ShareRepairEvents.REQUEST,
                createdAt = Instant.fromEpochSeconds(101L),
                tags = requestTags,
                content = "",
                chatRoomId = roomId,
            )
        )

        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        RoomAdmins.override = { RoomAdmins(setOf(alice.hex, bob.hex), true) }
        // Initially dropped because table has 3 entries instead of 4.
        ShareRepairManager.processRepairPayload(
            db,
            room,
            Event(requestId, bob.hex, 101L, ShareRepairEvents.REQUEST, requestTags, "", ""),
            alice.hex,
            aliceKeyPair.privKey!!,
        )
        assertNull(db.shareRepairDao().getSessionById(sessionId, alice.hex))

        // Now extend table to 4 entries with targetId=3 bound to Bob.
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = keyId,
                userPublicKey = alice.hex,
                generation = 1,
                secretShare = null,
                publicShares = listOf(pk, pk, pk, pk).joinToString(","),
                state = ShareGenerationState.ACTIVE,
                activatedAt = Instant.fromEpochSeconds(10L),
            )
        )
        db.keyShareDao().upsert(
            listOf(KeyShareMember(keyId, alice.hex, 1, 3, bob.hex, bobHost, ShareStanding.STALE))
        )

        ShareRepairManager.replayPending(db, alice.hex, aliceKeyPair.privKey!!)
        val replayed = assertNotNull(db.shareRepairDao().getSessionById(sessionId, alice.hex))
        assertEquals(ShareRepairStage.COLLECTING, replayed.stage)
        val recordedShares = db.shareRepairDao().getMessagesByKind(sessionId, alice.hex, ShareRepairEvents.SHARE)
        assertEquals(1, recordedShares.size)
        assertEquals("encrypted-share", recordedShares.first().payload)
    }

    @Test
    fun `handoversToMe distinguishes re-promotion targetId on same key and generation`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, bob.hex, "Bob")
        val roomId = alice.createGroup("governed")
        val bobBundle = bob.makeBundle()
        alice.commitLocally(roomId) {
            alice.manager.addMember(roomId, bobBundle.keyPackage.toTlsBytes())
        }
        alice.commitLocally(roomId) {
            val staged = alice.manager.stageAppDataUpdate(
                roomId,
                AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.ofHex(listOf(alice.hex, bob.hex)).encode(),
            )
            alice.manager.installState(roomId, staged.pendingState)
            staged.result
        }
        val stateHex = assertNotNull(alice.manager.getGroup(roomId)).saveState().encodeTls().toHex()
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = bob.hex,
                subject = "governed",
                description = null,
                mlsGroupState = stateHex,
            )
        )

        val keyId = "a".repeat(64)
        val pk = "02" + "1".repeat(64)
        db.dkgSessionDao().upsert(
            DkgSession(
                id = keyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice.hex,
                userPublicKey = bob.hex,
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "02" + "9".repeat(64),
                round1Random = "00".repeat(32),
                round2AuxRandom = "00".repeat(32),
                thresholdPublicKey = pk,
            )
        )
        // Stuck session from an earlier promotion at targetId = 3.
        db.shareRepairDao().upsert(
            ShareRepairSession(
                id = "1".repeat(64),
                chatRoomId = roomId,
                dkgSessionId = keyId,
                generation = 1,
                targetId = 3,
                targetPublicKey = bob.hex,
                targetHostPublicKey = "02" + "9".repeat(64),
                helperIds = "0,1",
                userPublicKey = bob.hex,
                stage = ShareRepairStage.COLLECTING,
                sessionRandom = "00".repeat(32),
                nParticipants = 3,
            )
        )

        val handoverId = "2".repeat(64)
        val fiveSharesJson = listOf(pk, pk, pk, pk, pk).joinToString(",") { "\"$it\"" }
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "4".repeat(64),
                publicKey = alice.hex,
                kind = PromotionEvents.OFFER,
                createdAt = Instant.fromEpochSeconds(199L),
                tags = PromotionEvents.offerTags(roomId, bob.hex),
                content = "",
                chatRoomId = roomId,
            )
        )
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = handoverId,
                publicKey = alice.hex,
                kind = PromotionEvents.HANDOVER,
                createdAt = Instant.fromEpochSeconds(200L),
                tags = PromotionEvents.handoverTags(roomId, bob.hex),
                content = """{"key":"$keyId","generation":1,"publicShares":[$fiveSharesJson]}""",
                chatRoomId = roomId,
            )
        )

        val pending = PromotionManager.handoversToMe(db, bob.hex)
        assertEquals(listOf(handoverId), pending.map { it.id })

        // Once a session for targetId = 4 exists, handoversToMe no longer returns it.
        db.shareRepairDao().upsert(
            ShareRepairSession(
                id = "3".repeat(64),
                chatRoomId = roomId,
                dkgSessionId = keyId,
                generation = 1,
                targetId = 4,
                targetPublicKey = bob.hex,
                targetHostPublicKey = "02" + "9".repeat(64),
                helperIds = "0,1",
                userPublicKey = bob.hex,
                stage = ShareRepairStage.COLLECTING,
                sessionRandom = "00".repeat(32),
                nParticipants = 4,
            )
        )
        assertTrue(PromotionManager.handoversToMe(db, bob.hex).isEmpty())
    }
}
