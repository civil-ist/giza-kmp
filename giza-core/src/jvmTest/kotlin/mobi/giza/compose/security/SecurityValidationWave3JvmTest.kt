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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
                    userPublicKey = alice,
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
            val eventId = db.frostSigningSessionDao().getItems(sessionId, alice).single().eventId
            assertTrue(db.frostSigningSessionDao().getItems(sessionId, alice).single().nonceRandom.isNotEmpty())

            // Snapshot exact raw encrypted/authenticated pre-signing session + item rows.
            rawPreSessionSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId, alice))
            rawPreItemSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getItem(sessionId, alice, 0))
            assertNotNull(rawPreSessionSnapshot!!.stateAuthMac)
            assertNull(rawPreSessionSnapshot!!.ownPartialSignedAt)

            // Deliver Bob's public nonce #1 so threshold (2-of-3) is met for aggregate #1.
            db.frostSigningSessionDao().upsert(
                FrostSignerMessage(
                    sessionId = sessionId,
                    userPublicKey = alice,
                    signerPublicKey = bob,
                    kind = FrostSigningEvents.NONCE,
                    payload = publicNonceOf(bob, eventId, saltDigit = '1'),
                ),
            )

            val epochBeforeFirstPartial = db.secretCipherHolder.currentCommittedStateEpoch()

            // 2. Honest device settles SIGNER_SET and emits partial signature #1 via resumeAnswered.
            FrostSigningManager.resumeAnswered(db, localRoom, alice)

            val epochAfterFirstPartial = db.secretCipherHolder.currentCommittedStateEpoch()
            assertTrue(epochAfterFirstPartial > epochBeforeFirstPartial, "Partial signature must advance monotonic epoch")
            val partial1Msg = assertNotNull(
                db.frostSigningSessionDao().getMessage(sessionId, alice, FrostSigningEvents.PARTIAL_SIGNATURE, alice),
                "First partial signature must be recorded",
            )
            assertTrue(partial1Msg.payload.isNotBlank())
            assertEquals("", db.frostSigningSessionDao().getItems(sessionId, alice).single().nonceRandom)
            assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, alice)?.ownPartialSignedAt)

            rawPostSessionSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId, alice))
            rawPostItemSnapshot = assertNotNull(db.rawFrostSigningSessionDao().getItem(sessionId, alice, 0))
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
                    userPublicKey = alice,
                    signerPublicKey = carol,
                    kind = FrostSigningEvents.NONCE,
                    payload = publicNonceOf(carol, eventId, saltDigit = '9'),
                ),
            )

            // (a) Direct DAO reads MUST fail closed with DatabaseStateRollbackException!
            assertFailsWith<DatabaseStateRollbackException> {
                db.frostSigningSessionDao().getSessionById(sessionId, alice)
            }
            assertFailsWith<DatabaseStateRollbackException> {
                db.frostSigningSessionDao().getItems(sessionId, alice)
            }

            // (b) Live FrostSigningManager.resumeAnswered MUST NOT sign a second partial signature!
            FrostSigningManager.resumeAnswered(db, localRoom, alice)
            assertNull(
                db.frostSigningSessionDao().getMessage(sessionId, alice, FrostSigningEvents.PARTIAL_SIGNATURE, alice),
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
                assertEquals("", healthyReopen.frostSigningSessionDao().getItems(sessionId, alice).single().nonceRandom)
                healthyReopen.useWriterConnection { tx ->
                    tx.usePrepared("DELETE FROM `FrostSigningSession` WHERE `id` = ?") { stmt ->
                        stmt.bindText(1, sessionId)
                        stmt.step()
                    }
                }
                assertFailsWith<DatabaseStateRollbackException> {
                    healthyReopen.frostSigningSessionDao().getSessionById(sessionId, alice)
                }
                assertFailsWith<DatabaseStateRollbackException> {
                    healthyReopen.frostSigningSessionDao().getSessionIdsForChatRoom(roomId, alice)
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
                        userPublicKey = alice,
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
            assertNull(db.dkgSessionDao().getSessionById(ceremonyId, alice))
            assertNull(db.frostSigningSessionDao().getSessionById("wipe-frost-session", alice))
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

    @Test
    fun `GPT-P1 - concurrent FROST session and item writes interleaved with DAO reads and Flow observers never throw split-snapshot rollback errors`() =
        runBlocking<Unit> {
            val appDir = newDir("giza-wave3-frost-mvcc")
            JvmKeyStore.unlock("wave3-mvcc-passphrase".toCharArray(), appDir)
            val db = openPersistent(appDir)
            try {
                seedFrostSignerDevice(db)
                val sessionCount = 6
                val baseTime = Instant.fromEpochSeconds(1_700_050_000L)
                for (i in 0 until sessionCount) {
                    val sid = "mvcc-session-$i".padEnd(64, '0')
                    db.frostSigningSessionDao().upsertSessionAndItems(
                        session = FrostSigningSession(
                            id = sid,
                            chatRoomId = roomId,
                            coordinatorPublicKey = alice,
                            userPublicKey = alice,
                            dkgSessionId = ceremonyId,
                            threshold = 2,
                            participantCount = 3,
                            signerId = 1,
                            stage = FrostSigningStage.COLLECTING_NONCES,
                            createdAt = baseTime,
                            updatedAt = baseTime,
                        ),
                        items = listOf(
                            FrostSigningItem(
                                sessionId = sid,
                                userPublicKey = alice,
                                itemIndex = 0,
                                unsignedEventJson = """{"idx":$i}""",
                                eventId = "f$i".padEnd(64, 'a'),
                                nonceRandom = "${(i + 1).toString(16).padStart(2, '0')}".repeat(32),
                            ),
                        ),
                    )
                }

                val targetSid = "mvcc-session-0".padEnd(64, '0')
                val stopObservers = java.util.concurrent.atomic.AtomicBoolean(false)
                val observedErrors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
                val obs1Ready = kotlinx.coroutines.CompletableDeferred<Unit>()
                val obs2Ready = kotlinx.coroutines.CompletableDeferred<Unit>()
                val obs3Ready = kotlinx.coroutines.CompletableDeferred<Unit>()
                val obs1Emissions = java.util.concurrent.atomic.AtomicInteger(0)
                val obs2Emissions = java.util.concurrent.atomic.AtomicInteger(0)
                val obs3Emissions = java.util.concurrent.atomic.AtomicInteger(0)

                coroutineScope {
                    val obs1 = launch(Dispatchers.Default) {
                        try {
                            db.frostSigningSessionDao().observeSessionById(targetSid, alice).collect {
                                obs1Emissions.incrementAndGet()
                                obs1Ready.complete(Unit)
                                if (stopObservers.get()) throw CancellationException()
                            }
                        } catch (_: CancellationException) {
                        } catch (t: Throwable) {
                            obs1Ready.completeExceptionally(t)
                            observedErrors.add(t)
                        }
                    }
                    val obs2 = launch(Dispatchers.Default) {
                        try {
                            db.frostSigningSessionDao().observeSessionsForChatRoom(roomId, alice).collect { list ->
                                assertTrue(list.isNotEmpty())
                                obs2Emissions.incrementAndGet()
                                obs2Ready.complete(Unit)
                                if (stopObservers.get()) throw CancellationException()
                            }
                        } catch (_: CancellationException) {
                        } catch (t: Throwable) {
                            obs2Ready.completeExceptionally(t)
                            observedErrors.add(t)
                        }
                    }
                    val obs3 = launch(Dispatchers.Default) {
                        try {
                            db.frostSigningSessionDao().observeItems(targetSid, alice).collect { items ->
                                assertEquals(1, items.size)
                                obs3Emissions.incrementAndGet()
                                obs3Ready.complete(Unit)
                                if (stopObservers.get()) throw CancellationException()
                            }
                        } catch (_: CancellationException) {
                        } catch (t: Throwable) {
                            obs3Ready.completeExceptionally(t)
                            observedErrors.add(t)
                        }
                    }

                    // Ensure all 3 Flow observers have emitted initial snapshots BEFORE starting concurrent writes.
                    obs1Ready.await()
                    obs2Ready.await()
                    obs3Ready.await()

                    // Hammer concurrent writers (both benign reseals and epoch-ratcheting partial-sign/complete transitions)
                    // alongside 4 concurrent reader coroutines across all DAO read methods.
                    val writerJob = launch(Dispatchers.Default) {
                        for (round in 1..25) {
                            for (i in 0 until sessionCount) {
                                val sid = "mvcc-session-$i".padEnd(64, '0')
                                val cur = assertNotNull(db.frostSigningSessionDao().getSessionById(sid, alice))
                                val ts = Instant.fromEpochSeconds(1_700_050_000L + round * 10L + i)
                                if (round == 12 && i % 2 == 0) {
                                    // Trigger genuine monotonic platform epoch ratchet mid-race!
                                    val curItem = db.frostSigningSessionDao().getItems(sid, alice).single()
                                    db.frostSigningSessionDao().recordOwnPartialAndWipeSessionNonces(
                                        session = cur.copy(
                                            stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                                            signerIds = "1,2",
                                            signApprovedAt = ts,
                                            ownPartialSignedAt = ts,
                                            updatedAt = ts,
                                        ),
                                        wipedItems = listOf(
                                            curItem.copy(
                                                nonceRandom = "",
                                                aggregatedNonce = "02" + "11".repeat(32),
                                            ),
                                        ),
                                        message = FrostSignerMessage(
                                            sessionId = sid,
                                            userPublicKey = alice,
                                            signerPublicKey = alice,
                                            kind = FrostSigningEvents.PARTIAL_SIGNATURE,
                                            payload = "partial",
                                            createdAt = ts,
                                        ),
                                    )
                                } else {
                                    db.frostSigningSessionDao().upsert(
                                        cur.copy(
                                            resentAt = ts,
                                            updatedAt = ts,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    val readerJobs = (0 until 4).map { readerIdx ->
                        launch(Dispatchers.Default) {
                            var iter = 0
                            while (writerJob.isActive) {
                                val sid = "mvcc-session-${(readerIdx + iter) % sessionCount}".padEnd(64, '0')
                                assertNotNull(db.frostSigningSessionDao().getSessionById(sid, alice))
                                assertEquals(1, db.frostSigningSessionDao().getItems(sid, alice).size)
                                assertNotNull(db.frostSigningSessionDao().getItem(sid, alice, 0))
                                assertEquals(sessionCount, db.frostSigningSessionDao().getSessionsForChatRoom(roomId, alice).size)
                                assertEquals(sessionCount, db.frostSigningSessionDao().getSessionIdsForChatRoom(roomId, alice).size)
                                assertNotNull(db.frostSigningSessionDao().getLatestSessionForChatRoom(roomId, alice))
                                db.frostSigningSessionDao().getOpenUnansweredSessionsFor(alice)
                                db.frostSigningSessionDao().getOpenSessionsForKey(ceremonyId, alice)
                                iter += 1
                            }
                        }
                    }

                    writerJob.join()
                    readerJobs.forEach { it.join() }
                    stopObservers.set(true)
                    obs1.cancel()
                    obs2.cancel()
                    obs3.cancel()
                    obs1.join()
                    obs2.join()
                    obs3.join()
                }

                assertTrue(
                    observedErrors.isEmpty(),
                    "Concurrent FROST Flow observers must never fail with false split-snapshot rollback errors, got: $observedErrors",
                )
                assertTrue(obs1Emissions.get() > 1, "observeSessionById must emit updates during concurrent writes")
                assertTrue(obs2Emissions.get() > 1, "observeSessionsForChatRoom must emit updates during concurrent writes")
                assertTrue(obs3Emissions.get() > 1, "observeItems must emit updates during concurrent writes")
            } finally {
                db.close()
            }
        }

    @Test
    fun `Kimi-P1 1 - wipeData blocked by busy WAL reader leaves platform epoch pending and cold reopen enforces WAL and VACUUM scrub before retiring epoch`() =
        runBlocking<Unit> {
            val appDir = newDir("giza-wave3-wipe-busy-reader")
            JvmKeyStore.unlock("wave3-busy-wipe-passphrase".toCharArray(), appDir)
            val plaintextCanary = "BUSY_READER_WIPE_CANARY_9911223344"

            val db = openPersistent(appDir)
            var preWipeEpoch = 0L
            var anchorId = ""
            var rawReader: androidx.sqlite.SQLiteConnection? = null
            try {
                seedFrostSignerDevice(db)
                db.chatMessageDao().upsert(
                    ChatMessage(
                        chatRoomId = roomId,
                        senderPublicKey = alice,
                        isUserMessage = true,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = null,
                        marmotInnerEventId = null,
                        content = plaintextCanary,
                        createdAt = Instant.fromEpochSeconds(1_700_000_999L),
                    ),
                )
                // Force canary into main DB pages before opening a pinned WAL reader snapshot.
                assertTrue(db.scrubFreedPagesVerified())
                preWipeEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
                anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())

                // Pin an older WAL read snapshot via a second raw SQLite connection holding an open read transaction.
                rawReader = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
                rawReader.execSQL("BEGIN DEFERRED")
                rawReader.prepare("SELECT COUNT(*) FROM `ChatMessage`").use { stmt ->
                    assertTrue(stmt.step())
                    assertEquals(1L, stmt.getLong(0))
                }

                // wipeData() deletes all rows & commits C+1 to SQLite, then MUST fail closed during
                // wal_checkpoint(TRUNCATE) WITHOUT retiring platform epoch C!
                assertFailsWith<DatabaseSecretKeyException> {
                    db.wipeData()
                }

                val pendingSnapshot = assertNotNull(
                    loadPlatformStateEpoch(anchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
                )
                assertEquals(
                    preWipeEpoch,
                    pendingSnapshot.committedEpoch,
                    "Platform committedEpoch MUST stay at C while WAL scrub is blocked by a busy reader",
                )
                assertEquals(
                    preWipeEpoch + 1L,
                    pendingSnapshot.pendingEpoch,
                    "Platform pendingEpoch MUST remain staged at [C, C+1] so cold reopen runs verified WAL+VACUUM scrub",
                )
            } finally {
                runCatching { db.close() }
            }

            try {
                // Simulate crash & cold reopen while the external reader STILL holds the old WAL frame open:
                // reopen MUST ALSO fail closed without retiring C!
                openPersistent(appDir).let { blockedReopen ->
                    try {
                        assertFailsWith<DatabaseSecretKeyException> {
                            blockedReopen.chatRoomDao().findChatRoomById(roomId)
                        }
                    } finally {
                        runCatching { blockedReopen.close() }
                    }
                }
                val stillPending = assertNotNull(
                    loadPlatformStateEpoch(anchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
                )
                assertEquals(preWipeEpoch + 1L, stillPending.pendingEpoch)
            } finally {
                runCatching { rawReader?.execSQL("COMMIT") }
                runCatching { rawReader?.close() }
            }

            // Once the busy reader releases its WAL lock, cold reopen automatically completes
            // checkpoint(TRUNCATE) -> VACUUM -> checkpoint(TRUNCATE), purges the canary from disk,
            // and retires platform epoch C -> C+1!
            openPersistent(appDir).let { cleanReopen ->
                try {
                    assertNull(cleanReopen.chatRoomDao().findChatRoomById(roomId))
                    assertEquals(preWipeEpoch + 1L, cleanReopen.secretCipherHolder.currentCommittedStateEpoch())
                } finally {
                    cleanReopen.close()
                }
            }

            val finalized = assertNotNull(
                loadPlatformStateEpoch(anchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
            )
            assertEquals(preWipeEpoch + 1L, finalized.committedEpoch)
            assertNull(finalized.pendingEpoch)

            val diskBytesLatin1 = appDir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
            assertFalse(
                plaintextCanary in diskBytesLatin1,
                "Cold-open pending-epoch recovery after busy wipeData must scrub canary bytes from aux.db*",
            )
        }

    @Test
    fun `Kimi-P1 2 - deleting persisted MLS ChatRoom via stale ChatRoom entity with null mlsGroupState advances monotonic epoch and blocks pre-delete replay`() =
        runBlocking<Unit> {
            val appDir = newDir("giza-wave3-stale-room-delete")
            val snapshotDir = newDir("giza-wave3-stale-room-delete-snap")
            JvmKeyStore.unlock("wave3-stale-delete-passphrase".toCharArray(), appDir)

            val db = openPersistent(appDir)
            var preDeleteEpoch: Long
            var mlsRoutingId = ""
            try {
                seedFrostSignerDevice(db)
                val dana = MarmotStandIn()
                mlsRoutingId = dana.createGroup("StaleDeleteRoom")
                val mlsStateHex = dana.manager.getGroup(mlsRoutingId)!!.saveState().encodeTls().toHex()
                db.chatRoomDao().upsert(
                    ChatRoom(
                        id = mlsRoutingId,
                        userPublicKey = alice,
                        subject = "StaleDeleteRoom",
                        description = null,
                        mlsGroupState = mlsStateHex,
                    ),
                )
                assertTrue(db.scrubFreedPagesVerified())
                preDeleteEpoch = db.secretCipherHolder.currentCommittedStateEpoch()

                appDir.listFiles().orEmpty()
                    .filter { it.name.startsWith("aux.db") && it.isFile }
                    .forEach { src -> src.copyTo(File(snapshotDir, src.name), overwrite = true) }

                // Delete the persisted MLS room by passing a STALE ChatRoom instance whose in-memory
                // mlsGroupState is null while the DB row actually holds encrypted MLS state!
                db.chatRoomDao().delete(
                    ChatRoom(
                        id = mlsRoutingId,
                        userPublicKey = alice,
                        subject = "StaleDeleteRoom",
                        description = null,
                        mlsGroupState = null,
                    ),
                )
                assertEquals(
                    preDeleteEpoch + 1L,
                    db.secretCipherHolder.currentCommittedStateEpoch(),
                    "Deleting an existing ChatRoom must advance monotonic epoch even if caller's entity has mlsGroupState = null",
                )
            } finally {
                db.close()
            }

            // Replaying pre-delete aux.db* snapshot must fail closed!
            appDir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .forEach { it.delete() }
            snapshotDir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .forEach { src -> src.copyTo(File(appDir, src.name), overwrite = true) }

            openPersistent(appDir).let { replayed ->
                try {
                    assertFailsWith<DatabaseStateRollbackException> {
                        replayed.chatRoomDao().findChatRoomById(mlsRoutingId)
                    }
                } finally {
                    replayed.close()
                }
            }
        }

    @Test
    fun `v59 to v60 upgrade populates FrostSigningSessionLedger upgrades legacy v1 DatabaseStateEpoch MAC to v2 and anchors stateEpochV2AnchorId`() =
        runBlocking<Unit> {
            val appDir = newDir("giza-wave3-v59-to-v60-frost-upgrade")
            JvmKeyStore.unlock("wave3-v59-v60-passphrase".toCharArray(), appDir)
            val sessionId = "v59-existing-frost-session".padEnd(64, '0')
            val ts = Instant.fromEpochSeconds(1_700_077_000L)

            // 1. Seed an authenticated database with a live FROST signing session + item, then downgrade
            //    its on-disk schema & metadata to the exact v59 state (no FrostSigningSessionLedger table,
            //    PRAGMA user_version = 59, legacy v1 DatabaseStateEpoch MAC, and no stateEpochV2AnchorId).
            var v1AnchorId = ""
            var v2AnchorId = ""
            var epochV2AnchorId = ""
            var currentEpoch: Long
            var legacyV1StateMac = ""
            openPersistent(appDir).let { db ->
                try {
                    seedFrostSignerDevice(db)
                    db.frostSigningSessionDao().upsertSessionAndItems(
                        session = FrostSigningSession(
                            id = sessionId,
                            chatRoomId = roomId,
                            coordinatorPublicKey = alice,
                            userPublicKey = alice,
                            dkgSessionId = ceremonyId,
                            threshold = 2,
                            participantCount = 3,
                            signerId = 1,
                            stage = FrostSigningStage.COLLECTING_NONCES,
                            createdAt = ts,
                            updatedAt = ts,
                        ),
                        items = listOf(
                            FrostSigningItem(
                                sessionId = sessionId,
                                userPublicKey = alice,
                                itemIndex = 0,
                                unsignedEventJson = """{"kind":1,"content":"v59"}""",
                                eventId = "77".repeat(32),
                                nonceRandom = "59".repeat(32),
                            ),
                        ),
                    )
                    assertTrue(db.scrubFreedPagesVerified())
                    currentEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
                    val loaded = assertNotNull(
                        DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
                    )
                    try {
                        v1AnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
                        v2AnchorId = DatabaseSecretKeyStore.computeV2MigrationAnchorId(loaded.dek)
                        epochV2AnchorId = DatabaseSecretKeyStore.computeStateEpochV2AnchorId(loaded.dek)
                        val cipher = DatabaseSecretCipher(loaded.dek)
                        legacyV1StateMac = cipher.computeMacHex(
                            "giza-db-state-epoch-v1",
                            "$v1AnchorId:$currentEpoch".encodeToByteArray(),
                        )
                        cipher.destroy()
                    } finally {
                        loaded.dek.fill(0)
                    }
                } finally {
                    db.close()
                }
            }

            BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { raw ->
                // Strip schema additions introduced after v59 so AutoMigration(59->60->latest) can run cleanly.
                raw.execSQL("DROP TABLE `FrostSigningSessionLedger`")
                raw.execSQL("ALTER TABLE `DkgParticipantMessage` DROP COLUMN `keyPackageEventId`")
                // v62's delivery receipts (docs/delivery-receipts.md, Phase 2).
                raw.execSQL("DROP TABLE IF EXISTS `ChatMessageRecipient`")
                // v63's stored secrets (docs/group-stored-secrets.md, Phase 3).
                raw.execSQL("DROP TABLE `StoredSecretRecoveryAnswer`")
                raw.execSQL("DROP TABLE `StoredSecretRecovery`")
                raw.execSQL("DROP TABLE `StoredSecretHolder`")
                raw.execSQL("DROP TABLE `StoredSecret`")
                raw.execSQL("ALTER TABLE `DkgSession` DROP COLUMN `origin`")
                raw.execSQL("ALTER TABLE `GroupSignedEvent` DROP COLUMN `signerKeyId`")
                // v64's reactions and v65's inline quoted replies.
                raw.execSQL("DROP TABLE IF EXISTS `ChatReaction`")
                raw.execSQL("ALTER TABLE `ChatMessage` DROP COLUMN `replyToEventId`")
                // v66's Group DM scrub ledger and duplicate-wrap attribution.
                raw.execSQL("DROP TABLE IF EXISTS `GroupDmScrubJob`")
                raw.execSQL("ALTER TABLE `GroupDmWrap` DROP COLUMN `rumorId`")
                // v71's attachments and per-room Blossom server (docs/p2p-media-webtorrent.md, Phase 2).
                raw.execSQL("DROP TABLE IF EXISTS `ChatAttachment`")
                raw.execSQL("ALTER TABLE `ChatRoom` DROP COLUMN `blossomServerUrl`")
                // v73's call preferences, which v79 adds columns to (docs/p2p-group-calls.md, G6).
                raw.execSQL("DROP TABLE IF EXISTS `CallPreferences`")
                // v76's lineage table (docs/giza-library.md, 9a): the parent columns it replaced come back.
                raw.execSQL("DROP TABLE `GroupKeyStateParent`")
                raw.execSQL("ALTER TABLE `GroupKeyState` ADD COLUMN `parentChatRoomId` TEXT")
                raw.execSQL("ALTER TABLE `GroupKeyState` ADD COLUMN `birthCertificateJson` TEXT")
                raw.execSQL("ALTER TABLE `ChatRoom` ADD COLUMN `parentChatRoomId` TEXT")
                // v80's KeyPackage suite and slot, and v81's ML-DSA seeds (docs/post-quantum-ciphersuites.md).
                raw.execSQL("ALTER TABLE `MarmotKeyPackage` DROP COLUMN `ciphersuite`")
                raw.execSQL("ALTER TABLE `MarmotKeyPackage` DROP COLUMN `dTag`")
                raw.execSQL("DROP TABLE IF EXISTS `AccountPqSeed`")
                raw.execSQL("ALTER TABLE `MarmotKeyPackageBundle` DROP COLUMN `ncryptsecWrapPrivateKey`")
                DatabaseStateEpochAuth.writeRow(raw, currentEpoch, legacyV1StateMac)
                raw.execSQL("PRAGMA user_version = 59")
            }
            // Rewrite aux-db-migration.anchor with ONLY v57's v1 & v2 anchors (omitting v60's stateEpochV2AnchorId).
            File(appDir, "aux-db-migration.anchor").delete()
            recordMigrationCompleteAnchor(v1AnchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH)
            recordMigrationCompleteAnchor(v2AnchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH)
            assertFalse(
                isMigrationCompleteAnchored(epochV2AnchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
            )

            // 2. Open on v60: AutoMigration(59, 60) creates FrostSigningSessionLedger, and
            //    DatabaseStateRollbackVerifier verifies all existing FROST sessions, populates the ledger,
            //    upgrades DatabaseStateEpoch.stateMac to v2, and records stateEpochV2AnchorId!
            openPersistent(appDir).let { upgraded ->
                try {
                    val loadedSession = assertNotNull(upgraded.frostSigningSessionDao().getSessionById(sessionId, alice))
                    val loadedItems = upgraded.frostSigningSessionDao().getItems(sessionId, alice)
                    assertEquals(1, loadedItems.size)
                    assertEquals("59".repeat(32), loadedItems.single().nonceRandom)
                    assertEquals(
                        loadedSession.stateAuthMac,
                        upgraded.frostSigningSessionLedgerDao().getMac(sessionId, alice),
                        "v59 -> v60 upgrade must populate FrostSigningSessionLedger 1-to-1 from verified sessions",
                    )
                } finally {
                    upgraded.close()
                }
            }
            assertTrue(
                isMigrationCompleteAnchored(epochV2AnchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH),
                "v59 -> v60 upgrade must permanently anchor stateEpochV2AnchorId",
            )

            // 3. Once stateEpochV2AnchorId is anchored, downgrading DatabaseStateEpoch.stateMac back to
            //    legacy v1 MUST fail closed on reopen!
            BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { raw ->
                DatabaseStateEpochAuth.writeRow(raw, currentEpoch, legacyV1StateMac)
            }
            openPersistent(appDir).let { downgraded ->
                try {
                    assertFailsWith<DatabaseStateRollbackException> {
                        downgraded.frostSigningSessionDao().getSessionById(sessionId, alice)
                    }
                } finally {
                    downgraded.close()
                }
            }
        }
}
