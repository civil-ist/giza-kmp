package mobi.giza.compose.security

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.crypto.DatabaseSecretMigration
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.RoomMlsGroupStateStore
import mobi.giza.compose.managers.RoomPublishObligationStore
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import okio.Path.Companion.toPath

/**
 * Targeted JVM regression suite for PR 3 security validation remediations:
 * - H2: Clear-field FROST tampering detection, mandatory stateAuthMac, and atomic nonce wiping
 * - H4: Fail-closed plaintext detection on COMPLETE reopen + v57 schema downgrade barrier
 * - H5: One-time v56 (GZE1) -> v57 (GZE2) encryption & WAL/VACUUM scrub of legacy framedCommitBytes
 * - Cond-1: AEAD-native v2 aux-db-dek.enc upgrade + uniform legacy v1 error handling
 * - M13: Verified WAL truncation & transaction-safe deferred scrub flushing
 */
class DatabaseValidationRemediationJvmTest {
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

    private fun openEphemeralForTest(appDir: File): GizaDatabase {
        val dbFile = File(appDir, "aux.db")
        val builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath)
        return getRoomDatabase(
            builder = builder,
            secretKeySource = DatabaseSecretKeySource.EphemeralForTest,
        )
    }

    private fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (i in 0..(size - needle.size)) {
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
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
            ChatRoom(id = roomId, userPublicKey = user, subject = "TestRoom", description = null, mlsGroupState = null),
        )
    }

    @Test
    fun `H2 - clear-field FROST tampering and partial-signature deletion fail closed and nonces wipe atomically`() = runBlocking<Unit> {
        val appDir = newDir("giza-h2-frost-tamper")
        JvmKeyStore.unlock("h2-passphrase".toCharArray(), appDir)
        val user = "11".repeat(32)
        val roomId = "22".repeat(32)
        val sessionId = "frost-h2-session"
        val eventId = "aa".repeat(32)
        val nonceSeed = "bb".repeat(32)
        val legitAgg = "cc".repeat(66)
        val evilAgg = "dd".repeat(66)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val session = FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                coordinatorPublicKey = user,
                userPublicKey = user,
                dkgSessionId = "dkg-1",
                threshold = 2,
                participantCount = 3,
                signerId = 0,
                signerIds = "0,1",
                signApprovedAt = Instant.fromEpochSeconds(1_700_000_000),
                stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
            )
            val item = FrostSigningItem(
                sessionId = sessionId,
                userPublicKey = user,
                itemIndex = 0,
                unsignedEventJson = """{"id":"$eventId","pubkey":"$user","created_at":1700000000,"kind":1,"tags":[],"content":"hi"}""",
                eventId = eventId,
                nonceRandom = nonceSeed,
                aggregatedNonce = legitAgg,
            )
            db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))

            val storedSession = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
            assertNotNull(storedSession.stateAuthMac, "v57 FROST session must store stateAuthMac")

            // 1. Tamper clear-field aggregatedNonce directly in SQLite (preserving eventId & encrypted nonceRandom).
            val rawItem = assertNotNull(db.rawFrostSigningSessionDao().getItem(sessionId, user, 0))
            db.rawFrostSigningSessionDao().upsert(rawItem.copy(aggregatedNonce = evilAgg))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.frostSigningSessionDao().getSessionById(sessionId, user)
            }
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.frostSigningSessionDao().getItems(sessionId, user)
            }
            // Restore authentic aggregatedNonce.
            db.rawFrostSigningSessionDao().upsert(rawItem)
            assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))

            // 2. Tamper signerIds or clear stateAuthMac to NULL directly in SQLite -> fails closed.
            val rawSession = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId, user))
            db.rawFrostSigningSessionDao().upsert(rawSession.copy(signerIds = "0,2"))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.frostSigningSessionDao().getSessionById(sessionId, user)
            }
            db.rawFrostSigningSessionDao().upsert(rawSession.copy(stateAuthMac = null))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.frostSigningSessionDao().getSessionById(sessionId, user)
            }
            // Restore authentic session row.
            db.rawFrostSigningSessionDao().upsert(rawSession)

            // 3. Atomic partial-signature emission wipes nonceRandom & latches ownPartialSignedAt.
            val signedAt = Instant.fromEpochSeconds(1_700_000_050)
            val latchedSession = storedSession.copy(ownPartialSignedAt = signedAt)
            val wipedItem = item.copy(nonceRandom = FrostSigningStateAuth.WIPED_NONCE_SENTINEL)
            db.frostSigningSessionDao().recordOwnPartialAndWipeSessionNonces(
                session = latchedSession,
                wipedItems = listOf(wipedItem),
                message = FrostSignerMessage(
                    sessionId = sessionId,
                    userPublicKey = user,
                    signerPublicKey = user,
                    kind = FrostSigningEvents.PARTIAL_SIGNATURE,
                    payload = "ee".repeat(32),
                ),
            )
            db.scrubFreedPages()

            val afterPartialSession = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
            val afterPartialItem = assertNotNull(db.frostSigningSessionDao().getItem(sessionId, user, 0))
            assertEquals(signedAt, afterPartialSession.ownPartialSignedAt)
            assertEquals("", afterPartialItem.nonceRandom, "nonceRandom must be wiped immediately upon partial signing")

            // Even if attacker deletes FrostSignerMessage(PARTIAL_SIGNATURE), the wiped nonce and
            // authenticated ownPartialSignedAt latch remain intact.
            db.useWriterConnection { tx ->
                tx.usePrepared("DELETE FROM FrostSignerMessage WHERE sessionId = ?") { stmt ->
                    stmt.bindText(1, sessionId)
                    stmt.step()
                }
            }
            val postDeleteSession = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
            assertEquals(signedAt, postDeleteSession.ownPartialSignedAt)
            assertEquals("", db.frostSigningSessionDao().getItems(sessionId, user).single().nonceRandom)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 and H5 - v56 GZE1 upgrade encrypts and scrubs contaminated framedCommitBytes, backfills FROST MACs, and v57 COMPLETE reopen fails closed on plaintext`() = runBlocking<Unit> {
        val appDir = newDir("giza-h4-h5-upgrade")
        JvmKeyStore.unlock("h4-h5-passphrase".toCharArray(), appDir)
        val user = "33".repeat(32)
        val roomId = "44".repeat(32)
        val commitId = "55".repeat(32)
        val sessionId = "legacy-frost-session"
        val leakedExporterSecret = ByteArray(32) { (0xA0 + it).toByte() }
        val realExporterSecret = ByteArray(32) { (0x50 + it).toByte() }

        // 1. Seed a DB and then simulate a pre-PR3 v56 (GZE1) COMPLETE state where:
        //    - preCommitExporterSecret is already encrypted
        //    - framedCommitBytes holds a contaminated plaintext 32-byte exporter secret (H5)
        //    - FrostSigningSession has stateAuthMac = NULL with an existing PARTIAL_SIGNATURE (H2)
        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            db.marmotCommitResultDao().upsert(
                MarmotCommitResult(
                    id = commitId,
                    userPublicKey = user,
                    peerKeyPackageEventId = "",
                    chatRoomId = roomId,
                    isOneMemberInitialGroupCreation = false,
                    commitBytes = byteArrayOf(1, 2, 3),
                    welcomeBytes = null,
                    groupInfoBytes = null,
                    framedCommitBytes = leakedExporterSecret,
                    preCommitExporterSecret = realExporterSecret,
                ),
            )
            // Plant a pre-v57 session that already signed a partial.
            val legacySession = FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                coordinatorPublicKey = user,
                userPublicKey = user,
                dkgSessionId = "dkg-legacy",
                threshold = 2,
                participantCount = 2,
                signerId = 0,
                stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                signApprovedAt = Instant.fromEpochSeconds(1_700_000_000),
            )
            val legacyItem = FrostSigningItem(
                sessionId = sessionId,
                userPublicKey = user,
                itemIndex = 0,
                unsignedEventJson = """{"id":"${"66".repeat(32)}"}""",
                eventId = "66".repeat(32),
                nonceRandom = "77".repeat(32),
            )
            db.frostSigningSessionDao().upsertSessionAndItems(legacySession, listOf(legacyItem))
            db.frostSigningSessionDao().upsert(
                FrostSignerMessage(
                    sessionId = sessionId,
                    userPublicKey = user,
                    signerPublicKey = user,
                    kind = FrostSigningEvents.PARTIAL_SIGNATURE,
                    payload = "88".repeat(32),
                ),
            )
            // Downgrade raw columns to exact pre-v57 v56 (GZE1) state.
            val rawCommit = assertNotNull(db.rawMarmotCommitResultDao().getMarmotCommitRequestById(commitId))
            db.rawMarmotCommitResultDao().upsert(rawCommit.copy(framedCommitBytes = leakedExporterSecret))
            val rawLegacySession = assertNotNull(db.rawFrostSigningSessionDao().getSessionById(sessionId, user))
            db.rawFrostSigningSessionDao().upsert(rawLegacySession.copy(stateAuthMac = null, ownPartialSignedAt = null))
            db.useWriterConnection { tx ->
                tx.usePrepared("PRAGMA application_id = ${DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1}") { it.step() }
            }
        } finally {
            db.close()
        }
        // Rewrite key file to pre-v57 COMPLETE(v1) and remove v2 anchor so this genuinely mirrors a v56 install.
        val v56Dek = assertNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH))
        try {
            DatabaseSecretKeyStore.write(
                dir = appDir.absolutePath.toPath(),
                dek = v56Dek.dek,
                migrationState = DatabaseSecretMigrationState.COMPLETE,
                keyName = KeyStoreNames.KEY_NO_AUTH,
            )
            File(appDir, "aux-db-migration.anchor").delete()
        } finally {
            v56Dek.dek.fill(0)
        }

        // Verify precondition: leaked plaintext bytes are on disk in aux.db / WAL before v57 upgrade.
        val preUpgradeBytes = File(appDir, "aux.db").readBytes() +
            (File(appDir, "aux.db-wal").takeIf { it.exists() }?.readBytes() ?: ByteArray(0))
        assertTrue(preUpgradeBytes.containsSubarray(leakedExporterSecret), "Precondition: leaked framedCommitBytes on disk")

        // 2. Reopen on v57 -> must encrypt framedCommitBytes, scrub disk, backfill FROST MAC & wipe nonce, stamp GZE2.
        val upgraded = openPersistent(appDir)
        try {
            val decryptedCommit = assertNotNull(upgraded.marmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertContentEquals(leakedExporterSecret, decryptedCommit.framedCommitBytes)
            assertContentEquals(realExporterSecret, decryptedCommit.preCommitExporterSecret)

            val rawUpgradedCommit = assertNotNull(upgraded.rawMarmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertTrue(
                DatabaseSecretCipher.isEncryptedBytes(rawUpgradedCommit.framedCommitBytes),
                "framedCommitBytes must be encrypted at rest after v57 upgrade",
            )

            val upgradedSession = assertNotNull(upgraded.frostSigningSessionDao().getSessionById(sessionId, user))
            assertNotNull(upgradedSession.stateAuthMac, "Legacy FROST session must be backfilled with stateAuthMac")
            assertNotNull(upgradedSession.ownPartialSignedAt, "Legacy signed FROST session must latch ownPartialSignedAt")
            assertEquals(
                "",
                upgraded.frostSigningSessionDao().getItems(sessionId, user).single().nonceRandom,
                "Legacy already-signed FROST session must wipe nonceRandom on upgrade",
            )

            val appId = upgraded.useWriterConnection { tx ->
                tx.usePrepared("PRAGMA application_id") { stmt -> if (stmt.step()) stmt.getLong(0) else 0L }
            }
            assertEquals(DatabaseSecretMigration.COMPLETE_APPLICATION_ID, appId)
        } finally {
            upgraded.close()
        }

        // Verify post-upgrade disk & WAL scrub: ZERO raw copies of leakedExporterSecret remain on disk.
        val postUpgradeBytes = File(appDir, "aux.db").readBytes() +
            (File(appDir, "aux.db-wal").takeIf { it.exists() }?.readBytes() ?: ByteArray(0))
        assertFalse(
            postUpgradeBytes.containsSubarray(leakedExporterSecret),
            "Contaminated legacy framedCommitBytes plaintext must be completely scrubbed from aux.db and WAL",
        )

        // 3. H4: Inject raw plaintext into a COMPLETE v57 (GZE2) DB -> reopen MUST fail closed immediately on open.
        val rawConn: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            rawConn.execSQL("UPDATE ChatRoom SET mlsGroupState = 'raw-downgrade-plaintext-secret' WHERE id = '$roomId'")
        } finally {
            rawConn.close()
        }
        val reopenedAfterInject = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretDecryptionException> {
                reopenedAfterInject.chatRoomDao().findChatRoomById(roomId)
            }
        } finally {
            reopenedAfterInject.close()
        }
    }

    @Test
    fun `Cond-1 - legacy v1 aux-db-dek enc auto-upgrades to AEAD v2 and rejects tampered v1 uniformly`() = runBlocking<Unit> {
        val appDir = newDir("giza-cond1-v1-upgrade")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("cond1-passphrase".toCharArray(), appDir)

        // Seed a normal COMPLETE v2 DB, extract its DEK, then replace aux-db-dek.enc with a legacy v1 file.
        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, "99".repeat(32), "88".repeat(32))
        } finally {
            db.close()
        }
        val dekFile = File(appDir, DatabaseSecretKeyStore.FILE_NAME)
        assertEquals(DatabaseSecretKeyStore.VERSION_V2, dekFile.readBytes()[0], "Fresh writes must use AEAD v2 format")

        val loadedV2 = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
        assertEquals(DatabaseSecretKeyStore.VERSION_V2.toInt(), loadedV2.formatVersion)

        val legacyV1Bytes = DatabaseSecretKeyStore.encryptAndSerializeLegacyV1ForTest(
            dek = loadedV2.dek,
            migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        loadedV2.dek.fill(0)
        assertEquals(DatabaseSecretKeyStore.VERSION_V1, legacyV1Bytes[0])

        // Verify uniform error handling for tampered v1 HMAC tag vs tampered v1 ciphertext (no padding oracle).
        val tamperedTag = legacyV1Bytes.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0x01).toByte() }
        val tamperedCiphertext = legacyV1Bytes.copyOf().apply { this[size - 40] = (this[size - 40].toInt() xor 0x01).toByte() }
        val errTag = assertFailsWith<DatabaseSecretKeyException> {
            DatabaseSecretKeyStore.deserializeAndDecrypt(tamperedTag, KeyStoreNames.KEY_NO_AUTH, dirPath)
        }
        val errCt = assertFailsWith<DatabaseSecretKeyException> {
            DatabaseSecretKeyStore.deserializeAndDecrypt(tamperedCiphertext, KeyStoreNames.KEY_NO_AUTH, dirPath)
        }
        assertEquals("Database key file authentication failed", errTag.message)
        assertEquals(errTag.message, errCt.message)
        assertNull(errTag.cause, "Uniform v1 error must not leak inner padding vs MAC cause")
        assertNull(errCt.cause, "Uniform v1 error must not leak inner padding vs MAC cause")

        // Write valid legacy v1 file and reopen DB -> must load seamlessly AND auto-upgrade to v2 on disk.
        dekFile.writeBytes(legacyV1Bytes)
        val reopened = openPersistent(appDir)
        try {
            assertNotNull(reopened.chatRoomDao().findChatRoomById("88".repeat(32)))
        } finally {
            reopened.close()
        }
        assertEquals(
            DatabaseSecretKeyStore.VERSION_V2,
            dekFile.readBytes()[0],
            "Reopening a legacy v1 aux-db-dek.enc must auto-upgrade it to AEAD-native v2",
        )
    }

    @Test
    fun `M13 - scrubFreedPagesVerified truncates WAL after secret deletions and defers safely inside transactions`() = runBlocking<Unit> {
        val appDir = newDir("giza-m13-wal-scrub")
        JvmKeyStore.unlock("m13-passphrase".toCharArray(), appDir)
        val user = "ab".repeat(32)
        val roomId = "cd".repeat(32)
        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val mlsStore = RoomMlsGroupStateStore(db)
            val obligationStore = RoomPublishObligationStore(db)
            mlsStore.save(roomId, ByteArray(128) { 0x42 })
            obligationStore.save("ob-1", ByteArray(64) { 0x24 })

            // Deleting through store wrappers triggers verified WAL truncation.
            mlsStore.delete(roomId)
            obligationStore.delete("ob-1")
            assertTrue(db.scrubFreedPagesVerified(), "WAL truncate must verify clean outside transaction")
            val walFile = File(appDir, "aux.db-wal")
            assertTrue(!walFile.exists() || walFile.length() == 0L, "WAL file must be truncated to 0 bytes")

            // Calling scrubFreedPagesVerified inside an active transaction must defer safely (no throw/hang),
            // then flush cleanly immediately after transaction commit.
            var insideTxResult = true
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    insideTxResult = db.scrubFreedPagesVerified()
                }
            }
            assertFalse(insideTxResult, "scrubFreedPagesVerified inside an active transaction must defer")
            assertTrue(db.flushPendingWalScrubIfNeeded(), "Deferred WAL scrub must succeed after transaction commit")
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 P1 - resetting application_id from GZE2 to GZE1 or replaying COMPLETE v1 key fails closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h4-app-id-downgrade")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h4-downgrade-passphrase".toCharArray(), appDir)
        val user = "44".repeat(32)
        val roomId = "55".repeat(32)
        val sessionId = "66".repeat(32)
        val commitId = "77".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_200L)
            db.frostSigningSessionDao().upsertSessionAndItems(
                FrostSigningSession(
                    id = sessionId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = user,
                    userPublicKey = user,
                    dkgSessionId = "dkg-h4",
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
                        userPublicKey = user,
                        itemIndex = 0,
                        eventId = "88".repeat(32),
                        unsignedEventJson = """{"kind":1,"content":"authentic"}""",
                        nonceRandom = "99".repeat(32),
                        aggregatedNonce = "aa".repeat(66),
                    ),
                ),
            )
        } finally {
            db.close()
        }

        val loadedDek = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
        assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, loadedDek.migrationState)
        val savedDekBytes = loadedDek.dek.copyOf()
        loadedDek.dek.fill(0)

        // Attack A: Reset PRAGMA application_id from GZE2 -> GZE1, tamper aggregatedNonce, clear stateAuthMac,
        // and inject plaintext framedCommitBytes hoping to re-trigger GZE1 -> GZE2 compatibility upgrade.
        val rawConn: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            rawConn.execSQL("PRAGMA application_id = ${DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1}")
            rawConn.execSQL("UPDATE FrostSigningItem SET aggregatedNonce = '${"bb".repeat(66)}' WHERE sessionId = '$sessionId' AND userPublicKey = '$user'")
            rawConn.execSQL("UPDATE FrostSigningSession SET stateAuthMac = NULL WHERE id = '$sessionId' AND userPublicKey = '$user'")
            rawConn.prepare(
                "INSERT INTO MarmotCommitResult " +
                    "(id, userPublicKey, peerKeyPackageEventId, chatRoomId, isOneMemberInitialGroupCreation, " +
                    "commitBytes, welcomeBytes, groupInfoBytes, framedCommitBytes, preCommitExporterSecret, createdAt, updatedAt, savedAt) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { stmt ->
                stmt.bindText(1, commitId)
                stmt.bindText(2, user)
                stmt.bindText(3, "")
                stmt.bindText(4, roomId)
                stmt.bindLong(5, 0L)
                stmt.bindBlob(6, byteArrayOf(1, 2, 3))
                stmt.bindNull(7)
                stmt.bindNull(8)
                stmt.bindBlob(9, "injected-plaintext-framed".encodeToByteArray())
                stmt.bindBlob(10, ByteArray(32) { 0x11 })
                stmt.bindLong(11, 1_700_000_201L)
                stmt.bindLong(12, 1_700_000_201L)
                stmt.bindLong(13, 1_700_000_201L)
                stmt.step()
            }
        } finally {
            rawConn.close()
        }

        val reopenedA = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretDecryptionException> {
                reopenedA.frostSigningSessionDao().getSessionById(sessionId, user)
            }
        } finally {
            reopenedA.close()
        }

        // Attack B: Also replay an older COMPLETE (v1) aux-db-dek.enc while v2 anchor is already recorded.
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = savedDekBytes,
            migrationState = DatabaseSecretMigrationState.COMPLETE,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        savedDekBytes.fill(0)
        val reopenedB = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                reopenedB.frostSigningSessionDao().getSessionById(sessionId, user)
            }
        } finally {
            reopenedB.close()
        }
    }

    @Test
    fun `H5 P1 - interrupted base-v56 PENDING crash recovers cleanly while mixed v56 plaintext fails closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h5-v56-pending-crash")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h5-pending-crash-passphrase".toCharArray(), appDir)
        val user = "c1".repeat(32)
        val roomId = "c2".repeat(32)
        val commitId = "c3".repeat(32)
        val leakedFramed = "LEGACY-V56-FRAMED-COMMIT-PLAINTEXT".encodeToByteArray()
        val realExporter = "REAL-EXPORTER-SECRET-32-BYTES---".encodeToByteArray()
        val dek = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 77).toByte() }
        val cipher = DatabaseSecretCipher(dek)

        // 1. Reproduce exact base-v56 interrupted-crash state:
        //    PENDING key, application_id == 0, no platform anchor, encrypted preCommitExporterSecret,
        //    and legacy plaintext framedCommitBytes.
        val seedDb = openEphemeralForTest(appDir)
        try {
            seedRoomAndUser(seedDb, user, roomId)
            seedDb.rawMarmotCommitResultDao().upsert(
                MarmotCommitResult(
                    id = commitId,
                    userPublicKey = user,
                    peerKeyPackageEventId = "",
                    chatRoomId = roomId,
                    isOneMemberInitialGroupCreation = false,
                    commitBytes = byteArrayOf(1, 2, 3),
                    welcomeBytes = null,
                    groupInfoBytes = null,
                    framedCommitBytes = leakedFramed,
                    preCommitExporterSecret = cipher.encryptBytes(
                        realExporter,
                        "MarmotCommitResult",
                        "preCommitExporterSecret",
                        commitId,
                    ),
                ),
            )
        } finally {
            seedDb.close()
            cipher.destroy()
        }
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = dek,
            migrationState = DatabaseSecretMigrationState.PENDING,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )

        val recovered = openPersistent(appDir)
        try {
            val row = assertNotNull(recovered.marmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertContentEquals(leakedFramed, row.framedCommitBytes)
            assertContentEquals(realExporter, row.preCommitExporterSecret)
            val raw = assertNotNull(recovered.rawMarmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(raw.framedCommitBytes))
            val loadedAfter = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, loadedAfter.migrationState)
            loadedAfter.dek.fill(0)
        } finally {
            recovered.close()
        }
        val diskBytes = File(appDir, "aux.db").readBytes() +
            (File(appDir, "aux.db-wal").takeIf { it.exists() }?.readBytes() ?: ByteArray(0))
        assertFalse(diskBytes.containsSubarray(leakedFramed), "Recovered framedCommitBytes plaintext must be scrubbed from disk")

        // 2. Negative control: mixed plaintext in a v56-encrypted column alongside encrypted rows under PENDING fails closed.
        val mixedDir = newDir("giza-h5-mixed-v56-reject")
        val mixedPath = mixedDir.absolutePath.toPath()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("h5-mixed-reject-passphrase".toCharArray(), mixedDir)
        val dek2 = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 91).toByte() }
        val cipher2 = DatabaseSecretCipher(dek2)
        val seedMixed = openEphemeralForTest(mixedDir)
        try {
            seedRoomAndUser(seedMixed, user, roomId)
            seedMixed.rawChatRoomDao().upsert(
                ChatRoom(
                    id = roomId,
                    userPublicKey = user,
                    subject = "mixed",
                    description = null,
                    mlsGroupState = "attacker-injected-plaintext-mls-state",
                ),
            )
            seedMixed.rawMarmotCommitResultDao().upsert(
                MarmotCommitResult(
                    id = commitId,
                    userPublicKey = user,
                    peerKeyPackageEventId = "",
                    chatRoomId = roomId,
                    isOneMemberInitialGroupCreation = false,
                    commitBytes = byteArrayOf(1, 2, 3),
                    welcomeBytes = null,
                    groupInfoBytes = null,
                    framedCommitBytes = leakedFramed,
                    preCommitExporterSecret = cipher2.encryptBytes(
                        realExporter,
                        "MarmotCommitResult",
                        "preCommitExporterSecret",
                        commitId,
                    ),
                ),
            )
        } finally {
            seedMixed.close()
            cipher2.destroy()
        }
        DatabaseSecretKeyStore.write(
            dir = mixedPath,
            dek = dek2,
            migrationState = DatabaseSecretMigrationState.PENDING,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        val blockedMixed = openPersistent(mixedDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                blockedMixed.chatRoomDao().findChatRoomById(roomId)
            }
        } finally {
            blockedMixed.close()
        }
    }

    @Test
    fun `H4 Round 2 P1 - anchored PENDING replay with cleared FROST stateAuthMac and zero plaintext fails closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h4-pending-frost-mac-clear")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h4-pending-frost-passphrase".toCharArray(), appDir)
        val user = "d1".repeat(32)
        val roomId = "d2".repeat(32)
        val sessionId = "d3".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_400L)
            db.frostSigningSessionDao().upsertSessionAndItems(
                FrostSigningSession(
                    id = sessionId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = user,
                    userPublicKey = user,
                    dkgSessionId = "dkg-r2",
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
                        userPublicKey = user,
                        itemIndex = 0,
                        eventId = "d4".repeat(32),
                        unsignedEventJson = """{"kind":1,"content":"authentic"}""",
                        nonceRandom = "d5".repeat(32),
                        aggregatedNonce = "aa".repeat(66),
                    ),
                ),
            )
        } finally {
            db.close()
        }

        val loadedDek = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
        val dekBytes = loadedDek.dek.copyOf()
        loadedDek.dek.fill(0)

        // Attack: Replay PENDING key file, tamper aggregatedNonce, clear stateAuthMac = NULL,
        // and inject ZERO plaintext rows. Must fail closed without re-sealing stateAuthMac!
        val rawConn: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            rawConn.execSQL("UPDATE FrostSigningItem SET aggregatedNonce = '${"cc".repeat(66)}' WHERE sessionId = '$sessionId' AND userPublicKey = '$user'")
            rawConn.execSQL("UPDATE FrostSigningSession SET stateAuthMac = NULL WHERE id = '$sessionId' AND userPublicKey = '$user'")
        } finally {
            rawConn.close()
        }
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = dekBytes,
            migrationState = DatabaseSecretMigrationState.PENDING,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        dekBytes.fill(0)

        val reopened = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                reopened.frostSigningSessionDao().getSessionById(sessionId, user)
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `H4 Round 2 P1 - COMPLETE v1 coherent interrupted-seal recovery succeeds while tampered v2-anchored COMPLETE v1 fails closed`() = runBlocking<Unit> {
        val appDir = newDir("giza-h4-coherent-seal-recovery")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h4-seal-recovery-passphrase".toCharArray(), appDir)
        val user = "e1".repeat(32)
        val roomId = "e2".repeat(32)
        val sessionId = "e3".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_500L)
            db.frostSigningSessionDao().upsertSessionAndItems(
                FrostSigningSession(
                    id = sessionId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = user,
                    userPublicKey = user,
                    dkgSessionId = "dkg-seal",
                    threshold = 2,
                    participantCount = 3,
                    signerId = 0,
                    stage = FrostSigningStage.COLLECTING_NONCES,
                    signApprovedAt = now,
                    createdAt = now,
                    updatedAt = now,
                ),
                listOf(
                    FrostSigningItem(
                        sessionId = sessionId,
                        userPublicKey = user,
                        itemIndex = 0,
                        eventId = "e4".repeat(32),
                        unsignedEventJson = """{"kind":1,"content":"sealed"}""",
                        nonceRandom = "e5".repeat(32),
                    ),
                ),
            )
        } finally {
            db.close()
        }

        val loadedDek = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
        val dekBytes = loadedDek.dek.copyOf()
        loadedDek.dek.fill(0)

        // 1. Coherent interrupted-seal state: GZE2 stamped, v2 anchor recorded, zero plaintext,
        //    all FROST sessions authenticated, but aux-db-dek.enc still COMPLETE(v1). Must recover to COMPLETE_V2!
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = dekBytes,
            migrationState = DatabaseSecretMigrationState.COMPLETE,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        val recovered = openPersistent(appDir)
        try {
            assertNotNull(recovered.frostSigningSessionDao().getSessionById(sessionId, user))
            val after = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, after.migrationState)
            after.dek.fill(0)
        } finally {
            recovered.close()
        }

        // 2. Non-coherent tampered state: COMPLETE(v1) + v2 anchor + cleared stateAuthMac (still GZE2) MUST fail closed!
        val rawConn: SQLiteConnection = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            rawConn.execSQL("UPDATE FrostSigningSession SET stateAuthMac = NULL WHERE id = '$sessionId' AND userPublicKey = '$user'")
        } finally {
            rawConn.close()
        }
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = dekBytes,
            migrationState = DatabaseSecretMigrationState.COMPLETE,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        dekBytes.fill(0)
        val blocked = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                blocked.frostSigningSessionDao().getSessionById(sessionId, user)
            }
        } finally {
            blocked.close()
        }
    }

    @Test
    fun `H5 Round 2 P1 - base-v56 crash after GZE1 and v1 anchor before COMPLETE seal recovers cleanly`() = runBlocking<Unit> {
        val appDir = newDir("giza-h5-v56-post-gze1-anchor-crash")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h5-post-gze1-passphrase".toCharArray(), appDir)
        val user = "f1".repeat(32)
        val roomId = "f2".repeat(32)
        val commitId = "f3".repeat(32)
        val leakedFramed = "V56-POST-GZE1-ANCHOR-FRAMED-COMMIT".encodeToByteArray()
        val realExporter = "V56-REAL-EXPORTER-32-BYTES------".encodeToByteArray()
        val dek = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 53).toByte() }
        val cipher = DatabaseSecretCipher(dek)

        // Seed exact base-v56 post-GZE1 / post-v1-anchor crash state:
        // - all v56 columns encrypted with dek
        // - MarmotCommitResult.framedCommitBytes still plaintext
        // - PRAGMA application_id = GZE1
        // - v1 platform anchor recorded (NO v2 anchor yet)
        // - aux-db-dek.enc still PENDING
        val seedDb = openEphemeralForTest(appDir)
        try {
            seedRoomAndUser(seedDb, user, roomId)
            seedDb.rawMarmotCommitResultDao().upsert(
                MarmotCommitResult(
                    id = commitId,
                    userPublicKey = user,
                    peerKeyPackageEventId = "",
                    chatRoomId = roomId,
                    isOneMemberInitialGroupCreation = false,
                    commitBytes = byteArrayOf(1, 2, 3),
                    welcomeBytes = null,
                    groupInfoBytes = null,
                    framedCommitBytes = leakedFramed,
                    preCommitExporterSecret = cipher.encryptBytes(
                        realExporter,
                        "MarmotCommitResult",
                        "preCommitExporterSecret",
                        commitId,
                    ),
                ),
            )
            seedDb.useWriterConnection { tx ->
                tx.usePrepared("PRAGMA application_id = ${DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1}") { it.step() }
            }
        } finally {
            seedDb.close()
            cipher.destroy()
        }
        val v1AnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(dek)
        recordMigrationCompleteAnchor(v1AnchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)

        // First verify negative control: wrong PENDING DEK must fail closed before touching any row.
        val wrongDek = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 99).toByte() }
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = wrongDek,
            migrationState = DatabaseSecretMigrationState.PENDING,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        val wrongOpen = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretDecryptionException> {
                wrongOpen.marmotCommitResultDao().getMarmotCommitRequestById(commitId)
            }
        } finally {
            wrongOpen.close()
        }

        // Now install the real PENDING DEK -> must recover cleanly to COMPLETE_V2, encrypt framedCommitBytes, scrub disk.
        DatabaseSecretKeyStore.write(
            dir = dirPath,
            dek = dek,
            migrationState = DatabaseSecretMigrationState.PENDING,
            keyName = KeyStoreNames.KEY_NO_AUTH,
        )
        val recovered = openPersistent(appDir)
        try {
            val row = assertNotNull(recovered.marmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertContentEquals(leakedFramed, row.framedCommitBytes)
            assertContentEquals(realExporter, row.preCommitExporterSecret)
            val raw = assertNotNull(recovered.rawMarmotCommitResultDao().getMarmotCommitRequestById(commitId))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(raw.framedCommitBytes))
            val loadedAfter = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, KeyStoreNames.KEY_NO_AUTH))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, loadedAfter.migrationState)
            loadedAfter.dek.fill(0)
            assertTrue(
                isMigrationCompleteAnchored(
                    DatabaseSecretKeyStore.computeV2MigrationAnchorId(dek),
                    dirPath,
                    KeyStoreNames.KEY_NO_AUTH,
                ),
            )
        } finally {
            recovered.close()
        }
        val diskBytes = File(appDir, "aux.db").readBytes() +
            (File(appDir, "aux.db-wal").takeIf { it.exists() }?.readBytes() ?: ByteArray(0))
        assertFalse(diskBytes.containsSubarray(leakedFramed), "Recovered framedCommitBytes must be scrubbed from disk")
    }
}
