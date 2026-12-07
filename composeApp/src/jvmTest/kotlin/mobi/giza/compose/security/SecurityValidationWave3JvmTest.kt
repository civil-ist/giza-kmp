package mobi.giza.compose.security

import androidx.room3.Room
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.bitcoin.crypto.frost.SecretNonce
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import okio.Path.Companion.toPath

/**
 * Wave 3 security validation regressions:
 * - H2 residual: FROST signing session/item state is cryptographically bound via
 *   `FrostSigningSessionLedger` into `DatabaseStateEpoch.stateMac` (`giza-db-state-epoch-v2`) and
 *   anchored out-of-DB in platform monotonic epoch storage so restoring a pre-signing row snapshot
 *   or deleting a session row while leaving `DatabaseStateEpoch` untouched fails closed without
 *   reusing `nonceRandom` under a second aggregate.
 * - M13 partial: `GizaDatabase.wipeData()` deletes all user/protocol rows under a monotonic state
 *   advance, clears live `MarmotEngine` / `MlsGroupCache`, compacts via `VACUUM`, and verifies
 *   `PRAGMA wal_checkpoint(TRUNCATE)` so plaintext/ciphertext canaries vanish from disk and
 *   pre-wipe snapshots cannot be replayed.
 */
class SecurityValidationWave3JvmTest {
    private val tempDirs = mutableListOf<File>()

