package mobi.giza.compose.security

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.mls.group.OwnSenderRatchet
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
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.RoomMlsGroupStateStore
import okio.Path.Companion.toPath

/**
 * Targeted JVM regression suite for PR 4 (H3 — live MLS/FROST state rollback protection):
 * - Snapshot rollback across FROST partial-sig/nonce wipes fails closed on reopen
 * - Snapshot rollback across MLS epoch commits and sender-ratchet advances fails closed on reopen
 * - Deleted or tampered `DatabaseStateEpoch` row or missing platform anchor for advanced DBs fails closed
 * - Crash-safe `[N, N+1]` recovery resolves strictly forward on both sides of the SQLite commit boundary
 * - Nested `@Transaction` commit and rollback safety via `flushPendingStateEpochCommit`
 * - Concurrent `withMonotonicStateAdvance` serialization
 */
class DatabaseStateRollbackJvmTest {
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

    private suspend fun seedRoomAndUser(db: GizaDatabase, user: String, roomId: String) {
        val profileEventId = "10".repeat(32)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = user,
                createdAt = Instant.fromEpochSeconds(1_700_000_000),
                kind = 0,
                tags = emptyArray(),
                content = """{"name":"TestUser"}""",
                sig = "00".repeat(64),
            ),
        )
        db.profileDao().insertPlaceholderProfile(
            Profile(publicKey = user, displayName = "TestUser", nostrEventId = profileEventId),
        )
        db.chatRoomDao().upsert(
            ChatRoom(id = roomId, userPublicKey = user, subject = "RollbackRoom", description = null, mlsGroupState = null),
        )
    }

    private fun snapshotDbAndDek(appDir: File): Pair<ByteArray, ByteArray> {
        val dbBytes = File(appDir, "aux.db").readBytes()
        val dekBytes = File(appDir, DatabaseSecretKeyStore.FILE_NAME).readBytes()
        return dbBytes to dekBytes
    }

    private fun restoreDbAndDek(appDir: File, snapshot: Pair<ByteArray, ByteArray>) {
        File(appDir, "aux.db-wal").delete()
        File(appDir, "aux.db-shm").delete()
        File(appDir, "aux.db").writeBytes(snapshot.first)
        File(appDir, DatabaseSecretKeyStore.FILE_NAME).writeBytes(snapshot.second)
    }

    @Test
    fun `H3 - restoring a pre-advance aux db plus DEK snapshot after FROST nonce wipe or MLS ratchet advance fails closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-snapshot-rollback")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-rollback-passphrase".toCharArray(), appDir)
        val user = "a1".repeat(32)
        val roomId = "a2".repeat(32)
        val sessionId = "a3".repeat(32)

        // 1. Seed initial DB with a live FROST signing session (pre-partial) and MLS state at epoch 1.
        val db1 = openPersistent(appDir)
        val anchorId: String
        try {
            seedRoomAndUser(db1, user, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_100L)
            db1.frostSigningSessionDao().upsertSessionAndItems(
                FrostSigningSession(
                    id = sessionId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = user,
                    userPublicKey = user,
                    dkgSessionId = "dkg-h3",
                    threshold = 2,
                    participantCount = 3,
                    signerId = 0,
                    stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                    signerIds = "0,1",
                    signApprovedAt = now,
                    createdAt = now,
                    updatedAt = now,
                ),
                listOf(
                    FrostSigningItem(
                        sessionId = sessionId,
                        itemIndex = 0,
                        eventId = "a4".repeat(32),
                        unsignedEventJson = """{"kind":1,"content":"pre-partial"}""",
                        nonceRandom = "a5".repeat(32),
                        aggregatedNonce = "a6".repeat(66),
                    ),
                ),
            )
            assertEquals(1L, db1.secretCipherHolder.currentCommittedStateEpoch())
            anchorId = assertNotNull(db1.secretCipherHolder.currentAnchorIdForTest())
            db1.scrubFreedPagesVerified()
        } finally {
            db1.close()
        }

        // Capture complete pre-partial / pre-ratchet snapshot of aux.db + aux-db-dek.enc.
        val preAdvanceSnapshot = snapshotDbAndDek(appDir)

        // 2. Reopen and advance live cryptographic state: MLS group save + MLS sender ratchet + FROST nonce wipe.
        val db2 = openPersistent(appDir)
        try {
            val mlsStore = RoomMlsGroupStateStore(db2)
            mlsStore.save(roomId, ByteArray(64) { 0x33 })
            assertEquals(2L, db2.secretCipherHolder.currentCommittedStateEpoch())

            val ratchetBytes = OwnSenderRatchet(
                epoch = 2L,
                leafIndex = 0,
                treeBinder = ByteArray(32) { 0x12 },
                handshakeSecret = ByteArray(32) { 0x56 },
                handshakeGeneration = 0,
                applicationSecret = ByteArray(32) { 0x34 },
                applicationGeneration = 7,
            ).encodeTls()
            assertTrue(mlsStore.saveSenderRatchet(roomId, ratchetBytes))
            assertEquals(3L, db2.secretCipherHolder.currentCommittedStateEpoch())

            // Simulate FROST partial-signing atomic advance.
            db2.withMonotonicStateAdvance {
                val s = assertNotNull(db2.frostSigningSessionDao().getSessionById(sessionId))
                val items = db2.frostSigningSessionDao().getItems(sessionId)
                db2.frostSigningSessionDao().upsertSessionAndItems(
                    s.copy(ownPartialSignedAt = Instant.fromEpochSeconds(1_700_000_200L)),
                    items.map { it.copy(nonceRandom = "") },
                )
            }
            assertEquals(4L, db2.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 4L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
        } finally {
            db2.close()
        }

        // 3. Attacker restores the earlier pre-partial / pre-ratchet snapshot of aux.db + aux-db-dek.enc.
        restoreDbAndDek(appDir, preAdvanceSnapshot)

        // Reopening MUST fail closed with DatabaseStateRollbackException before any DAO read succeeds!
        val rolledBack = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseStateRollbackException> {
                rolledBack.frostSigningSessionDao().getSessionById(sessionId)
            }
        } finally {
            rolledBack.close()
        }
    }

    @Test
    fun `H3 - tamper, deleted DatabaseStateEpoch row, and missing platform anchor for advanced DB all fail closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-tamper-and-missing")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-tamper-passphrase".toCharArray(), appDir)
        val user = "b1".repeat(32)
        val roomId = "b2".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x77 })
            assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
            db.scrubFreedPagesVerified()
        } finally {
            db.close()
        }

        val cleanDbBytes = File(appDir, "aux.db").readBytes()
        val cleanAnchorBytes = File(appDir, "aux-db-state-epoch.anchor").readBytes()

        // Case 1: Tamper DatabaseStateEpoch.stateMac -> fails closed.
        val conn1: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            conn1.execSQL("UPDATE DatabaseStateEpoch SET stateMac = '${"00".repeat(32)}' WHERE id = 0")
        } finally {
            conn1.close()
        }
        openPersistent(appDir).let { reopened ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    reopened.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                reopened.close()
            }
        }

        // Case 2: Delete DatabaseStateEpoch row (simulating rollback to pre-v58 snapshot) -> fails closed.
        File(appDir, "aux.db").writeBytes(cleanDbBytes)
        val conn2: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            conn2.execSQL("DELETE FROM DatabaseStateEpoch")
        } finally {
            conn2.close()
        }
        openPersistent(appDir).let { reopened ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    reopened.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                reopened.close()
            }
        }

        // Case 3: Delete platform epoch anchor file while dbEpoch == 2 (> 1) -> fails closed.
        File(appDir, "aux.db").writeBytes(cleanDbBytes)
        File(appDir, "aux-db-state-epoch.anchor").delete()
        openPersistent(appDir).let { reopened ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    reopened.chatRoomDao().findChatRoomById(roomId)
                }
            } finally {
                reopened.close()
            }
        }

        // Control: Restoring intact DB + intact anchor reopens cleanly at epoch 2.
        File(appDir, "aux.db").writeBytes(cleanDbBytes)
        File(appDir, "aux-db-state-epoch.anchor").writeBytes(cleanAnchorBytes)
        openPersistent(appDir).let { reopened ->
            try {
                assertNotNull(reopened.chatRoomDao().findChatRoomById(roomId))
                assertEquals(2L, reopened.secretCipherHolder.currentCommittedStateEpoch())
                val anchorId = assertNotNull(reopened.secretCipherHolder.currentAnchorIdForTest())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun `H3 - crash-safe N to N+1 recovery resolves strictly forward on both sides of SQLite commit`() = runBlocking<Unit> {
        // Side A: Crash AFTER beginPlatformStateEpochAdvance(1 -> 2) and BEFORE SQLite commits epoch 2.
        val dirA = newDir("giza-h3-crash-pre-sqlite")
        val pathA = dirA.absolutePath.toPath()
        JvmKeyStore.unlock("h3-crash-a-passphrase".toCharArray(), dirA)
        val user = "c1".repeat(32)
        val roomId = "c2".repeat(32)
        var anchorA = ""
        openPersistent(dirA).let { db ->
            try {
                seedRoomAndUser(db, user, roomId)
                anchorA = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())
            } finally {
                db.close()
            }
        }
        // Stage [1, 2] in platform store while aux.db stays at epoch 1.
        beginPlatformStateEpochAdvance(anchorA, committedEpoch = 1L, nextEpoch = 2L, dir = pathA, keyName = KeyStoreNames.KEY_NO_AUTH)
        openPersistent(dirA).let { recovered ->
            try {
                assertNotNull(recovered.chatRoomDao().findChatRoomById(roomId))
                assertEquals(2L, recovered.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorA, pathA, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                recovered.close()
            }
        }

        // Side B: Crash AFTER SQLite commits epoch 2 and BEFORE platform retires epoch 1.
        val dirB = newDir("giza-h3-crash-post-sqlite")
        val pathB = dirB.absolutePath.toPath()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("h3-crash-b-passphrase".toCharArray(), dirB)
        var anchorB = ""
        openPersistent(dirB).let { db ->
            try {
                seedRoomAndUser(db, user, roomId)
                anchorB = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                // Execute inside an outer transaction that commits WITHOUT flushing platform state.
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x55 })
                    }
                }
                // Platform still holds [1, 2] while SQLite committed epoch 2.
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                    loadPlatformStateEpoch(anchorB, pathB, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                db.close()
            }
        }
        openPersistent(dirB).let { recovered ->
            try {
                assertNotNull(recovered.chatRoomDao().findChatRoomById(roomId))
                assertEquals(2L, recovered.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorB, pathB, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                recovered.close()
            }
        }
    }

    @Test
    fun `H3 - nested transaction rollback does not brick epoch and concurrent advances serialize monotonically`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-nested-and-concurrent")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-nested-passphrase".toCharArray(), appDir)
        val user = "d1".repeat(32)
        val roomId = "d2".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
            assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())

            // 1. Nested @Transaction that throws/rolls back: platform stays [1, 2], flush returns false,
            //    and next commit reuses staged epoch 2 cleanly without false rollback failure!
            assertFailsWith<IllegalStateException> {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x11 })
                        throw IllegalStateException("simulated outer tx rollback")
                    }
                }
            }
            assertFalse(db.flushPendingStateEpochCommit(), "Rolled-back outer tx must not retire epoch 1")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 2. Subsequent committed nested tx reuses staged epoch 2 and flushPendingStateEpochCommit retires 1.
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x22 })
                }
            }
            assertTrue(db.flushPendingStateEpochCommit(), "Committed outer tx must finalize epoch 2")
            assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 3. Re-entrant nested withMonotonicStateAdvance piggybacks without deadlock and advances once.
            db.withMonotonicStateAdvance(shouldAdvance = { false }) {
                db.withMonotonicStateAdvance {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x33 })
                }
            }
            assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 4. 16 concurrent advances on Dispatchers.Default serialize cleanly to epoch 19.
            (1..16).map { i ->
                async(Dispatchers.Default) {
                    db.withMonotonicStateAdvance {
                        // No-op DB write inside atomic advance
                        i
                    }
                }
            }.awaitAll()

            assertEquals(19L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 19L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
            assertNull(loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch)
        } finally {
            db.close()
        }
    }
}
