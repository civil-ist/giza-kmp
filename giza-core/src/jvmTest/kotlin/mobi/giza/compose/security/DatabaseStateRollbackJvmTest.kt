package mobi.giza.compose.security

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.crypto.DatabaseStateRollbackRecovery
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotPublishObligation
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.PendingMarmotDirectMessage
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.RoomMlsGroupStateStore
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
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
        var anchorId = ""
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
                        userPublicKey = user,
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
                val s = assertNotNull(db2.frostSigningSessionDao().getSessionById(sessionId, user))
                val items = db2.frostSigningSessionDao().getItems(sessionId, user)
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
                rolledBack.frostSigningSessionDao().getSessionById(sessionId, user)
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
    fun `H3 - pending platform advance fails closed on pre-commit snapshot rollback and recovers forward only when SQLite committed C+1`() = runBlocking<Unit> {
        // Side A (P1 #1 regression): Genuine C+1 SQLite commit followed by crash before platform
        // finalization, where attacker restores the authenticated pre-commit snapshot (dbEpoch=1
        // with live FROST nonce) while platform holds [1, 2] -> MUST FAIL CLOSED!
        val dirA = newDir("giza-h3-post-commit-pre-flush-rollback")
        val pathA = dirA.absolutePath.toPath()
        JvmKeyStore.unlock("h3-crash-a-passphrase".toCharArray(), dirA)
        val user = "c1".repeat(32)
        val roomId = "c2".repeat(32)
        val sessionId = "c3".repeat(32)
        var anchorA = ""
        openPersistent(dirA).let { db ->
            try {
                seedRoomAndUser(db, user, roomId)
                val now = Instant.fromEpochSeconds(1_700_000_100L)
                db.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sessionId,
                        chatRoomId = roomId,
                        coordinatorPublicKey = user,
                        userPublicKey = user,
                        dkgSessionId = "dkg-h3-p1",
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
                            eventId = "c4".repeat(32),
                            unsignedEventJson = """{"kind":1,"content":"live-nonce"}""",
                            nonceRandom = "c5".repeat(32),
                            aggregatedNonce = "c6".repeat(66),
                        ),
                    ),
                )
                anchorA = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())
                db.scrubFreedPagesVerified()
            } finally {
                db.close()
            }
        }
        val preCommitSnapshot = snapshotDbAndDek(dirA)

        // Commit epoch 2 in SQLite (wiping FROST nonce) inside an outer tx without flushing platform.
        openPersistent(dirA).let { db ->
            try {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        db.withMonotonicStateAdvance {
                            val s = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
                            val items = db.frostSigningSessionDao().getItems(sessionId, user)
                            db.frostSigningSessionDao().upsertSessionAndItems(
                                s.copy(ownPartialSignedAt = Instant.fromEpochSeconds(1_700_000_200L)),
                                items.map { it.copy(nonceRandom = "") },
                            )
                        }
                    }
                }
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                    loadPlatformStateEpoch(anchorA, pathA, KeyStoreNames.KEY_NO_AUTH),
                )
                db.scrubFreedPagesVerified()
            } finally {
                db.close()
            }
        }
        val committedPostSqliteSnapshot = snapshotDbAndDek(dirA)

        // Attack: restore pre-commit aux.db (dbEpoch=1, live FROST nonce) while platform is [1, 2].
        // Production open runs automatic conservative quarantine: wipes the live FROST nonce, fails
        // the in-flight signing session (with resealed MAC), scrubs disk bytes, retires epoch 1,
        // and surfaces lastAmbiguousRecoveryReport so the restored snapshot CANNOT resurrect the nonce!
        val preAttackAnchorBytes = File(dirA, "aux-db-state-epoch.anchor").readBytes()
        restoreDbAndDek(dirA, preCommitSnapshot)
        openPersistent(dirA).let { quarantined ->
            try {
                val s = assertNotNull(quarantined.frostSigningSessionDao().getSessionById(sessionId, user))
                assertEquals(FrostSigningStage.FAILED, s.stage, "Ambiguous pre-commit restore MUST fail in-flight FROST session")
                assertEquals("", quarantined.frostSigningSessionDao().getItems(sessionId, user).single().nonceRandom, "Live FROST nonce MUST be wiped")
                val report = assertNotNull(quarantined.lastAmbiguousRecoveryReport())
                assertEquals(1L, report.previousEpoch)
                assertEquals(2L, report.recoveredEpoch)
                assertEquals(1, report.abortedFrostSessions)
                assertEquals(1, report.wipedFrostNonces)
                assertEquals(2L, quarantined.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorA, pathA, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                quarantined.close()
            }
        }
        // Raw aux.db bytes on disk MUST NOT retain the wiped FROST nonce.
        assertFalse(
            "c5".repeat(32) in File(dirA, "aux.db").readBytes().toString(Charsets.ISO_8859_1),
            "Wiped FROST nonce must be scrubbed from aux.db on disk",
        )
        // Once retired to steady-state 2, restoring preCommitSnapshot again MUST strictly fail closed!
        restoreDbAndDek(dirA, preCommitSnapshot)
        openPersistent(dirA).let { blocked ->
            try {
                val err = assertFailsWith<DatabaseStateRollbackException> {
                    blocked.frostSigningSessionDao().getSessionById(sessionId, user)
                }
                assertFalse(err.isAmbiguousPendingRecovery)
            } finally {
                blocked.close()
            }
        }

        // Side B (Honest post-SQLite-commit crash recovery): restore the genuine committed C+1 aux.db
        // (wiped nonce) with the pre-flush [1, 2] anchor -> recovers forward cleanly to committed=2,
        // pending=null with ZERO quarantine (lastAmbiguousRecoveryReport == null)!
        File(dirA, "aux-db-state-epoch.anchor").writeBytes(preAttackAnchorBytes)
        restoreDbAndDek(dirA, committedPostSqliteSnapshot)
        openPersistent(dirA).let { recovered ->
            try {
                val items = recovered.frostSigningSessionDao().getItems(sessionId, user)
                assertEquals("", items.single().nonceRandom, "wiped FROST nonce must stay wiped")
                assertNull(recovered.lastAmbiguousRecoveryReport(), "Committed C+1 recovery must not trigger quarantine")
                assertEquals(2L, recovered.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorA, pathA, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                recovered.close()
            }
        }
    }

    @Test
    fun `H3 - nested transaction rollback finalizes forward without bricking and concurrent advances serialize monotonically`() = runBlocking<Unit> {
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

            // 1. Nested @Transaction that throws/rolls back: live-process flushPendingStateEpochCommit
            //    returns false (rolled back), bumps SQLite metadata cleanly to epoch 2, and retires
            //    epoch 1 so hardware never decrements and reopen never hits ambiguous [1, 2]!
            assertFailsWith<IllegalStateException> {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x11 })
                        throw IllegalStateException("simulated outer tx rollback")
                    }
                }
            }
            assertFalse(db.flushPendingStateEpochCommit(), "Rolled-back outer tx must report false")
            assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 2. Subsequent committed nested tx advances cleanly to epoch 3 and flush retires epoch 2.
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x22 })
                }
            }
            assertTrue(db.flushPendingStateEpochCommit(), "Committed outer tx must finalize epoch 3")
            assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 3. Re-entrant nested withMonotonicStateAdvance piggybacks without deadlock and advances once.
            db.withMonotonicStateAdvance(shouldAdvance = { false }) {
                db.withMonotonicStateAdvance {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x33 })
                }
            }
            assertEquals(4L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 4L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 4. 16 concurrent advances on Dispatchers.Default serialize cleanly to epoch 20.
            (1..16).map { i ->
                async(Dispatchers.Default) {
                    db.withMonotonicStateAdvance {
                        // No-op DB write inside atomic advance
                        i
                    }
                }
            }.awaitAll()

            assertEquals(20L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 20L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
            assertNull(loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H3 - P1 #2 reopenInbox advances distinct monotonic epochs per gift wrap and rejects rollback between wraps`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-reopen-inbox-per-wrap")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-reopen-passphrase".toCharArray(), appDir)

        val us = KeyPair()
        val readOnlyUs = KeyPair(pubKey = us.pubKey)
        val peer = KeyPair()
        val usHex = us.pubKey.toHexKey()
        val peerHex = peer.pubKey.toHexKey()
        val relay = "wss://relay.example"
        val roomId = ChatRoom.deriveChatRoomId(setOf(peerHex, usHex))
        val dkgId = "dkg-reopen-inbox"
        val session1 = "e2".repeat(32)
        val session2 = "e3".repeat(32)

        fun wrapFrostFailure(sessionId: String, createdAtSec: Long): NostrEvent {
            val signer = NostrSignerSync(peer)
            val rumorJson = """{"pubkey":"$peerHex","created_at":$createdAtSec,"kind":${FrostSigningEvents.FAILURE},"tags":[["p","$usHex"],["frost_session","$sessionId"]],"content":"abort-$sessionId"}"""
            val seal = signer.signNormal<SealEvent>(
                createdAt = createdAtSec,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = signer.nip44Encrypt(plaintext = rumorJson, toPublicKey = usHex),
            )
            val giftWrap = GiftWrapEvent.create(
                event = seal,
                recipientPubKey = usHex,
                createdAt = createdAtSec + 10L,
            )
            return NostrEvent(
                id = giftWrap.id,
                pubKey = giftWrap.pubKey,
                kind = giftWrap.kind,
                tags = giftWrap.tags,
                content = giftWrap.content,
                sig = giftWrap.sig,
                createdAt = Instant.fromEpochSeconds(giftWrap.createdAt),
            )
        }

        val wrap1 = wrapFrostFailure(session1, 1_700_000_100L)
        val wrap2 = wrapFrostFailure(session2, 1_700_000_200L)

        // Part A: reopenInbox opens both wraps in one sweep, advancing a DISTINCT epoch per wrap (1 -> 2 -> 3).
        val db1 = openPersistent(appDir)
        var anchorId = ""
        try {
            seedRoomAndUser(db1, usHex, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_050L)
            db1.dkgSessionDao().upsert(
                DkgSession(
                    id = dkgId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = peerHex,
                    userPublicKey = usHex,
                    hostPublicKey = usHex,
                    threshold = 2,
                    participantCount = 2,
                    participantPublicKeys = "$peerHex,$usHex",
                    round1Random = "11".repeat(32),
                    round2AuxRandom = "22".repeat(32),
                    stage = DkgRitualStage.COMPLETE,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            db1.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = dkgId,
                    userPublicKey = usHex,
                    participantPublicKey = peerHex,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = peerHex,
                ),
            )
            db1.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = dkgId,
                    userPublicKey = usHex,
                    participantPublicKey = usHex,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = usHex,
                ),
            )
            for (sid in listOf(session1, session2)) {
                db1.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sid,
                        chatRoomId = roomId,
                        coordinatorPublicKey = peerHex,
                        userPublicKey = usHex,
                        dkgSessionId = dkgId,
                        threshold = 2,
                        participantCount = 2,
                        signerId = 1,
                        stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                        signerIds = "0,1",
                        createdAt = now,
                        updatedAt = now,
                    ),
                    listOf(
                        FrostSigningItem(
                            sessionId = sid,
                            userPublicKey = usHex,
                            itemIndex = 0,
                            eventId = sid,
                            unsignedEventJson = """{"kind":1,"content":"$sid"}""",
                            nonceRandom = "f1".repeat(32),
                        ),
                    ),
                )
            }
            // Store both wraps unread under readOnlyUs.
            db1.nostrDao().storeNostrEvent(wrap1, relay, listOf(relay), 0, readOnlyUs)
            db1.flushPendingStateEpochCommit()
            db1.nostrDao().storeNostrEvent(wrap2, relay, listOf(relay), 0, readOnlyUs)
            db1.flushPendingStateEpochCommit()
            assertEquals(1L, db1.secretCipherHolder.currentCommittedStateEpoch())
            anchorId = assertNotNull(db1.secretCipherHolder.currentAnchorIdForTest())

            // Reopen both wraps in a single reopenInbox sweep: each wrap MUST advance its own epoch!
            assertEquals(2, db1.nostrDao().reopenInbox(us))
            assertEquals(FrostSigningStage.FAILED, db1.frostSigningSessionDao().getSessionById(session1, usHex)?.stage)
            assertEquals(FrostSigningStage.FAILED, db1.frostSigningSessionDao().getSessionById(session2, usHex)?.stage)
            assertEquals("", db1.frostSigningSessionDao().getItems(session1, usHex).single().nonceRandom)
            assertEquals("", db1.frostSigningSessionDao().getItems(session2, usHex).single().nonceRandom)
            assertEquals(3L, db1.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
        } finally {
            db1.close()
        }

        // Part B: Restoring a snapshot captured BETWEEN wrap 1 (epoch 2) and wrap 2 (epoch 3) MUST fail closed.
        val appDirB = newDir("giza-h3-between-wraps-rollback")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("h3-between-wraps-passphrase".toCharArray(), appDirB)
        val wrapB1 = wrapFrostFailure(session1, 1_700_000_300L)
        val wrapB2 = wrapFrostFailure(session2, 1_700_000_400L)
        openPersistent(appDirB).let { db ->
            try {
                seedRoomAndUser(db, usHex, roomId)
                val now = Instant.fromEpochSeconds(1_700_000_050L)
                db.dkgSessionDao().upsert(
                    DkgSession(
                        id = dkgId,
                        chatRoomId = roomId,
                        coordinatorPublicKey = peerHex,
                        userPublicKey = usHex,
                        hostPublicKey = usHex,
                        threshold = 2,
                        participantCount = 2,
                        participantPublicKeys = "$peerHex,$usHex",
                        round1Random = "11".repeat(32),
                        round2AuxRandom = "22".repeat(32),
                        stage = DkgRitualStage.COMPLETE,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
                db.dkgSessionDao().upsert(
                    DkgParticipantMessage(
                        sessionId = dkgId,
                        userPublicKey = usHex,
                        participantPublicKey = peerHex,
                        kind = DkgRitualEvents.HOST_KEY,
                        payload = peerHex,
                    ),
                )
                db.dkgSessionDao().upsert(
                    DkgParticipantMessage(
                        sessionId = dkgId,
                        userPublicKey = usHex,
                        participantPublicKey = usHex,
                        kind = DkgRitualEvents.HOST_KEY,
                        payload = usHex,
                    ),
                )
                for (sid in listOf(session1, session2)) {
                    db.frostSigningSessionDao().upsertSessionAndItems(
                        FrostSigningSession(
                            id = sid,
                            chatRoomId = roomId,
                            coordinatorPublicKey = peerHex,
                            userPublicKey = usHex,
                            dkgSessionId = dkgId,
                            threshold = 2,
                            participantCount = 2,
                            signerId = 1,
                            stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                            signerIds = "0,1",
                            createdAt = now,
                            updatedAt = now,
                        ),
                        listOf(
                            FrostSigningItem(
                                sessionId = sid,
                                userPublicKey = usHex,
                                itemIndex = 0,
                                eventId = sid,
                                unsignedEventJson = """{"kind":1,"content":"$sid"}""",
                                nonceRandom = "f2".repeat(32),
                            ),
                        ),
                    )
                }
                // Store & reopen wrap 1 only -> epoch 2 (session2 still has live nonce).
                db.nostrDao().storeNostrEvent(wrapB1, relay, listOf(relay), 0, readOnlyUs)
                db.flushPendingStateEpochCommit()
                assertEquals(1, db.nostrDao().reopenInbox(us))
                assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals("f2".repeat(32), db.frostSigningSessionDao().getItems(session2, usHex).single().nonceRandom)
                db.scrubFreedPagesVerified()
            } finally {
                db.close()
            }
        }
        val betweenWrapsSnapshot = snapshotDbAndDek(appDirB)

        // Now store & reopen wrap 2 -> epoch 3 (session2 nonce wiped).
        openPersistent(appDirB).let { db ->
            try {
                db.nostrDao().storeNostrEvent(wrapB2, relay, listOf(relay), 0, readOnlyUs)
                db.flushPendingStateEpochCommit()
                assertEquals(1, db.nostrDao().reopenInbox(us))
                assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals("", db.frostSigningSessionDao().getItems(session2, usHex).single().nonceRandom)
            } finally {
                db.close()
            }
        }

        // Restoring the between-wraps snapshot (epoch 2, reviving session2's live nonce) MUST fail closed!
        restoreDbAndDek(appDirB, betweenWrapsSnapshot)
        openPersistent(appDirB).let { rolledBack ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    rolledBack.frostSigningSessionDao().getItems(session2, usHex)
                }
            } finally {
                rolledBack.close()
            }
        }
    }

    @Test
    fun `H3 - P1 #3 saveRetainedEpochs replaces retained MLS secrets atomically inside monotonic epoch advance`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-retained-epochs")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-retained-passphrase".toCharArray(), appDir)
        val user = "f3".repeat(32)
        val roomId = "f4".repeat(32)

        fun encodeRetained(epoch: Long, fill: Byte): ByteArray {
            val w = TlsWriter()
            RetainedEpochSecrets(
                epoch = epoch,
                senderDataSecret = ByteArray(32) { fill },
                encryptionSecret = ByteArray(32) { (fill + 1).toByte() },
                leafCount = 2,
                exporterSecret = ByteArray(32) { (fill + 2).toByte() },
            ).encodeTls(w)
            return w.toByteArray()
        }

        val retained1 = encodeRetained(1L, 0x11)
        val retained2 = encodeRetained(2L, 0x22)
        var anchorId = ""

        // 1. Save full MLS state (epoch 2), capture snapshot BEFORE saveRetainedEpochs.
        openPersistent(appDir).let { db ->
            try {
                seedRoomAndUser(db, user, roomId)
                val store = RoomMlsGroupStateStore(db)
                store.save(roomId, ByteArray(48) { 0x44 })
                assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
                anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                db.scrubFreedPagesVerified()
            } finally {
                db.close()
            }
        }
        val preRetainedSnapshot = snapshotDbAndDek(appDir)

        // 2. Call saveRetainedEpochs -> MUST advance epoch to 3 atomically and verify malformed payload doesn't clobber existing rows!
        openPersistent(appDir).let { db ->
            try {
                val store = RoomMlsGroupStateStore(db)
                store.saveRetainedEpochs(roomId, listOf(retained1, retained2))
                assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(2, store.loadRetainedEpochs(roomId).size)
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                )

                // Malformed TLS entry must fail BEFORE deleting existing retained secrets or advancing epoch!
                assertFailsWith<Exception> {
                    store.saveRetainedEpochs(roomId, listOf(retained1, byteArrayOf(0x01, 0x02)))
                }
                assertEquals(2, store.loadRetainedEpochs(roomId).size)
                assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
            } finally {
                db.close()
            }
        }

        // 3. Restoring the pre-saveRetainedEpochs snapshot (epoch 2) MUST fail closed!
        restoreDbAndDek(appDir, preRetainedSnapshot)
        openPersistent(appDir).let { rolledBack ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    rolledBack.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId)
                }
            } finally {
                rolledBack.close()
            }
        }
    }

    @Test
    fun `H3 - Round 2 P1 remote-signer reopenInbox and deferred DM propagate transient flush failures and latch against epoch reuse`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-remote-flush-failure")
        val prefsDir = newDir("giza-h3-remote-prefs")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-remote-flush-passphrase".toCharArray(), appDir)

        val us = KeyPair()
        val publicUs = KeyPair(pubKey = us.pubKey)
        val peer = KeyPair()
        val usHex = us.pubKey.toHexKey()
        val peerHex = peer.pubKey.toHexKey()
        val relay = "wss://relay.example"
        val roomId = ChatRoom.deriveChatRoomId(setOf(peerHex, usHex))
        val dkgId = "dkg-remote-flush"
        val session1 = "a8".repeat(32)
        val session2 = "a9".repeat(32)

        fun wrapFrostFailure(sessionId: String, createdAtSec: Long): NostrEvent {
            val signer = NostrSignerSync(peer)
            val rumorJson = """{"pubkey":"$peerHex","created_at":$createdAtSec,"kind":${FrostSigningEvents.FAILURE},"tags":[["p","$usHex"],["frost_session","$sessionId"]],"content":"abort-$sessionId"}"""
            val seal = signer.signNormal<SealEvent>(
                createdAt = createdAtSec,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = signer.nip44Encrypt(plaintext = rumorJson, toPublicKey = usHex),
            )
            val giftWrap = GiftWrapEvent.create(
                event = seal,
                recipientPubKey = usHex,
                createdAt = createdAtSec + 10L,
            )
            return NostrEvent(
                id = giftWrap.id,
                pubKey = giftWrap.pubKey,
                kind = giftWrap.kind,
                tags = giftWrap.tags,
                content = giftWrap.content,
                sig = giftWrap.sig,
                createdAt = Instant.fromEpochSeconds(giftWrap.createdAt),
            )
        }

        val wrap1 = wrapFrostFailure(session1, 1_700_000_500L)
        val wrap2 = wrapFrostFailure(session2, 1_700_000_600L)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, usHex, roomId)
            val now = Instant.fromEpochSeconds(1_700_000_050L)
            db.dkgSessionDao().upsert(
                DkgSession(
                    id = dkgId,
                    chatRoomId = roomId,
                    coordinatorPublicKey = peerHex,
                    userPublicKey = usHex,
                    hostPublicKey = usHex,
                    threshold = 2,
                    participantCount = 2,
                    participantPublicKeys = "$peerHex,$usHex",
                    round1Random = "11".repeat(32),
                    round2AuxRandom = "22".repeat(32),
                    stage = DkgRitualStage.COMPLETE,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = dkgId,
                    userPublicKey = usHex,
                    participantPublicKey = peerHex,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = peerHex,
                ),
            )
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = dkgId,
                    userPublicKey = usHex,
                    participantPublicKey = usHex,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = usHex,
                ),
            )
            for (sid in listOf(session1, session2)) {
                db.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sid,
                        chatRoomId = roomId,
                        coordinatorPublicKey = peerHex,
                        userPublicKey = usHex,
                        dkgSessionId = dkgId,
                        threshold = 2,
                        participantCount = 2,
                        signerId = 1,
                        stage = FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES,
                        signerIds = "0,1",
                        createdAt = now,
                        updatedAt = now,
                    ),
                    listOf(
                        FrostSigningItem(
                            sessionId = sid,
                            userPublicKey = usHex,
                            itemIndex = 0,
                            eventId = sid,
                            unsignedEventJson = """{"kind":1,"content":"$sid"}""",
                            nonceRandom = "b9".repeat(32),
                        ),
                    ),
                )
            }
            db.nostrDao().storeNostrEvent(wrap1, relay, listOf(relay), 0, publicUs)
            db.flushPendingStateEpochCommit()
            db.nostrDao().storeNostrEvent(wrap2, relay, listOf(relay), 0, publicUs)
            db.flushPendingStateEpochCommit()
            val anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
            assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())

            val walletId = PrivateKey(us.privKey!!).publicKey().xOnly().toWalletId()
            val remoteSigner = NostrSignerInternal(us)
            val remoteIdentity = Identity.remoteSigner(
                id = walletId,
                config = RemoteSignerConfig(
                    userPublicKey = usHex,
                    remoteSignerPublicKey = usHex,
                    relays = listOf(relay),
                    clientPrivateKey = PrivateKey(us.privKey!!),
                    hostKeySeed = ByteArray(32) { 7 },
                ),
                signer = remoteSigner,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { File(prefsDir, "user.preferences_pb").absolutePath.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { File(prefsDir, "internal.preferences_pb").absolutePath.toPath() }),
            )
            val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default), MutableStateFlow(remoteIdentity))

            // Inject a transient failure on the FIRST platform epoch finalization during remote reopenInbox.
            val flushAttempts = AtomicInteger(0)
            db.secretCipherHolder.beforePlatformEpochCommitForTest = {
                if (flushAttempts.incrementAndGet() == 1) {
                    throw DatabaseSecretKeyException("simulated transient KeyStore/anchor flush failure")
                }
            }

            // 1. Remote reopenInbox MUST abort and propagate the flush error instead of swallowing it and continuing to wrap 2!
            assertFailsWith<DatabaseSecretKeyException> {
                repository.reopenInbox(publicUs)
            }
            // Wrap 1 committed in SQLite (session1 failed), wrap 2 was NEVER processed (session2 still live)!
            assertEquals(FrostSigningStage.FAILED, db.frostSigningSessionDao().getSessionById(session1, usHex)?.stage)
            assertEquals(FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES, db.frostSigningSessionDao().getSessionById(session2, usHex)?.stage)

            // 2. Structural latch check: while prior flush failed, ANY new nested outer-@Transaction write MUST fail closed!
            assertFailsWith<DatabaseStateRollbackException> {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x66 })
                    }
                }
            }

            // 3. Once the transient fault clears, flushing finishes wrap 1 at epoch 2, and re-running remote
            //    reopenInbox opens wrap 2 cleanly at epoch 3 (distinct epochs, zero reuse!).
            db.secretCipherHolder.beforePlatformEpochCommitForTest = null
            assertTrue(db.flushPendingStateEpochCommit())
            assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(1, repository.reopenInbox(publicUs))
            assertEquals(FrostSigningStage.FAILED, db.frostSigningSessionDao().getSessionById(session2, usHex)?.stage)
            assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 4. Deferred-DM path (completeDirectMessageIfRemote): when a flush failure happens inside
            //    completeDirectMessageIfRemote, it MUST propagate out rather than being swallowed!
            val dmSigner = NostrSignerSync(peer)
            val dmSeal = dmSigner.signNormal<SealEvent>(
                createdAt = 1_700_000_700L,
                kind = SealEvent.KIND,
                tags = emptyArray(),
                content = dmSigner.nip44Encrypt("""{"kind":14,"pubkey":"$peerHex","created_at":1700000700,"tags":[["p","$usHex"]],"content":"hi"}""", usHex),
            )
            val dmWrap = GiftWrapEvent.create(event = dmSeal, recipientPubKey = usHex, createdAt = 1_700_000_710L)
            val dmGroupEventId = "ab".repeat(32)
            val dmFiledAs = "ac".repeat(32)
            val dmNow = Instant.fromEpochSeconds(1_700_000_700L)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = dmGroupEventId,
                    pubKey = peerHex,
                    createdAt = dmNow,
                    kind = 445,
                    tags = emptyArray(),
                    content = "",
                    sig = "00".repeat(64),
                ),
            )
            db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = dmGroupEventId,
                    userPublicKey = usHex,
                    publicKey = peerHex,
                    chatRoomId = roomId,
                    signature = "00".repeat(64),
                    encryptedContent = "",
                    expiresAt = null,
                    createdAt = dmNow,
                ),
            )
            db.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = dmFiledAs,
                    publicKey = peerHex,
                    chatRoomId = roomId,
                    tags = emptyArray(),
                    content = "",
                    marmotGroupEventId = dmGroupEventId,
                    createdAt = dmNow,
                ),
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = peerHex,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = dmGroupEventId,
                    marmotInnerEventId = dmFiledAs,
                    chatRoomId = roomId,
                    content = "",
                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                    createdAt = dmNow,
                ),
            )
            val pendingDm = PendingMarmotDirectMessage(
                groupEventId = dmGroupEventId,
                chatRoomId = roomId,
                wrap = dmWrap,
                filedAs = dmFiledAs,
                senderIdentity = peerHex,
            )
            // Stage an unflushed epoch advance (simulating a deferred write inside persistRemoteDirectMessage)
            // and inject a transient flush failure into completeDirectMessageIfRemote.
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x77 })
                }
            }
            val dmFlushAttempts = AtomicInteger(0)
            db.secretCipherHolder.beforePlatformEpochCommitForTest = {
                if (dmFlushAttempts.incrementAndGet() == 1) {
                    throw DatabaseSecretKeyException("simulated deferred-DM transient flush failure")
                }
            }
            assertFailsWith<DatabaseSecretKeyException> {
                repository.completeDirectMessageIfRemote(pendingDm, publicUs, remoteSigner, dmGroupEventId)
            }
            db.secretCipherHolder.beforePlatformEpochCommitForTest = null
            assertTrue(db.flushPendingStateEpochCommit())
            assertEquals(4L, db.secretCipherHolder.currentCommittedStateEpoch())
        } finally {
            db.close()
        }
    }

    @Test
    fun `H3 - Round 3 P1 #1 direct outside-tx platform commit failure latches against subsequent nested write`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-direct-commit-latch")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-direct-latch-passphrase".toCharArray(), appDir)
        val user = "b4".repeat(32)
        val roomId = "b5".repeat(32)

        val db = openPersistent(appDir)
        try {
            seedRoomAndUser(db, user, roomId)
            val anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
            assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())

            // 1. Direct outside-transaction save commits SQLite epoch 2, then platform commit throws!
            db.secretCipherHolder.beforePlatformEpochCommitForTest = {
                throw DatabaseSecretKeyException("simulated direct-commit platform finalization failure")
            }
            assertFailsWith<DatabaseSecretKeyException> {
                RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x11 })
            }
            assertEquals(1L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 2. Subsequent nested @Transaction write MUST fail closed BEFORE its block executes
            //    (preventing different MLS/FROST state from committing under the same epoch 2)!
            var nestedBlockExecuted = false
            assertFailsWith<DatabaseStateRollbackException> {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        db.withMonotonicStateAdvance {
                            nestedBlockExecuted = true
                            RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x22 })
                        }
                    }
                }
            }
            assertFalse(nestedBlockExecuted, "Nested withMonotonicStateAdvance block must NEVER execute while pendingFlushFailure is latched")

            // 3. Clearing the transient fault and flushing finalizes epoch 2 and clears the latch;
            //    subsequent nested write then commits cleanly at distinct epoch 3!
            db.secretCipherHolder.beforePlatformEpochCommitForTest = null
            assertTrue(db.flushPendingStateEpochCommit())
            assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())

            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    RoomMlsGroupStateStore(db).save(roomId, ByteArray(32) { 0x33 })
                }
            }
            assertTrue(db.flushPendingStateEpochCommit())
            assertEquals(3L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `H3 - Round 3 P1 #2 membership removal commit restored to pre-removal C quarantines MLS room on production open and rejects hard rollbacks`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-removal-quarantine-recovery")
        val dirPath = appDir.absolutePath.toPath()
        val keySource = DatabaseSecretKeySource.PlatformKeyStore(dirPath)
        JvmKeyStore.unlock("h3-removal-quarantine-passphrase".toCharArray(), appDir)

        val alice = KeyPair()
        val bob = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()
        val bobHex = bob.pubKey.toHexKey()
        val roomId = "d6".repeat(32)
        val sessionId = "d7".repeat(32)
        val secretNonce = "9e8d7c6b".repeat(8)
        var anchorId = ""

        // 1. Build a REAL 2-member MLS group (Alice + Bob) at epoch 1.
        val aliceGroup = MlsGroup.create(
            alice.pubKey,
            Ed25519.generateKeyPair().privateKey,
            emptyList(),
            policy = MarmotGroupPolicy,
        )
        val bobBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(bob))
        aliceGroup.addMember(bobBundle.keyPackage.toTlsBytes())
        assertEquals(2, aliceGroup.members().size, "Pre-removal MLS group must contain both Alice and Bob")
        aliceGroup.encrypt(byteArrayOf(1))
        val preRemovalRatchet = assertNotNull(aliceGroup.exportOwnSenderRatchet())

        fun encodeRetained(epoch: Long): ByteArray {
            val w = TlsWriter()
            RetainedEpochSecrets(
                epoch = epoch,
                senderDataSecret = ByteArray(32) { 0x41 },
                encryptionSecret = ByteArray(32) { 0x42 },
                leafCount = 2,
                exporterSecret = ByteArray(32) { 0x43 },
            ).encodeTls(w)
            return w.toByteArray()
        }

        // Persist the pre-removal 2-member MLS group, sender ratchet, retained epoch secret,
        // publish obligation, live FROST session, and non-complete ConfederationCeremony.
        openPersistent(appDir).let { db ->
            try {
                seedRoomAndUser(db, aliceHex, roomId)
                val store = RoomMlsGroupStateStore(db)
                store.save(roomId, aliceGroup.saveState().encodeTls())
                assertTrue(store.saveSenderRatchet(roomId, preRemovalRatchet.encodeTls()))
                store.saveRetainedEpochs(roomId, listOf(encodeRetained(0L)))
                db.marmotPublishObligationDao().upsert(
                    MarmotPublishObligation(obligationId = "dc".repeat(32), bytes = byteArrayOf(1, 2, 3, 4)),
                )
                val now = Instant.fromEpochSeconds(1_700_000_100L)
                db.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sessionId,
                        chatRoomId = roomId,
                        coordinatorPublicKey = aliceHex,
                        userPublicKey = aliceHex,
                        dkgSessionId = "dkg-recovery",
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
                            userPublicKey = aliceHex,
                            itemIndex = 0,
                            eventId = "d8".repeat(32),
                            unsignedEventJson = """{"kind":1,"content":"recovery-test"}""",
                            nonceRandom = secretNonce,
                            aggregatedNonce = "d9".repeat(66),
                        ),
                    ),
                )
                db.confederationCeremonyDao().upsert(
                    ConfederationCeremony(
                        id = "confed-recovery",
                        proposalId = "da".repeat(32),
                        userPublicKey = aliceHex,
                        basisJson = "{}",
                        dealerSeeds = """{"g":"secret-seed"}""",
                        recoveryNonces = """{"g":"secret-nonce"}""",
                    ),
                )
                anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                assertEquals(4L, db.secretCipherHolder.currentCommittedStateEpoch())
                db.scrubFreedPagesVerified()
            } finally {
                db.close()
            }
        }

        // Capture pre-removal snapshot C (epoch 4) where Bob is still a member of the MLS group!
        val preRemovalSnapshot = snapshotDbAndDek(appDir)

        // 2. Execute a REAL membership-removal commit removing Bob at epoch 5 (C+1) inside an outer
        //    tx WITHOUT flushing platform finalization (simulating crash right after SQLite commit
        //    of Bob's removal, leaving platform at [4, 5]).
        val bobLeaf = aliceGroup.members().first { (_, leaf) ->
            (leaf.credential as Credential.Basic).identity.toHexKey() == bobHex
        }.first
        aliceGroup.proposeRemove(bobLeaf)
        aliceGroup.commit()
        assertEquals(1, aliceGroup.members().size, "Post-removal MLS group must exclude Bob")

        openPersistent(appDir).let { db ->
            try {
                db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        RoomMlsGroupStateStore(db).save(roomId, aliceGroup.saveState().encodeTls())
                    }
                }
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 4L, pendingEpoch = 5L),
                    loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                db.close()
            }
        }

        // 3. Attacker restores the pre-removal snapshot C (epoch 4, where Bob is still a member and
        //    FROST nonce is still live) while platform holds [4, 5].
        //    Production openPersistent(appDir) MUST recover without bricking AND strictly quarantine
        //    the MLS room so pre-removal keys (still held by Bob!) can NEVER be reopened or used!
        restoreDbAndDek(appDir, preRemovalSnapshot)
        openPersistent(appDir).let { recovered ->
            try {
                val room = assertNotNull(recovered.chatRoomDao().findChatRoomById(roomId))
                assertNull(
                    room.chatRoom.mlsGroupState,
                    "Ambiguous recovery MUST quarantine live MLS group state so pre-removal keys cannot be reopened",
                )
                assertNull(recovered.marmotSenderRatchetDao().forChatRoomId(roomId))
                assertTrue(recovered.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).isEmpty())
                assertTrue(recovered.marmotPublishObligationDao().getAll().isEmpty())

                val frostSession = assertNotNull(recovered.frostSigningSessionDao().getSessionById(sessionId, aliceHex))
                assertEquals(FrostSigningStage.FAILED, frostSession.stage)
                assertEquals("", recovered.frostSigningSessionDao().getItems(sessionId, aliceHex).single().nonceRandom)

                val confed = assertNotNull(recovered.confederationCeremonyDao().getCeremony("confed-recovery"))
                assertNull(confed.dealerSeeds)
                assertNull(confed.recoveryNonces)

                val report = assertNotNull(recovered.lastAmbiguousRecoveryReport())
                assertEquals(4L, report.previousEpoch)
                assertEquals(5L, report.recoveredEpoch)
                assertEquals(1, report.abortedFrostSessions)
                assertEquals(1, report.wipedFrostNonces)
                assertEquals(1, report.quarantinedMlsRooms)
                assertEquals(1, report.clearedSenderRatchets)
                assertEquals(1, report.clearedRetainedEpochSecrets)
                assertEquals(1, report.clearedPublishObligations)
                assertEquals(1, report.clearedConfederationCeremonies)

                assertEquals(5L, recovered.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 5L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                recovered.close()
            }
        }
        assertFalse(
            secretNonce in File(appDir, "aux.db").readBytes().toString(Charsets.ISO_8859_1),
            "Wiped FROST nonce must be scrubbed from aux.db on disk",
        )

        // 4. Hard-rollback boundedness check: production openPersistent AND direct recoverAmbiguousPendingEpoch
        //    MUST FAIL CLOSED on steady-state rollback (epoch 4 vs platform 5) and multi-step rollback ([5, 6] vs epoch 4)!
        restoreDbAndDek(appDir, preRemovalSnapshot)
        openPersistent(appDir).let { blocked ->
            try {
                val err = assertFailsWith<DatabaseStateRollbackException> {
                    blocked.chatRoomDao().findChatRoomById(roomId)
                }
                assertFalse(err.isAmbiguousPendingRecovery)
            } finally {
                blocked.close()
            }
        }
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).let { conn ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    DatabaseStateRollbackRecovery.recoverAmbiguousPendingEpoch(conn, keySource)
                }
            } finally {
                conn.close()
            }
        }
        beginPlatformStateEpochAdvance(anchorId, committedEpoch = 5L, nextEpoch = 6L, dir = dirPath, keyName = KeyStoreNames.KEY_NO_AUTH)
        openPersistent(appDir).let { blocked ->
            try {
                val err = assertFailsWith<DatabaseStateRollbackException> {
                    blocked.chatRoomDao().findChatRoomById(roomId)
                }
                assertFalse(err.isAmbiguousPendingRecovery)
            } finally {
                blocked.close()
            }
        }
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).let { conn ->
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    DatabaseStateRollbackRecovery.recoverAmbiguousPendingEpoch(conn, keySource)
                }
            } finally {
                conn.close()
            }
        }
    }

    @Test
    fun `H3 - Round 4 P1 #1 interrupted quarantine recovery resumes verified WAL and VACUUM scrub before retiring C and fails closed under busy reader`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-interrupted-scrub-recovery")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-scrub-recovery-passphrase".toCharArray(), appDir)
        val user = "e5".repeat(32)
        val roomId = "e6".repeat(32)
        val sessionId = "e7".repeat(32)
        val secretNonce = "7f6e5d4c".repeat(8)
        var anchorId = ""
        var rawLiveNonceCiphertext = ""

        // 1. Seed DB at epoch 1 with a live FROST signing session and capture its raw encrypted nonce ciphertext.
        openPersistent(appDir).let { db ->
            try {
                seedRoomAndUser(db, user, roomId)
                val now = Instant.fromEpochSeconds(1_700_000_100L)
                db.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sessionId,
                        chatRoomId = roomId,
                        coordinatorPublicKey = user,
                        userPublicKey = user,
                        dkgSessionId = "dkg-scrub",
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
                            eventId = "e8".repeat(32),
                            unsignedEventJson = """{"kind":1,"content":"scrub-test"}""",
                            nonceRandom = secretNonce,
                            aggregatedNonce = "e9".repeat(66),
                        ),
                    ),
                )
                anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
                rawLiveNonceCiphertext = db.rawFrostSigningSessionDao().getItems(sessionId, user).single().nonceRandom
                assertTrue(DatabaseSecretCipher.isEncryptedText(rawLiveNonceCiphertext))
            } finally {
                db.close()
            }
        }

        // 2. Open a concurrent reader BEFORE step 2 commits so SQLite keeps the pre-wipe page in
        //    main aux.db and the wiped epoch-2 commit in aux.db-wal (preventing db.close() from
        //    auto-checkpointing the WAL, simulating a crash right after SQLite COMMIT and before
        //    checkpoint/VACUUM or platform retirement!).
        val busyReader = BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath)
        try {
            busyReader.execSQL("BEGIN")
            busyReader.prepare("SELECT COUNT(*) FROM `ChatRoom`").use { stmt -> stmt.step() }

            openPersistent(appDir).let { db ->
                try {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.withMonotonicStateAdvance {
                                val s = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, user))
                                val items = db.frostSigningSessionDao().getItems(sessionId, user)
                                db.frostSigningSessionDao().upsertSessionAndItems(
                                    s.copy(stage = FrostSigningStage.FAILED, failureReason = "interrupted"),
                                    items.map { it.copy(nonceRandom = "") },
                                )
                            }
                        }
                    }
                    assertEquals(
                        PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                        loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                    )
                } finally {
                    db.close()
                }
            }

            fun diskLatin1(): String = appDir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }

            // Confirm the pre-wipe ciphertext still lingers on disk (main aux.db / WAL) prior to scrub!
            assertTrue(
                rawLiveNonceCiphertext in diskLatin1(),
                "Pre-wipe ciphertext must still reside in un-scrubbed aux.db/WAL prior to recovery scrub",
            )

            // 3. While busyReader still holds its read transaction, reopening MUST fail closed
            //    WITHOUT retiring platform epoch 1!
            openPersistent(appDir).let { blocked ->
                try {
                    assertFailsWith<DatabaseSecretKeyException> {
                        blocked.frostSigningSessionDao().getSessionById(sessionId, user)
                    }
                } finally {
                    blocked.close()
                }
            }
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                "Busy-reader scrub failure must NOT retire platform epoch 1",
            )
        } finally {
            runCatching { busyReader.execSQL("ROLLBACK") }
            busyReader.close()
        }

        // 4. Once busy reader releases, reopen resumes verified WAL+VACUUM scrub, removes residual
        //    pre-wipe ciphertext from all aux.db* files on disk, and retires epoch 1 to steady 2!
        openPersistent(appDir).let { recovered ->
            try {
                assertEquals("", recovered.frostSigningSessionDao().getItems(sessionId, user).single().nonceRandom)
                assertEquals(2L, recovered.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
                )
            } finally {
                recovered.close()
            }
        }
        val postScrubDisk = appDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertFalse(
            rawLiveNonceCiphertext in postScrubDisk,
            "Verified recovery scrub must purge residual pre-wipe ciphertext from all aux.db* files on disk",
        )
    }

    @Test
    fun `H3 - Round 4 P1 #2 two-holder stale-epoch nested write fails closed and never regresses steady JVM epoch anchor`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-two-holder-stale-epoch")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("h3-two-holder-passphrase".toCharArray(), appDir)
        val user = "f5".repeat(32)
        val roomId = "f6".repeat(32)

        val dbA = openPersistent(appDir)
        val dbB = openPersistent(appDir)
        try {
            seedRoomAndUser(dbA, user, roomId)
            // Initialize both holders at epoch 1.
            assertNotNull(dbA.chatRoomDao().findChatRoomById(roomId))
            assertNotNull(dbB.chatRoomDao().findChatRoomById(roomId))
            val anchorId = assertNotNull(dbA.secretCipherHolder.currentAnchorIdForTest())
            assertEquals(1L, dbA.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(1L, dbB.secretCipherHolder.currentCommittedStateEpoch())

            // 1. Holder A commits MLS state at epoch 2 (steady JVM anchor = 2, pending = null).
            val stateFromA = ByteArray(32) { 0x41 }
            RoomMlsGroupStateStore(dbA).save(roomId, stateFromA)
            assertEquals(2L, dbA.secretCipherHolder.currentCommittedStateEpoch())
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 2. Direct beginPlatformStateEpochAdvance(1 -> 2) against steady 2 MUST fail closed (no anchor regression!).
            assertFailsWith<DatabaseStateRollbackException> {
                beginPlatformStateEpochAdvance(
                    anchorId = anchorId,
                    committedEpoch = 1L,
                    nextEpoch = 2L,
                    dir = dirPath,
                    keyName = KeyStoreNames.KEY_NO_AUTH,
                )
            }
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )

            // 3. Holder B (still cached at epoch 1 with stagedStateEpoch == null) attempts a nested
            //    @Transaction write -> MUST fail closed BEFORE executing its block, never reusing epoch 2
            //    and never regressing the JVM anchor back to [1, 2]!
            var holderBBlockExecuted = false
            assertFailsWith<DatabaseStateRollbackException> {
                dbB.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        dbB.withMonotonicStateAdvance {
                            holderBBlockExecuted = true
                            RoomMlsGroupStateStore(dbB).save(roomId, ByteArray(32) { 0x42 })
                        }
                    }
                }
            }
            assertFalse(holderBBlockExecuted, "Stale holder B must fail closed before executing its write block")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH),
            )
            assertEquals(
                stateFromA.joinToString("") { "%02x".format(it) },
                dbA.chatRoomDao().getMlsGroupState(roomId),
                "Holder A's committed MLS state must remain untouched",
            )
        } finally {
            dbB.close()
            dbA.close()
        }
    }

    @Test
    fun `M9 - Round 8 post-commit platform finalization failure preserves committed obligation and follow-up, while outer tx rollback reconciles in-memory gate`() = runBlocking<Unit> {
        val appDir = newDir("giza-m9-post-commit-and-outer-rollback")
        JvmKeyStore.unlock("m9-post-commit-passphrase".toCharArray(), appDir)
        val alice = KeyPair()
        val bob = KeyPair()
        val charlie = KeyPair()
        val dave = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()
        val roomId = "a7".repeat(32)

        val aliceGroup = MlsGroup.create(
            alice.pubKey,
            Ed25519.generateKeyPair().privateKey,
            emptyList(),
            policy = MarmotGroupPolicy,
        )
        val bobBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(bob))
        aliceGroup.addMember(bobBundle.keyPackage.toTlsBytes())
        val charlieBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(charlie))
        val daveBundle = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(dave))

        openPersistent(appDir).let { db ->
            try {
                seedRoomAndUser(db, aliceHex, roomId)
                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = "45".repeat(32),
                        pubKey = aliceHex,
                        createdAt = Instant.fromEpochSeconds(1_700_000_001),
                        kind = com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent.KIND,
                        tags = emptyArray(),
                        content = "",
                        sig = "00".repeat(64),
                    )
                )
                db.participantDao().upsert(
                    listOf(
                        mobi.giza.compose.database.model.Participant(
                            participantPublicKey = aliceHex,
                            chatRoomId = roomId,
                            relayHint = "wss://relay.example.com",
                        )
                    )
                )
                db.marmotEngine.groupManager.adoptGroup(roomId, aliceGroup)
                val initialEpoch = assertNotNull(db.marmotEngine.groupFor(roomId)).epoch

                // 1. P1 #4: Outer Room transaction fails AFTER prepareGatedCommit returns (simulating
                //    outer @Transaction COMMIT rollback). SQLite rolls back the obligation row; the
                //    in-memory gate and follow-up MUST reconcile cleanly instead of wedging the room.
                var rolledBackFollowUpRan = false
                assertFailsWith<IllegalStateException> {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.marmotEngine.prepareGatedCommit(
                                routingId = roomId,
                                relays = listOf("wss://relay.example.com"),
                                onConfirmed = { rolledBackFollowUpRan = true },
                            ) { manager, id ->
                                manager.stageAddMember(id, charlieBundle.keyPackage.toTlsBytes())
                            }
                            throw IllegalStateException("simulated-outer-tx-commit-rollback")
                        }
                    }
                }
                assertTrue(db.marmotPublishObligationDao().getAll().isEmpty())
                assertTrue(
                    db.marmotEngine.canPrepareLocalCommit(roomId),
                    "canPrepareLocalCommit must reconcile in-memory gate after outer transaction rollback",
                )
                assertTrue(db.marmotEngine.gate.allPending().isEmpty())
                assertFalse(rolledBackFollowUpRan)

                // 1b. Round 9 P1 #2: Outer Room transaction raises DISBANDING or LEAVING outbound
                //     gate and rolls back BEFORE preparing an obligation. Reconciliation MUST clear
                //     the stale in-memory outbound gate too so retries are not blocked until restart.
                assertFailsWith<IllegalStateException> {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.marmotEngine.gate.raiseGate(
                                roomId,
                                com.vitorpamplona.marmot.protocolCore.LocalOutboundGate.DISBANDING,
                            )
                            throw IllegalStateException("simulated-disband-tx-rollback")
                        }
                    }
                }
                assertTrue(db.marmotPublishObligationDao().getAllGates().isEmpty())
                assertNull(
                    db.marmotEngine.outboundGate(roomId),
                    "outboundGate reconciliation must clear rolled-back in-memory DISBANDING gate",
                )
                assertTrue(
                    db.marmotEngine.canPrepareLocalCommit(roomId),
                    "Room must not remain blocked by rolled-back DISBANDING gate",
                )

                assertFailsWith<IllegalStateException> {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.marmotEngine.gate.raiseGate(
                                roomId,
                                com.vitorpamplona.marmot.protocolCore.LocalOutboundGate.LEAVING,
                            )
                            throw IllegalStateException("simulated-leave-tx-rollback")
                        }
                    }
                }
                assertTrue(db.marmotPublishObligationDao().getAllGates().isEmpty())
                db.marmotEngine.reconcileGateWithStore()
                assertNull(
                    db.marmotEngine.gate.outboundGate(roomId),
                    "reconcileGateWithStore must clear rolled-back in-memory LEAVING gate",
                )
                assertTrue(db.marmotEngine.canPrepareLocalCommit(roomId))

                // 2. P1 #1: Post-commit platform state-epoch finalization failure inside
                //    withMonotonicStateAdvance MUST NOT delete the already-committed obligation or
                //    drop the bound follow-up.
                var postCommitFollowUpRan = false
                db.secretCipherHolder.beforePlatformEpochCommitForTest = {
                    throw IllegalStateException("simulated-post-commit-platform-finalization-failure")
                }
                assertFailsWith<IllegalStateException> {
                    db.marmotEngine.prepareGatedCommit(
                        routingId = roomId,
                        relays = listOf("wss://relay.example.com"),
                        onConfirmed = { postCommitFollowUpRan = true },
                    ) { manager, id ->
                        manager.stageAddMember(id, daveBundle.keyPackage.toTlsBytes())
                    }
                }
                // Clear injected fault so subsequent flush + relay confirmation succeed cleanly.
                db.secretCipherHolder.beforePlatformEpochCommitForTest = null

                val committedObligations = db.marmotPublishObligationDao().getAll()
                assertEquals(
                    1,
                    committedObligations.size,
                    "Post-commit finalization failure must preserve committed MarmotPublishObligation row",
                )
                val obligationId = committedObligations.single().obligationId
                assertFalse(
                    db.marmotEngine.canPrepareLocalCommit(roomId),
                    "In-memory gate must remain raised for the committed obligation",
                )

                val outcome = db.marmotEngine.confirmPublished(obligationId)
                assertEquals(mobi.giza.compose.managers.MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
                assertEquals(initialEpoch + 1L, assertNotNull(db.marmotEngine.groupFor(roomId)).epoch)
                assertTrue(
                    postCommitFollowUpRan,
                    "Follow-up bound across post-commit finalization failure must run on relay confirmation",
                )
            } finally {
                db.secretCipherHolder.beforePlatformEpochCommitForTest = null
                db.close()
            }
        }
    }

    @Test
    fun externalCancellationDuringMonotonicStateAdvanceDoesNotLeaveAmbiguousPendingEpoch() = runBlocking {
        val appDir = newDir("giza-cancel-monotonic-advance")
        JvmKeyStore.unlock("cancel-monotonic-passphrase".toCharArray(), appDir)
        val owner = "b1".repeat(32)
        val blobName = "cancel_regression_blob"
        val blobBytes = byteArrayOf(1, 2, 3, 4)

        val db = openPersistent(appDir)
        try {
            // Ensure schema and epoch anchor are initialized before racing cancellation.
            db.marmotDeviceGroupBlobDao().get(owner, blobName)

            val enteredBlock = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                db.withMonotonicStateAdvance {
                    enteredBlock.complete(Unit)
                    proceed.await()
                    db.marmotDeviceGroupBlobDao().upsert(
                        mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                            ownerPublicKey = owner,
                            name = blobName,
                            bytes = blobBytes,
                        ),
                    )
                }
            }

            enteredBlock.await()
            job.cancel()
            proceed.complete(Unit)
            job.join()
            assertTrue(job.isCancelled, "Cancelled caller must still observe cancellation after atomic finalization")
            val anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
            assertNull(
                loadPlatformStateEpoch(anchorId, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch,
                "pendingEpoch must be cleared before reopen after cancelled monotonic advance",
            )
        } finally {
            db.close()
        }

        val reopened = openPersistent(appDir)
        try {
            val saved = assertNotNull(
                reopened.marmotDeviceGroupBlobDao().get(owner, blobName),
                "Committed write completed under NonCancellable must survive reopen",
            )
            assertTrue(saved.bytes.contentEquals(blobBytes))
            assertNull(
                reopened.lastAmbiguousRecoveryReport(),
                "External cancellation during withMonotonicStateAdvance must not leave an ambiguous pending state epoch",
            )
        } finally {
            reopened.close()
        }
    }

    @Test
    fun nestedOuterTransactionCancellationFlushesPendingEpochOnBothCommitAndRollback() = runBlocking<Unit> {
        val appDir = newDir("giza-nested-cancel-flush")
        val dirPath = appDir.absolutePath.toPath()
        JvmKeyStore.unlock("nested-cancel-flush-passphrase".toCharArray(), appDir)
        val owner = "c2".repeat(32)
        val committedBlob = "nested_committed_blob"
        val rolledBackBlob = "nested_rolled_back_blob"

        val db = openPersistent(appDir)
        try {
            db.marmotDeviceGroupBlobDao().get(owner, committedBlob)
            val anchorId = assertNotNull(db.secretCipherHolder.currentAnchorIdForTest())
            val startEpoch = db.secretCipherHolder.currentCommittedStateEpoch()

            // (a) Committed outer transaction with cancellation right as the transaction completes.
            val enteredCommit = CompletableDeferred<Unit>()
            val proceedCommit = CompletableDeferred<Unit>()
            val commitJob = launch(Dispatchers.IO) {
                try {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.withMonotonicStateAdvance {
                                db.marmotDeviceGroupBlobDao().upsert(
                                    mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                                        ownerPublicKey = owner,
                                        name = committedBlob,
                                        bytes = byteArrayOf(10, 20),
                                    ),
                                )
                            }
                            enteredCommit.complete(Unit)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                proceedCommit.await()
                            }
                        }
                    }
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        db.flushPendingStateEpochCommit()
                        db.flushPendingWalScrubIfNeeded()
                    }
                }
            }
            enteredCommit.await()
            commitJob.cancel()
            proceedCommit.complete(Unit)
            commitJob.join()
            assertTrue(commitJob.isCancelled)
            assertNotNull(db.marmotDeviceGroupBlobDao().get(owner, committedBlob))
            val afterCommitEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
            assertEquals(startEpoch + 1L, afterCommitEpoch)
            assertNull(
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch,
                "pendingEpoch must be cleared before reopen after cancelled committed nested tx",
            )

            // Subsequent outer tx advances cleanly to a distinct epoch (cannot reuse afterCommitEpoch).
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    db.withMonotonicStateAdvance {
                        db.marmotDeviceGroupBlobDao().upsert(
                            mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                                ownerPublicKey = owner,
                                name = "after_commit_blob",
                                bytes = byteArrayOf(30),
                            ),
                        )
                    }
                }
            }
            assertTrue(db.flushPendingStateEpochCommit())
            val beforeRollbackEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
            assertEquals(afterCommitEpoch + 1L, beforeRollbackEpoch)

            // (b) Rolled-back outer transaction with cancellation after nested withMonotonicStateAdvance staged [C, C+1].
            val enteredRollback = CompletableDeferred<Unit>()
            val proceedRollback = CompletableDeferred<Unit>()
            val rollbackJob = launch(Dispatchers.IO) {
                try {
                    db.useWriterConnection { tx ->
                        tx.immediateTransaction {
                            db.withMonotonicStateAdvance {
                                db.marmotDeviceGroupBlobDao().upsert(
                                    mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                                        ownerPublicKey = owner,
                                        name = rolledBackBlob,
                                        bytes = byteArrayOf(40, 50),
                                    ),
                                )
                            }
                            enteredRollback.complete(Unit)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                proceedRollback.await()
                            }
                            throw IllegalStateException("simulated-outer-tx-rollback")
                        }
                    }
                } catch (_: IllegalStateException) {
                    // Expected rollback.
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        db.flushPendingStateEpochCommit()
                        db.flushPendingWalScrubIfNeeded()
                    }
                }
            }
            enteredRollback.await()
            rollbackJob.cancel()
            proceedRollback.complete(Unit)
            rollbackJob.join()
            assertTrue(rollbackJob.isCancelled)
            val afterRollbackEpoch = db.secretCipherHolder.currentCommittedStateEpoch()
            assertEquals(beforeRollbackEpoch + 1L, afterRollbackEpoch)
            assertNull(
                loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch,
                "pendingEpoch must be cleared before reopen after cancelled rolled-back nested tx",
            )
            assertNull(db.marmotDeviceGroupBlobDao().get(owner, rolledBackBlob))

            // Next outer tx moves strictly forward beyond the retired rolled-back epoch.
            db.useWriterConnection { tx ->
                tx.immediateTransaction {
                    db.withMonotonicStateAdvance {
                        db.marmotDeviceGroupBlobDao().upsert(
                            mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                                ownerPublicKey = owner,
                                name = "after_rollback_blob",
                                bytes = byteArrayOf(60),
                            ),
                        )
                    }
                }
            }
            assertTrue(db.flushPendingStateEpochCommit())
            assertEquals(afterRollbackEpoch + 1L, db.secretCipherHolder.currentCommittedStateEpoch())
            assertNull(loadPlatformStateEpoch(anchorId, dirPath, KeyStoreNames.KEY_NO_AUTH)?.pendingEpoch)
        } finally {
            db.close()
        }

        val reopened = openPersistent(appDir)
        try {
            assertNull(reopened.lastAmbiguousRecoveryReport())
            assertNotNull(reopened.marmotDeviceGroupBlobDao().get(owner, committedBlob))
            assertNull(reopened.marmotDeviceGroupBlobDao().get(owner, rolledBackBlob))
            assertNotNull(reopened.marmotDeviceGroupBlobDao().get(owner, "after_rollback_blob"))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `H3 - persistent PlatformKeyStore database keeps PRAGMA synchronous FULL before and after monotonic epoch advance`() = runBlocking<Unit> {
        val appDir = newDir("giza-h3-sync-full")
        JvmKeyStore.unlock("h3-sync-full-passphrase".toCharArray(), appDir)
        val owner = "d3".repeat(32)

        openPersistent(appDir).let { db ->
            try {
                suspend fun assertWriterAndReaderSynchronousFull(phase: String) {
                    val writerSync = db.useWriterConnection { tx ->
                        tx.usePrepared("PRAGMA synchronous") { stmt ->
                            assertTrue(stmt.step())
                            stmt.getLong(0)
                        }
                    }
                    val readerSync = db.useReaderConnection { tx ->
                        tx.usePrepared("PRAGMA synchronous") { stmt ->
                            assertTrue(stmt.step())
                            stmt.getLong(0)
                        }
                    }
                    assertEquals(2L, writerSync, "Writer connection must stay at synchronous = FULL (2) $phase")
                    assertEquals(2L, readerSync, "Reader connection must stay at synchronous = FULL (2) $phase")
                }

                db.marmotDeviceGroupBlobDao().get(owner, "init")
                assertWriterAndReaderSynchronousFull("after open")

                db.withMonotonicStateAdvance {
                    db.marmotDeviceGroupBlobDao().upsert(
                        mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                            ownerPublicKey = owner,
                            name = "sync_full_probe",
                            bytes = byteArrayOf(7, 8, 9),
                        ),
                    )
                }
                assertEquals(2L, db.secretCipherHolder.currentCommittedStateEpoch())
                assertWriterAndReaderSynchronousFull("after withMonotonicStateAdvance")
            } finally {
                db.close()
            }
        }
    }
}