    private fun newDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @AfterTest
    fun cleanup() {
        JvmKeyStore.lock()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun openPersistent(appDir: File): GizaDatabase {
        val dbFile = File(appDir, "aux.db")
        val builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath)
        return getRoomDatabase(
            builder = builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(appDir.absolutePath.toPath()),
        )
    }

    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("2c0ffee0000000000000000000000000000000000000000000000000000000b2"),
        ),
        nParticipants = 3,
        threshold = 2,
    )
    private val thresholdPublicKey: HexKey = keyMaterial.thresholdPublicKey.value.toHex()
    private val roomId: HexKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    private val ceremonyId: String = "wave3-ceremony".padEnd(64, '0')
    private val members: List<HexKey> = listOf("a", "b", "c").map { it.repeat(64) }
    private val hostKeys: List<HexKey> = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }
    private val alice = members[0]
    private val bob = members[1]
    private val carol = members[2]

    private suspend fun seedFrostSignerDevice(db: GizaDatabase): LocalChatRoom {
        val localParticipants = members.mapIndexed { idx, pk ->
            val evId = "e$idx".padEnd(64, '1')
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = evId,
                    pubKey = pk,
                    createdAt = Instant.fromEpochSeconds(1_700_000_000L),
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            val profile = Profile(publicKey = pk, userName = "m$idx", nostrEventId = evId)
            db.profileDao().upsert(profile)
            LocalParticipant(
                participant = Participant(
                    chatRoomId = roomId,
                    participantPublicKey = pk,
                    relayHint = null,
                    joinedEpoch = 0L,
                ),
                profile = profile,
            )
        }
        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = alice,
            subject = "Wave3 FROST Room",
            description = null,
            mlsGroupState = null,
        )
        db.chatRoomDao().upsert(chatRoom)
        db.participantDao().upsert(localParticipants.map { it.participant })

        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice,
                userPublicKey = alice,
                threshold = 2,
                participantCount = 3,
                participantPublicKeys = members.joinToString(","),
                hostPublicKey = hostKeys[0],
                round1Random = "11".repeat(32),
                round2AuxRandom = "22".repeat(32),
                stage = DkgRitualStage.COMPLETE,
                thresholdPublicKey = thresholdPublicKey,
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
                secretShare = keyMaterial.secretShares[0].value.toHex(),
            ),
        )
        members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[i],
                ),
            )
        }
        return LocalChatRoom(chatRoom = chatRoom, localParticipants = localParticipants)
    }

    private fun publicNonceOf(member: HexKey, eventId: HexKey, saltDigit: Char = '1'): String {
        val index = members.indexOf(member)
        val cache = SharedKeyDerivation
            .derive(thresholdPublicKey, SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH)
            .cache
        val (_, publicNonce) = SecretNonce.generate(
            sessionRandom = ByteVector32("b".repeat(62) + saltDigit + "${index + 1}"),
            secretShare = keyMaterial.secretShares[index],
            publicShare = keyMaterial.publicShares[index],
            tweakedThresholdPublicKey = cache.tweakedPublicKey,
            message = ByteVector(eventId.hexToByteArray()),
            extraInput = null,
        )
        return publicNonce.data.toHex()
    }

    @Test
    fun `H2 residual - replaying pre-signing FROST session and item snapshot with untouched DatabaseStateEpoch fails closed without second partial signature`() = runBlocking<Unit> {
        val appDir = newDir("giza-wave3-h2-frost-replay")
        JvmKeyStore.unlock("wave3-h2-passphrase".toCharArray(), appDir)

        var sessionId = ""
        var rawPreSessionSnapshot: FrostSigningSession? = null
        var rawPreItemSnapshot: FrostSigningItem? = null
        var rawPostSessionSnapshot: FrostSigningSession? = null
        var rawPostItemSnapshot: FrostSigningItem? = null

        val db = openPersistent(appDir)
        try {
            val localRoom = seedFrostSignerDevice(db)

            // 1. Alice proposes a real FROST signing session (approved, live nonceRandom stored, not yet signed).
            val proposed = FrostSigningManager.proposeSigning(
                database = db,
                localChatRoom = localRoom,
                userPublicKey = alice,
                kind = 1,
                tags = emptyArray(),
                content = "Wave 3 H2 residual signing target",
            )
            sessionId = proposed.id
            val eventId = db.frostSigningSessionDao().getItems(sessionId).single().eventId
            assertTrue(db.frostSigningSessionDao().getItems(sessionId).single().nonceRandom.isNotEmpty())

            // Snapshot exact raw encrypted/authenticated pre-signing session + item rows.
            rawPreSessionSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId))
            rawPreItemSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getItem(sessionId, 0))
            assertNotNull(rawPreSessionSnapshot!!.stateAuthMac)
            assertNull(rawPreSessionSnapshot!!.ownPartialSignedAt)

            // Deliver Bob's public nonce #1 so threshold (2-of-3) is met for aggregate #1.
            db.frostSigningSessionDao().upsert(
                FrostSignerMessage(
                    sessionId = sessionId,
                    signerPublicKey = bob,
                    kind = FrostSigningEvents.NONCE,
                    payload = publicNonceOf(bob, eventId, saltDigit = '1'),
                ),
            )

            val epochBeforeFirstPartial = db.secretCipherHolder.currentCommittedStateEpoch()

            // 2. Honest device settles SIGNER_SET and emits partial signature #1 via resumeAnswered.
            FrostSigningManager.resumeAnswered(db, localRoom)

            val epochAfterFirstPartial = db.secretCipherHolder.currentCommittedStateEpoch()
            assertTrue(epochAfterFirstPartial > epochBeforeFirstPartial, "Partial signature must advance monotonic epoch")
            val partial1Msg = assertNotNull(
                db.frostSigningSessionDao().getMessage(sessionId, FrostSigningEvents.PARTIAL_SIGNATURE, alice),
                "First partial signature must be recorded",
            )
            assertTrue(partial1Msg.payload.isNotBlank())
            assertEquals("", db.frostSigningSessionDao().getItems(sessionId).single().nonceRandom)
            assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId)?.ownPartialSignedAt)

            rawPostSessionSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId))
            rawPostItemSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getItem(sessionId, 0))
            val outboundPartialsAfterFirstSign = db.giftWrapPayloadDao().getAllGiftWrapUnsigned()
                .count { it.kind == FrostSigningEvents.PARTIAL_SIGNATURE }
            assertEquals(1, outboundPartialsAfterFirstSign)

            // 3. ATTACK A (H2 residual): Restore pre-signing FrostSigningSession + FrostSigningItem rows,
            //    delete PARTIAL_SIGNATURE + SIGNER_SET + Bob's nonce, and inject Carol's distinct nonce
            //    (attempting to make Alice reuse the same nonceRandom under a second aggregate!),
            //    while leaving DatabaseStateEpoch untouched!
            db.rawFrostSigningSessionDao().upsert(rawPreSessionSnapshot!!)
            db.rawFrostSigningSessionDao().upsert(rawPreItemSnapshot!!)
            db.useWriterConnection { tx ->
                tx.usePrepared(
                    "DELETE FROM `FrostSignerMessage` WHERE `sessionId` = ? AND `kind` IN (?, ?)",
                ) { stmt ->
                    stmt.bindText(1, sessionId)
                    stmt.bindLong(2, FrostSigningEvents.PARTIAL_SIGNATURE.toLong())
                    stmt.bindLong(3, FrostSigningEvents.SIGNER_SET.toLong())
                    stmt.step()
                }
                tx.usePrepared(
                    "DELETE FROM `FrostSignerMessage` WHERE `sessionId` = ? AND `signerPublicKey` = ?",
                ) { stmt ->
                    stmt.bindText(1, sessionId)
                    stmt.bindText(2, bob)
                    stmt.step()
                }
            }
            db.frostSigningSessionDao().upsert(
                FrostSignerMessage(
                    sessionId = sessionId,
                    signerPublicKey = carol,
                    kind = FrostSigningEvents.NONCE,
                    payload = publicNonceOf(carol, eventId, saltDigit = '9'),
                ),
            )

            // (a) Direct DAO reads MUST fail closed with DatabaseStateRollbackException!
            assertFailsWith<DatabaseStateRollbackException> {
                db.frostSigningSessionDao().getSessionById(sessionId)
            }
            assertFailsWith<DatabaseStateRollbackException> {
                db.frostSigningSessionDao().getItems(sessionId)
            }

            // (b) Live FrostSigningManager.resumeAnswered MUST NOT sign a second partial signature!
            FrostSigningManager.resumeAnswered(db, localRoom)
            assertNull(
                db.frostSigningSessionDao().getMessage(sessionId, FrostSigningEvents.PARTIAL_SIGNATURE, alice),
                "Replayed pre-signing snapshot must NEVER emit a second PARTIAL_SIGNATURE",
            )
            val outboundPartialsAfterReplayAttempt = db.giftWrapPayloadDao().getAllGiftWrapUnsigned()
                .count { it.kind == FrostSigningEvents.PARTIAL_SIGNATURE }
            assertEquals(
                outboundPartialsAfterFirstSign,
                outboundPartialsAfterReplayAttempt,
                "Zero new outbound PARTIAL_SIGNATURE payloads may be queued on replay",
            )
            // Direct write attempt against the replayed row ALSO fails closed!
            assertFailsWith<DatabaseStateRollbackException> {
                db.frostSigningSessionDao().upsert(rawPreSessionSnapshot!!.copy(signerIds = "0,2"))
            }
        } finally {
            db.close()
        }

        // (c) Cold reopen of GizaDatabase with the replayed pre-signing row still on disk MUST fail closed!
        openPersistent(appDir).let { reopenedWithReplay ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    reopenedWithReplay.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                reopenedWithReplay.close()
            }
        }

        // 4. ATTACK B: Restore post-signing rows so DB opens cleanly, then DELETE FrostSigningSession
        //    directly in SQLite while leaving DatabaseStateEpoch untouched -> fails closed on hot read/write & cold reopen!
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).let { rawConn ->
            try {
                val postS = rawPostSessionSnapshot!!
                val postI = rawPostItemSnapshot!!
                rawConn.prepare(
                    "UPDATE `FrostSigningSession` SET `stage` = ?, `signerIds` = ?, `ownPartialSignedAt` = ?, `updatedAt` = ?, `stateAuthMac` = ? WHERE `id` = ?",
                ).use { stmt ->
                    stmt.bindText(1, postS.stage.name)
                    if (postS.signerIds == null) stmt.bindNull(2) else stmt.bindText(2, postS.signerIds!!)
                    stmt.bindLong(3, postS.ownPartialSignedAt!!.epochSeconds)
                    stmt.bindLong(4, postS.updatedAt.epochSeconds)
                    stmt.bindText(5, postS.stateAuthMac!!)
                    stmt.bindText(6, sessionId)
                    stmt.step()
                }
                rawConn.prepare(
                    "UPDATE `FrostSigningItem` SET `nonceRandom` = ?, `aggregatedNonce` = ? WHERE `sessionId` = ? AND `itemIndex` = 0",
                ).use { stmt ->
                    stmt.bindText(1, postI.nonceRandom)
                    if (postI.aggregatedNonce == null) stmt.bindNull(2) else stmt.bindText(2, postI.aggregatedNonce!!)
                    stmt.bindText(3, sessionId)
                    stmt.step()
                }
            } finally {
                rawConn.close()
            }
        }

        openPersistent(appDir).let { healthyReopen ->
            try {
                assertEquals("", healthyReopen.frostSigningSessionDao().getItems(sessionId).single().nonceRandom)
                healthyReopen.useWriterConnection { tx ->
                    tx.usePrepared("DELETE FROM `FrostSigningSession` WHERE `id` = ?") { stmt ->
                        stmt.bindText(1, sessionId)
                        stmt.step()
                    }
                }
                assertFailsWith<DatabaseStateRollbackException> {
                    healthyReopen.frostSigningSessionDao().getSessionById(sessionId)
                }
                assertFailsWith<DatabaseStateRollbackException> {
                    healthyReopen.frostSigningSessionDao().getSessionIdsForChatRoom(roomId)
                }
            } finally {
                healthyReopen.close()
            }
        }

        openPersistent(appDir).let { reopenedDeleted ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    reopenedDeleted.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                reopenedDeleted.close()
            }
        }

        // 5. ATTACK C: Downgrading DatabaseStateEpoch.stateMac to legacy v1 (`giza-db-state-epoch-v1`)
        //    after v2 anchor has been recorded MUST fail closed even if FrostSigningSessionLedger is emptied!
        val loadedDek = assertNotNull(
            DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
        )
        val legacyV1Mac: String
        try {
            val cipher = DatabaseSecretCipher(loadedDek.dek)
            val anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loadedDek.dek)
            val currentEpoch = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { c ->
                DatabaseStateEpochAuth.readRow(c)!!.epoch
            }
            legacyV1Mac = cipher.computeMacHex("giza-db-state-epoch-v1", "$anchorId:$currentEpoch".encodeToByteArray())
            cipher.destroy()
        } finally {
            loadedDek.dek.fill(0)
        }
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { rawConn ->
            rawConn.execSQL("DELETE FROM `FrostSigningSessionLedger`")
            rawConn.prepare("UPDATE `DatabaseStateEpoch` SET `stateMac` = ? WHERE `id` = 0").use { stmt ->
                stmt.bindText(1, legacyV1Mac)
                stmt.step()
            }
        }
        openPersistent(appDir).let { downgradedV1 ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    downgradedV1.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                downgradedV1.close()
            }
        }
    }

    @Test
    fun `M13 - wipeData clears all user tables resets live MarmotEngine truncates WAL scrubs disk and advances monotonic epoch`() = runBlocking<Unit> {
        val appDir = newDir("giza-wave3-m13-wipedata")
        val snapshotDir = newDir("giza-wave3-m13-prewipe-snapshot")
        JvmKeyStore.unlock("wave3-m13-passphrase".toCharArray(), appDir)

        val plaintextCanary = "M13_WIPEDATA_CANARY_PLAINTEXT_SECRET_99112233"
        val standIn = MarmotStandIn()
        var preWipeEpoch = 0L
        var mlsRoutingId = ""

        val db = openPersistent(appDir)
        try {
            seedFrostSignerDevice(db)
            mlsRoutingId = standIn.createGroup("wipe-test")
            val mlsStateHex = assertNotNull(standIn.manager.getGroup(mlsRoutingId)).saveState().encodeTls().toHex()
            db.chatRoomDao().upsert(
                ChatRoom(
                    id = mlsRoutingId,
                    userPublicKey = alice,
                    subject = "MLS Wipe Room",
                    description = null,
                    mlsGroupState = mlsStateHex,
                ),
            )
            // Populate in-memory MarmotEngine + MlsGroupCache before wipeData().
            assertNotNull(db.marmotEngine.groupFor(mlsRoutingId))

            val now = Clock.System.now()
            db.frostSigningSessionDao().upsertSessionAndItems(
                FrostSigningSession(
                    id = "wipe-frost-session",
                    chatRoomId = roomId,
                    coordinatorPublicKey = bob,
                    userPublicKey = alice,
                    dkgSessionId = ceremonyId,
                    threshold = 2,
                    participantCount = 3,
                    signerId = 0,
                    stage = FrostSigningStage.COLLECTING_NONCES,
                    createdAt = now,
                    updatedAt = now,
                ),
                listOf(
                    FrostSigningItem(
                        sessionId = "wipe-frost-session",
                        itemIndex = 0,
                        unsignedEventJson = """{"content":"wipe"}""",
                        eventId = "ab".repeat(32),
                        nonceRandom = "cd".repeat(32),
                    ),
                ),
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    chatRoomId = roomId,
                    senderPublicKey = alice,
                    isUserMessage = true,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    content = plaintextCanary,
                    createdAt = now,
                ),
            )

            preWipeEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
            // Snapshot pre-wipe aux.db + WAL/SHM to verify post-wipe rollback protection.
            appDir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .forEach { src -> src.copyTo(File(snapshotDir, src.name), overwrite = true) }

            // Execute wipeData()!
            db.wipeData()

            val postWipeEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
            assertTrue(postWipeEpoch > preWipeEpoch, "wipeData() must advance monotonic DatabaseStateEpoch")
            assertNull(db.chatRoomDao().findChatRoomById(roomId))
            assertNull(db.chatRoomDao().findChatRoomById(mlsRoutingId))
            assertNull(db.dkgSessionDao().getSessionById(ceremonyId))
            assertNull(db.frostSigningSessionDao().getSessionById("wipe-frost-session"))
            assertTrue(db.chatMessageDao().getChatMessagesByChatRoomId(roomId).isEmpty())
            assertNull(db.marmotEngine.groupFor(mlsRoutingId), "wipeData() must clear live MarmotEngine/MlsGroupCache state")
        } finally {
            db.close()
        }

        // Verify WAL is truncated (0 bytes or removed on close) and plaintext canary is scrubbed from all aux.db* files!
        val walFile = File(appDir, "aux.db-wal")
        assertTrue(!walFile.exists() || walFile.length() == 0L, "aux.db-wal must be truncated by wipeData()")
        val diskBytesLatin1 = appDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertFalse(
            plaintextCanary in diskBytesLatin1,
            "wipeData() must VACUUM + checkpoint-truncate freed pages so pre-wipe plaintext does not linger on disk",
        )

        // Clean post-wipe reopen succeeds at postWipeEpoch with empty tables.
        openPersistent(appDir).let { reopened ->
            try {
                assertNull(reopened.chatRoomDao().findChatRoomById(roomId))
            } finally {
                reopened.close()
            }
        }

        // Restoring the pre-wipe aux.db* snapshot against the post-wipe platform anchor MUST fail closed!
        appDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .forEach { it.delete() }
        snapshotDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .forEach { src -> src.copyTo(File(appDir, src.name), overwrite = true) }

        openPersistent(appDir).let { replayedPreWipe ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    replayedPreWipe.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                replayedPreWipe.close()
            }
        }
    }
}
