package mobi.giza.compose.security

import androidx.room3.Room
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.sun.jna.platform.win32.WinBase
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.MarmotPublishObligation
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotConvergenceWindow
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.ShareRefreshConfirmation
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import okio.Path.Companion.toPath

class DatabaseSecretEncryptionJvmTest {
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
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        return getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
    }

    private fun dbFilesBytesAsLatin1(appDir: File): String =
        appDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }

    private fun dbFilesRawBytes(appDir: File): ByteArray {
        val parts = appDir.listFiles().orEmpty()
            .filter { it.name.startsWith("aux.db") && it.isFile }
            .map { it.readBytes() }
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (p in parts) {
            p.copyInto(out, offset)
            offset += p.size
        }
        return out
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

    private data class SecretFixture(
        val user: String = KeyPair().pubKey.toHexKey(),
        val peer: String = KeyPair().pubKey.toHexKey(),
        val roomId: String = "11".repeat(32),
        val bundleId: String = "22".repeat(32),
        val initKey: String = "a1".repeat(32),
        val encKey: String = "b2".repeat(32),
        val sigKey: String = "c3".repeat(32),
        val mlsState: String = "d4".repeat(48),
        val senderDataSecret: ByteArray = "RETAINED-SENDER-DATA-SECRET-32B!".encodeToByteArray(),
        val encryptionSecret: ByteArray = "RETAINED-ENCRYPTION-SECRET-32BY!".encodeToByteArray(),
        val exporterSecret: ByteArray = "RETAINED-EXPORTER-SECRET-32BYTE!".encodeToByteArray(),
        val ratchetRecord: ByteArray = "SENDER-RATCHET-SECRET-RECORD-40BYTES!!!!".encodeToByteArray(),
        val convergenceWindow: ByteArray = "CONVERGENCE-WINDOW-RETAINED-PARENT-STATES".encodeToByteArray(),
        val dkgRound1: String = "e5".repeat(32),
        val dkgRound2: String = "f6".repeat(32),
        val dkgShare: String = "07".repeat(32),
        val gen1Share: String = "18".repeat(32),
        val refreshRound1: String = "29".repeat(32),
        val refreshAux: String = "3a".repeat(32),
        val repairRandom: String = "4b".repeat(32),
        val inboxRound1: String = "5c".repeat(32),
        val inboxRound2: String = "6d".repeat(32),
        val inboxSecret: String = "7e".repeat(32),
        val frostNonce: String = "8f".repeat(32),
        val groupConvKey: String = "90".repeat(32),
        val dealerSeeds: String = """{"group-a":"secret-dealer-seed-value-001"}""",
        val recoveryNonces: String = """{"group-a":"secret-recovery-nonce-value-001"}""",
        val govPriorState: String = "e1".repeat(48),
        val govPendingState: String = "f2".repeat(48),
        val obligationBytes: ByteArray = "PUBLISH-OBLIGATION-EMBEDDED-MLS-STATE-44B!!".encodeToByteArray(),
        val preCommitExporterSecret: ByteArray = "PRE-COMMIT-EXPORTER-SECRET-32BYT".encodeToByteArray(),
    ) {
        val allTextSecrets: List<String> = listOf(
            initKey,
            encKey,
            sigKey,
            mlsState,
            dkgRound1,
            dkgRound2,
            dkgShare,
            gen1Share,
            refreshRound1,
            refreshAux,
            repairRandom,
            inboxRound1,
            inboxRound2,
            inboxSecret,
            frostNonce,
            groupConvKey,
            dealerSeeds,
            recoveryNonces,
            govPriorState,
            govPendingState,
        )

        val allBlobSecrets: List<ByteArray> = listOf(
            senderDataSecret,
            encryptionSecret,
            exporterSecret,
            ratchetRecord,
            convergenceWindow,
            obligationBytes,
            preCommitExporterSecret,
        )
    }

    private suspend fun seedBaseEntities(db: GizaDatabase, f: SecretFixture) {
        val evId = "c".repeat(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = evId, pubKey = f.user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = f.user, userName = "tester", nostrEventId = evId))
    }

    private suspend fun writeAllSecretsThroughPublicDaos(db: GizaDatabase, f: SecretFixture) {
        seedBaseEntities(db, f)
        db.chatRoomDao().upsert(
            ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "room", description = null, mlsGroupState = f.mlsState),
        )
        db.marmotKeyPackageBundleDao().upsert(
            MarmotKeyPackageBundle(
                id = f.bundleId,
                publicKey = f.user,
                tlsEncodedMarmotKeyPackage = byteArrayOf(1, 2, 3),
                ncryptsecInitPrivateKey = f.initKey,
                ncryptsecEncryptionPrivateKey = f.encKey,
                ncryptsecSignaturePrivateKey = f.sigKey,
            ),
        )
        db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = f.roomId,
                epoch = 7L,
                senderDataSecret = f.senderDataSecret,
                encryptionSecret = f.encryptionSecret,
                leafCount = 2,
                exporterSecret = f.exporterSecret,
            ),
        )
        db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = f.roomId,
                epoch = 7L,
                leafIndex = 0,
                applicationGeneration = 3,
                record = f.ratchetRecord,
            ),
        )
        db.marmotConvergenceWindowDao().upsert(
            MarmotConvergenceWindow(chatRoomId = f.roomId, record = f.convergenceWindow),
        )
        db.dkgSessionDao().upsert(
            DkgSession(
                id = "dkg-1",
                chatRoomId = f.roomId,
                coordinatorPublicKey = f.user,
                userPublicKey = f.user,
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = f.user,
                round1Random = f.dkgRound1,
                round2AuxRandom = f.dkgRound2,
                thresholdPublicKey = "02" + "cc".repeat(32),
                secretShare = f.dkgShare,
                createdAt = Instant.fromEpochSeconds(1000),
            ),
        )
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = "dkg-1",
                userPublicKey = f.user,
                generation = 1,
                secretShare = f.gen1Share,
                publicShares = "02" + "aa".repeat(32),
                state = ShareGenerationState.ACTIVE,
            ),
        )
        db.shareRefreshDao().upsert(
            ShareRefreshSession(
                id = "refresh-1",
                chatRoomId = f.roomId,
                dkgSessionId = "dkg-1",
                coordinatorPublicKey = f.user,
                userPublicKey = f.user,
                baseGeneration = 0,
                recipientIds = "1,2",
                round1Random = f.refreshRound1,
                auxRandom = f.refreshAux,
            ),
        )
        db.shareRepairDao().upsert(
            ShareRepairSession(
                id = "repair-1",
                chatRoomId = f.roomId,
                dkgSessionId = "dkg-1",
                generation = 1,
                targetId = 3,
                targetPublicKey = f.peer,
                targetHostPublicKey = "02" + "dd".repeat(32),
                helperIds = "1,2",
                userPublicKey = f.user,
                sessionRandom = f.repairRandom,
            ),
        )
        db.inboxKeyDao().upsertCeremony(
            InboxKeyCeremony(
                id = "inbox-ceremony-1",
                chatRoomId = f.roomId,
                generation = 1,
                coordinatorPublicKey = f.user,
                userPublicKey = f.user,
                participantPublicKeys = f.user,
                round1Random = f.inboxRound1,
                round2AuxRandom = f.inboxRound2,
            ),
        )
        db.inboxKeyDao().upsertKey(
            InboxKey(
                chatRoomId = f.roomId,
                userPublicKey = f.user,
                generation = 1,
                publicKey = "aa".repeat(32),
                secretKey = f.inboxSecret,
                recoveryData = null,
                ceremonyId = "inbox-ceremony-1",
            ),
        )
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = "frost-1",
                chatRoomId = f.roomId,
                coordinatorPublicKey = f.user,
                userPublicKey = f.user,
                dkgSessionId = "dkg-1",
                threshold = 2,
                participantCount = 3,
                signerId = 1,
            ),
        )
        db.frostSigningSessionDao().upsert(
            FrostSigningItem(
                sessionId = "frost-1",
                userPublicKey = f.user,
                itemIndex = 0,
                unsignedEventJson = "{}",
                eventId = "ee".repeat(32),
                nonceRandom = f.frostNonce,
            ),
        )
        db.groupDmDao().insertConversationKey(
            GroupConversationKey(
                chatRoomId = f.roomId,
                peer = f.peer,
                conversationKey = f.groupConvKey,
                roundId = "ff".repeat(32),
            ),
        )
        db.confederationCeremonyDao().upsert(
            ConfederationCeremony(
                id = "confed-1",
                proposalId = "ab".repeat(32),
                userPublicKey = f.user,
                basisJson = "{}",
                dealerSeeds = f.dealerSeeds,
                recoveryNonces = f.recoveryNonces,
            ),
        )
        db.governanceProposalDao().upsert(
            GovernanceProposal(
                id = "gov-1",
                chatRoomId = f.roomId,
                routingId = "66".repeat(32),
                epoch = 3L,
                frostSigningSessionId = "frost-1",
                commitEventId = "77".repeat(32),
                commitEventJson = "{}",
                priorStateHex = f.govPriorState,
                pendingStateHex = f.govPendingState,
            ),
        )
        db.marmotPublishObligationDao().upsert(
            MarmotPublishObligation(
                obligationId = "88".repeat(32),
                bytes = f.obligationBytes,
            ),
        )
        db.marmotCommitResultDao().upsert(
            MarmotCommitResult(
                id = "99".repeat(32),
                userPublicKey = f.user,
                peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                chatRoomId = f.roomId,
                isOneMemberInitialGroupCreation = false,
                commitBytes = byteArrayOf(1, 2, 3),
                welcomeBytes = null,
                groupInfoBytes = null,
                preCommitExporterSecret = f.preCommitExporterSecret,
            ),
        )
    }

    private suspend fun assertAllSecretsDecryptCleanly(db: GizaDatabase, f: SecretFixture) {
        assertEquals(f.mlsState, db.chatRoomDao().getMlsGroupState(f.roomId))
        assertEquals(f.mlsState, db.chatRoomDao().findChatRoomById(f.roomId)?.chatRoom?.mlsGroupState)

        val bundle = requireNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(f.bundleId))
        assertEquals(f.initKey, bundle.ncryptsecInitPrivateKey)
        assertEquals(f.encKey, bundle.ncryptsecEncryptionPrivateKey)
        assertEquals(f.sigKey, bundle.ncryptsecSignaturePrivateKey)

        val retained = db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(f.roomId).single()
        assertContentEquals(f.senderDataSecret, retained.senderDataSecret)
        assertContentEquals(f.encryptionSecret, retained.encryptionSecret)
        assertContentEquals(f.exporterSecret, retained.exporterSecret)

        val ratchet = requireNotNull(db.marmotSenderRatchetDao().forChatRoomId(f.roomId))
        assertContentEquals(f.ratchetRecord, ratchet.record)

        val window = requireNotNull(db.marmotConvergenceWindowDao().forChatRoomId(f.roomId))
        assertContentEquals(f.convergenceWindow, window.record)

        val dkg = requireNotNull(db.dkgSessionDao().getSessionById("dkg-1", f.user))
        assertEquals(f.dkgRound1, dkg.round1Random)
        assertEquals(f.dkgRound2, dkg.round2AuxRandom)
        assertEquals(f.dkgShare, dkg.secretShare)

        assertEquals(f.gen1Share, db.keyShareDao().getGeneration("dkg-1", f.user, 1)?.secretShare)

        val refresh = requireNotNull(db.shareRefreshDao().getSessionById("refresh-1", f.user))
        assertEquals(f.refreshRound1, refresh.round1Random)
        assertEquals(f.refreshAux, refresh.auxRandom)

        assertEquals(f.repairRandom, db.shareRepairDao().getSessionById("repair-1", f.user)?.sessionRandom)

        val inboxCeremony = requireNotNull(db.inboxKeyDao().getCeremony("inbox-ceremony-1", f.user))
        assertEquals(f.inboxRound1, inboxCeremony.round1Random)
        assertEquals(f.inboxRound2, inboxCeremony.round2AuxRandom)

        assertEquals(f.inboxSecret, db.inboxKeyDao().getKey(f.roomId, f.user, 1)?.secretKey)
        assertEquals(f.frostNonce, db.frostSigningSessionDao().getItem("frost-1", f.user, 0)?.nonceRandom)
        assertEquals(f.groupConvKey, db.groupDmDao().getConversationKey(f.roomId, f.peer)?.conversationKey)

        val confed = requireNotNull(db.confederationCeremonyDao().getCeremony("confed-1"))
        assertEquals(f.dealerSeeds, confed.dealerSeeds)
        assertEquals(f.recoveryNonces, confed.recoveryNonces)

        val gov = requireNotNull(db.governanceProposalDao().getById("gov-1"))
        assertEquals(f.govPriorState, gov.priorStateHex)
        assertEquals(f.govPendingState, gov.pendingStateHex)

        val obligation = db.marmotPublishObligationDao().getAll().single { it.obligationId == "88".repeat(32) }
        assertContentEquals(f.obligationBytes, obligation.bytes)

        val commitResult = requireNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById("99".repeat(32)))
        assertContentEquals(f.preCommitExporterSecret, commitResult.preCommitExporterSecret)
    }

    @Test
    fun `R12 - all 17 MLS and FROST secret tables are AEAD-encrypted on disk and survive restart under JvmKeyStore`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-roundtrip")
        JvmKeyStore.unlock("strong-passphrase-1".toCharArray(), appDir)
        val f = SecretFixture()

        val db1 = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db1, f)
            assertAllSecretsDecryptCleanly(db1, f)

            // Verify raw SQLite rows hold versioned AEAD envelopes, never plaintext.
            assertTrue(DatabaseSecretCipher.isEncryptedText(requireNotNull(db1.rawChatRoomDao().getMlsGroupState(f.roomId))))
            val rawBundle = requireNotNull(db1.rawMarmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(f.bundleId))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawBundle.ncryptsecInitPrivateKey))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawBundle.ncryptsecEncryptionPrivateKey))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawBundle.ncryptsecSignaturePrivateKey))
            val rawRetained = db1.rawMarmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(f.roomId).single()
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawRetained.senderDataSecret))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawRetained.encryptionSecret))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(rawRetained.exporterSecret))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(requireNotNull(db1.rawMarmotSenderRatchetDao().forChatRoomId(f.roomId)).record))
            assertTrue(DatabaseSecretCipher.isEncryptedBytes(requireNotNull(db1.rawMarmotConvergenceWindowDao().forChatRoomId(f.roomId)).record))
        } finally {
            db1.close()
        }

        // Confirm zero plaintext secrets exist anywhere in aux.db* bytes on disk.
        val diskText = dbFilesBytesAsLatin1(appDir)
        val diskBytes = dbFilesRawBytes(appDir)
        for (secret in f.allTextSecrets) {
            assertFalse(secret in diskText, "Plaintext text secret leaked to aux.db on disk")
        }
        for (secret in f.allBlobSecrets) {
            assertFalse(diskBytes.containsSubarray(secret), "Plaintext binary secret leaked to aux.db on disk")
        }

        val dekFile = File(appDir, DatabaseSecretKeyStore.FILE_NAME)
        assertTrue(dekFile.isFile, "aux-db-dek.enc must be persisted")
        if (Files.getFileStore(dekFile.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dekFile.toPath())))
        }

        // Re-lock and re-unlock with the same passphrase, then reopen and verify full decrypt.
        JvmKeyStore.lock()
        JvmKeyStore.unlock("strong-passphrase-1".toCharArray(), appDir)
        val db2 = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(db2, f)
        } finally {
            db2.close()
        }
    }

    @Test
    fun `R12 - legacy plaintext database migrates atomically on open, scrubs disk bytes, and rejects post-migration plaintext injection`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-migration")
        val f = SecretFixture()

        // 1. Create a pre-R12 legacy plaintext database (bypassing encryption wrappers via raw DAOs,
        //    and leaving no aux-db-dek.enc on disk).
        val legacyDb = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seedBaseEntities(legacyDb, f)
            legacyDb.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "legacy", description = null, mlsGroupState = f.mlsState),
            )
            legacyDb.rawMarmotKeyPackageBundleDao().upsert(
                MarmotKeyPackageBundle(
                    id = f.bundleId,
                    publicKey = f.user,
                    tlsEncodedMarmotKeyPackage = byteArrayOf(1, 2, 3),
                    ncryptsecInitPrivateKey = f.initKey,
                    ncryptsecEncryptionPrivateKey = f.encKey,
                    ncryptsecSignaturePrivateKey = f.sigKey,
                ),
            )
            legacyDb.rawMarmotRetainedEpochSecretDao().insert(
                MarmotRetainedEpochSecret(
                    chatRoomId = f.roomId,
                    epoch = 7L,
                    senderDataSecret = f.senderDataSecret,
                    encryptionSecret = f.encryptionSecret,
                    leafCount = 2,
                    exporterSecret = f.exporterSecret,
                ),
            )
            legacyDb.rawMarmotSenderRatchetDao().upsert(
                MarmotSenderRatchet(
                    chatRoomId = f.roomId,
                    epoch = 7L,
                    leafIndex = 0,
                    applicationGeneration = 3,
                    record = f.ratchetRecord,
                ),
            )
            legacyDb.rawMarmotConvergenceWindowDao().upsert(
                MarmotConvergenceWindow(chatRoomId = f.roomId, record = f.convergenceWindow),
            )
            legacyDb.rawDkgSessionDao().upsert(
                DkgSession(
                    id = "dkg-1",
                    chatRoomId = f.roomId,
                    coordinatorPublicKey = f.user,
                    userPublicKey = f.user,
                    threshold = 2,
                    participantCount = 3,
                    stage = DkgRitualStage.COMPLETE,
                    hostPublicKey = f.user,
                    round1Random = f.dkgRound1,
                    round2AuxRandom = f.dkgRound2,
                    thresholdPublicKey = "02" + "cc".repeat(32),
                    secretShare = f.dkgShare,
                    createdAt = Instant.fromEpochSeconds(1000),
                ),
            )
            legacyDb.rawKeyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = "dkg-1",
                    userPublicKey = f.user,
                    generation = 1,
                    secretShare = f.gen1Share,
                    publicShares = "02" + "aa".repeat(32),
                    state = ShareGenerationState.ACTIVE,
                ),
            )
            legacyDb.rawShareRefreshDao().upsert(
                ShareRefreshSession(
                    id = "refresh-1",
                    chatRoomId = f.roomId,
                    dkgSessionId = "dkg-1",
                    coordinatorPublicKey = f.user,
                    userPublicKey = f.user,
                    baseGeneration = 0,
                    recipientIds = "1,2",
                    round1Random = f.refreshRound1,
                    auxRandom = f.refreshAux,
                ),
            )
            legacyDb.rawShareRepairDao().upsert(
                ShareRepairSession(
                    id = "repair-1",
                    chatRoomId = f.roomId,
                    dkgSessionId = "dkg-1",
                    generation = 1,
                    targetId = 3,
                    targetPublicKey = f.peer,
                    targetHostPublicKey = "02" + "dd".repeat(32),
                    helperIds = "1,2",
                    userPublicKey = f.user,
                    sessionRandom = f.repairRandom,
                ),
            )
            legacyDb.rawInboxKeyDao().upsertCeremony(
                InboxKeyCeremony(
                    id = "inbox-ceremony-1",
                    chatRoomId = f.roomId,
                    generation = 1,
                    coordinatorPublicKey = f.user,
                    userPublicKey = f.user,
                    participantPublicKeys = f.user,
                    round1Random = f.inboxRound1,
                    round2AuxRandom = f.inboxRound2,
                ),
            )
            legacyDb.rawInboxKeyDao().upsertKey(
                InboxKey(
                    chatRoomId = f.roomId,
                    userPublicKey = f.user,
                    generation = 1,
                    publicKey = "aa".repeat(32),
                    secretKey = f.inboxSecret,
                    recoveryData = null,
                    ceremonyId = "inbox-ceremony-1",
                ),
            )
            legacyDb.rawFrostSigningSessionDao().upsert(
                FrostSigningSession(
                    id = "frost-1",
                    chatRoomId = f.roomId,
                    coordinatorPublicKey = f.user,
                    userPublicKey = f.user,
                    dkgSessionId = "dkg-1",
                    threshold = 2,
                    participantCount = 3,
                    signerId = 1,
                ),
            )
            legacyDb.rawFrostSigningSessionDao().upsert(
                FrostSigningItem(
                    sessionId = "frost-1",
                    userPublicKey = f.user,
                    itemIndex = 0,
                    unsignedEventJson = "{}",
                    eventId = "ee".repeat(32),
                    nonceRandom = f.frostNonce,
                ),
            )
            legacyDb.rawGroupDmDao().insertConversationKey(
                GroupConversationKey(
                    chatRoomId = f.roomId,
                    peer = f.peer,
                    conversationKey = f.groupConvKey,
                    roundId = "ff".repeat(32),
                ),
            )
            legacyDb.rawConfederationCeremonyDao().upsert(
                ConfederationCeremony(
                    id = "confed-1",
                    proposalId = "ab".repeat(32),
                    userPublicKey = f.user,
                    basisJson = "{}",
                    dealerSeeds = f.dealerSeeds,
                    recoveryNonces = f.recoveryNonces,
                ),
            )
            legacyDb.rawGovernanceProposalDao().upsert(
                GovernanceProposal(
                    id = "gov-1",
                    chatRoomId = f.roomId,
                    routingId = "66".repeat(32),
                    epoch = 3L,
                    frostSigningSessionId = "frost-1",
                    commitEventId = "77".repeat(32),
                    commitEventJson = "{}",
                    priorStateHex = f.govPriorState,
                    pendingStateHex = f.govPendingState,
                ),
            )
            legacyDb.rawMarmotPublishObligationDao().upsert(
                MarmotPublishObligation(
                    obligationId = "88".repeat(32),
                    bytes = f.obligationBytes,
                ),
            )
            legacyDb.rawMarmotCommitResultDao().upsert(
                MarmotCommitResult(
                    id = "99".repeat(32),
                    userPublicKey = f.user,
                    peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                    chatRoomId = f.roomId,
                    isOneMemberInitialGroupCreation = false,
                    commitBytes = byteArrayOf(1, 2, 3),
                    welcomeBytes = null,
                    groupInfoBytes = null,
                    preCommitExporterSecret = f.preCommitExporterSecret,
                ),
            )
        } finally {
            legacyDb.close()
        }

        // Control check: plaintext really IS sitting on disk before upgrade.
        assertTrue(f.mlsState in dbFilesBytesAsLatin1(appDir), "Control: legacy plaintext mlsGroupState should be on disk")
        assertTrue(f.dkgShare in dbFilesBytesAsLatin1(appDir), "Control: legacy plaintext secretShare should be on disk")
        assertTrue(f.govPriorState in dbFilesBytesAsLatin1(appDir), "Control: legacy plaintext GovernanceProposal should be on disk")
        assertTrue(dbFilesRawBytes(appDir).containsSubarray(f.ratchetRecord), "Control: legacy plaintext ratchet should be on disk")
        assertTrue(dbFilesRawBytes(appDir).containsSubarray(f.obligationBytes), "Control: legacy plaintext obligation should be on disk")
        assertTrue(dbFilesRawBytes(appDir).containsSubarray(f.preCommitExporterSecret), "Control: legacy plaintext preCommitExporterSecret should be on disk")
        assertFalse(File(appDir, DatabaseSecretKeyStore.FILE_NAME).exists())

        // 2. Open with persistent PlatformKeyStore: migration runs synchronously in onOpen().
        JvmKeyStore.unlock("migration-passphrase".toCharArray(), appDir)
        val upgraded = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(upgraded, f)
            val loadedDek = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, loadedDek.migrationState)
            loadedDek.dek.fill(0)
        } finally {
            upgraded.close()
        }

        // 3. Verify VACUUM + secure_delete scrubbed every legacy plaintext secret from aux.db*.
        val postMigrationText = dbFilesBytesAsLatin1(appDir)
        val postMigrationBytes = dbFilesRawBytes(appDir)
        for (secret in f.allTextSecrets) {
            assertFalse(secret in postMigrationText, "Legacy plaintext text secret remained on disk after migration")
        }
        for (secret in f.allBlobSecrets) {
            assertFalse(postMigrationBytes.containsSubarray(secret), "Legacy plaintext binary secret remained on disk after migration")
        }

        // 4. Post-migration offline plaintext injection attack: overwrite a column with raw plaintext
        //    directly via raw SQLite, then reopen. Because aux-db-dek.enc is sealed COMPLETE, onOpen()
        //    must NOT silently re-encrypt the attacker's plaintext, and reads must fail closed.
        val tamperedDb = openPersistent(appDir)
        try {
            tamperedDb.rawChatRoomDao().updateMlsGroupState(f.roomId, "deadbeef".repeat(16))
        } finally {
            tamperedDb.close()
        }

        val reopened = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretDecryptionException> {
                reopened.chatRoomDao().getMlsGroupState(f.roomId)
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `R12 - ciphertext tamper and cross-row or cross-column AAD transplant fail closed`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-tamper")
        JvmKeyStore.unlock("tamper-passphrase".toCharArray(), appDir)
        val f = SecretFixture()
        val db = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db, f)

            // 1. Cross-column transplant: copy authentic ciphertext from DkgSession.round1Random into secretShare.
            val rawDkg = requireNotNull(db.rawDkgSessionDao().getSessionById("dkg-1", f.user))
            assertNotEquals(rawDkg.round1Random, rawDkg.secretShare)
            db.rawDkgSessionDao().upsert(rawDkg.copy(secretShare = rawDkg.round1Random))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.dkgSessionDao().getSessionById("dkg-1", f.user)
            }

            // 2. Cross-row transplant: copy authentic ChatRoom.mlsGroupState ciphertext from room1 into room2.
            val rawState = requireNotNull(db.rawChatRoomDao().getMlsGroupState(f.roomId))
            val room2 = "33".repeat(32)
            db.rawChatRoomDao().upsert(
                ChatRoom(id = room2, userPublicKey = f.user, subject = "room2", description = null, mlsGroupState = rawState),
            )
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.chatRoomDao().getMlsGroupState(room2)
            }

            // 3. Bit flip inside binary BLOB ciphertext fails authentication.
            val rawRatchet = requireNotNull(db.rawMarmotSenderRatchetDao().forChatRoomId(f.roomId))
            val flipped = rawRatchet.record.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
            db.rawMarmotSenderRatchetDao().upsert(rawRatchet.copy(record = flipped))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.marmotSenderRatchetDao().forChatRoomId(f.roomId)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `R12 - wrong passphrase, locked keystore, corrupted or missing DEK fail closed without destroying state, and recovery works`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-key-lifecycle")
        val f = SecretFixture()

        // 0. EphemeralForInMemory must fail closed on a file-backed database.
        val ephemeralOnDisk = getRoomDatabase(
            builder = PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)),
            secretKeySource = DatabaseSecretKeySource.EphemeralForInMemory,
        )
        try {
            assertFailsWith<IllegalStateException> {
                ephemeralOnDisk.chatRoomDao().getChatRoomIdsWithMlsState()
            }
        } finally {
            ephemeralOnDisk.close()
        }
        // Clean out empty db file before persistent open.
        appDir.listFiles().orEmpty().filter { it.name.startsWith("aux.db") }.forEach { it.delete() }

        // 1. Seed encrypted persistent DB under correct passphrase.
        JvmKeyStore.unlock("correct-passphrase".toCharArray(), appDir)
        val db1 = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db1, f)
        } finally {
            db1.close()
        }
        val dekFile = File(appDir, DatabaseSecretKeyStore.FILE_NAME)
        val originalDekBytes = dekFile.readBytes()

        // 2. Locked JvmKeyStore fails closed immediately.
        JvmKeyStore.lock()
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }

        // 3. Wrong passphrase fails closed AND does NOT overwrite aux-db-dek.enc.
        JvmKeyStore.unlock("wrong-passphrase".toCharArray(), appDir)
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }
        assertContentEquals(originalDekBytes, dekFile.readBytes(), "Wrong passphrase must never overwrite aux-db-dek.enc")

        // 4. Re-unlocking with the correct passphrase recovers all encrypted secrets cleanly.
        JvmKeyStore.lock()
        JvmKeyStore.unlock("correct-passphrase".toCharArray(), appDir)
        val db2 = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(db2, f)
        } finally {
            db2.close()
        }

        // 5. Corrupted aux-db-dek.enc fails closed.
        val corrupted = originalDekBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        dekFile.writeBytes(corrupted)
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }

        // 6. Missing aux-db-dek.enc alongside an already-encrypted DB fails closed (never creates a bogus replacement key).
        dekFile.delete()
        val missingKeyDb = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                missingKeyDb.chatRoomDao().getMlsGroupState(f.roomId)
            }
            assertFalse(dekFile.exists(), "Missing DEK with encrypted rows must not generate a replacement aux-db-dek.enc")
        } finally {
            missingKeyDb.close()
        }

        // 7. Replaying a genuine authenticated PENDING key file after COMPLETE MUST fail closed
        //    whenever plaintext is injected (blocking PENDING-replay downgrade attacks).
        dekFile.writeBytes(originalDekBytes)
        val loaded = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
        try {
            // Inject a plaintext row into the already-encrypted DB, then replay an authenticated PENDING DEK.
            val injectDb = openPersistent(appDir)
            try {
                injectDb.rawChatRoomDao().upsert(
                    ChatRoom(id = "44".repeat(32), userPublicKey = f.user, subject = "injected", description = null, mlsGroupState = "55".repeat(32)),
                )
            } finally {
                injectDb.close()
            }
            DatabaseSecretKeyStore.write(
                dir = appDir.absolutePath.toPath(),
                dek = loaded.dek,
                migrationState = DatabaseSecretMigrationState.PENDING,
            )
            val replayedDb = openPersistent(appDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    replayedDb.chatRoomDao().getMlsGroupState("44".repeat(32))
                }
            } finally {
                replayedDb.close()
            }
            // Even if an attacker also wipes all encrypted rows and resets PRAGMA application_id = 0,
            // the recorded completion anchor still rejects the replayed PENDING file.
            BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
                conn.execSQL("DELETE FROM ChatRoom WHERE id != '${"44".repeat(32)}'")
                conn.execSQL("DELETE FROM MarmotKeyPackageBundle")
                conn.execSQL("DELETE FROM MarmotRetainedEpochSecret")
                conn.execSQL("DELETE FROM MarmotSenderRatchet")
                conn.execSQL("DELETE FROM MarmotConvergenceWindow")
                conn.execSQL("DELETE FROM DkgSession")
                conn.execSQL("DELETE FROM KeyShareGeneration")
                conn.execSQL("DELETE FROM ShareRefreshSession")
                conn.execSQL("DELETE FROM ShareRepairSession")
                conn.execSQL("DELETE FROM InboxKeyCeremony")
                conn.execSQL("DELETE FROM InboxKey")
                conn.execSQL("DELETE FROM FrostSigningItem")
                conn.execSQL("DELETE FROM GroupConversationKey")
                conn.execSQL("DELETE FROM ConfederationCeremony")
                conn.execSQL("DELETE FROM GovernanceProposal")
                conn.execSQL("DELETE FROM MarmotPublishObligation")
                conn.execSQL("DELETE FROM MarmotCommitResult")
                conn.execSQL("PRAGMA application_id = 0")
            }
            val replayedClearedDb = openPersistent(appDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    replayedClearedDb.chatRoomDao().getMlsGroupState("44".repeat(32))
                }
            } finally {
                replayedClearedDb.close()
            }
        } finally {
            loaded.dek.fill(0)
        }

        // 8. Destructive recovery flow: wipe aux.db* + deleteForRecovery allows a clean fresh start.
        DatabaseSecretKeyStore.deleteForRecovery(appDir.absolutePath.toPath())
        appDir.listFiles().orEmpty().filter { it.name.startsWith("aux.db") }.forEach { it.delete() }
        val freshDb = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(freshDb, f)
            assertAllSecretsDecryptCleanly(freshDb, f)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun `R12 - ShareRefreshDao confirmAndStore transaction encrypts KeyShareGeneration secretShare on disk`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-confirm-store")
        JvmKeyStore.unlock("confirm-store-passphrase".toCharArray(), appDir)
        val f = SecretFixture()
        val refreshedSecret = "aa77".repeat(16)
        val db = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db, f)
            val winner = db.shareRefreshDao().confirmAndStore(
                confirmation = ShareRefreshConfirmation(
                    dkgSessionId = "dkg-1",
                    userPublicKey = f.user,
                    baseGeneration = 1,
                    refreshSessionId = "refresh-1",
                    confirmedAt = Instant.fromEpochSeconds(2000),
                ),
                generation = KeyShareGeneration(
                    dkgSessionId = "dkg-1",
                    userPublicKey = f.user,
                    generation = 2,
                    secretShare = refreshedSecret,
                    publicShares = "02" + "bb".repeat(32),
                    state = ShareGenerationState.ACTIVE,
                ),
                members = emptyList(),
            )
            assertEquals("refresh-1", winner)
            val rawRow = requireNotNull(db.rawKeyShareDao().getGeneration("dkg-1", f.user, 2))
            assertTrue(DatabaseSecretCipher.isEncryptedText(requireNotNull(rawRow.secretShare)))
            assertEquals(refreshedSecret, db.keyShareDao().getGeneration("dkg-1", f.user, 2)?.secretShare)
        } finally {
            db.close()
        }
        assertFalse(refreshedSecret in dbFilesBytesAsLatin1(appDir), "confirmAndStore secretShare must not appear in plaintext on disk")
    }

    @Test
    fun `R12 - symlinked DEK file or temp file fails closed`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-symlink")
        val decoyDir = newDir("giza-r12-decoy")
        val decoyFile = File(decoyDir, "decoy.enc").apply { writeText("not-a-dek") }
        JvmKeyStore.unlock("symlink-passphrase".toCharArray(), appDir)

        // 1. Symlinked aux-db-dek.enc fails closed on open.
        val dekLink = File(appDir, DatabaseSecretKeyStore.FILE_NAME).toPath()
        Files.createSymbolicLink(dekLink, decoyFile.toPath())
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }
        Files.delete(dekLink)

        // 2. Symlinked aux-db-dek.enc.tmp fails closed on write.
        val tmpLink = File(appDir, "${DatabaseSecretKeyStore.FILE_NAME}.tmp").toPath()
        Files.createSymbolicLink(tmpLink, decoyFile.toPath())
        val db = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                db.chatRoomDao().getChatRoomIdsWithMlsState()
            }
        } finally {
            db.close()
        }
        Files.delete(tmpLink)
    }

    @Test
    fun `R12 - genuine interrupted PENDING migration resumes cleanly both pre-commit and post-commit`(): Unit = runBlocking {
        // Case A: Crash after persisting PENDING DEK but BEFORE SQLite COMMIT (all rows still plaintext).
        val preCommitDir = newDir("giza-r12-pending-precommit")
        val f = SecretFixture()
        val legacyDb = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(preCommitDir)))
        try {
            seedBaseEntities(legacyDb, f)
            legacyDb.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "precommit", description = null, mlsGroupState = f.mlsState),
            )
        } finally {
            legacyDb.close()
        }
        JvmKeyStore.unlock("pending-resume-passphrase".toCharArray(), preCommitDir)
        val dek = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 11).toByte() }
        DatabaseSecretKeyStore.write(
            dir = preCommitDir.absolutePath.toPath(),
            dek = dek,
            migrationState = DatabaseSecretMigrationState.PENDING,
        )
        val resumedPreCommit = openPersistent(preCommitDir)
        try {
            assertEquals(f.mlsState, resumedPreCommit.chatRoomDao().getMlsGroupState(f.roomId))
            assertTrue(DatabaseSecretCipher.isEncryptedText(requireNotNull(resumedPreCommit.rawChatRoomDao().getMlsGroupState(f.roomId))))
            val after = requireNotNull(DatabaseSecretKeyStore.loadExisting(preCommitDir.absolutePath.toPath()))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, after.migrationState)
            after.dek.fill(0)
        } finally {
            resumedPreCommit.close()
        }
        assertFalse(f.mlsState in dbFilesBytesAsLatin1(preCommitDir), "Pre-commit resumed migration must scrub disk plaintext")

        // Case B: Crash after SQLite COMMIT (all rows already encrypted, application_id still 0, DEK still PENDING).
        val postCommitDir = newDir("giza-r12-pending-postcommit")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("pending-resume-passphrase".toCharArray(), postCommitDir)
        val dekB = ByteArray(DatabaseSecretCipher.KEY_BYTES) { (it + 33).toByte() }
        val cipherB = DatabaseSecretCipher(dekB)
        val seedPostCommit = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(postCommitDir)))
        try {
            seedBaseEntities(seedPostCommit, f)
            seedPostCommit.rawChatRoomDao().upsert(
                ChatRoom(
                    id = f.roomId,
                    userPublicKey = f.user,
                    subject = "postcommit",
                    description = null,
                    mlsGroupState = cipherB.encryptText(f.mlsState, "ChatRoom", "mlsGroupState", f.roomId),
                ),
            )
        } finally {
            seedPostCommit.close()
            cipherB.destroy()
        }
        DatabaseSecretKeyStore.write(
            dir = postCommitDir.absolutePath.toPath(),
            dek = dekB,
            migrationState = DatabaseSecretMigrationState.PENDING,
        )
        val resumedPostCommit = openPersistent(postCommitDir)
        try {
            assertEquals(f.mlsState, resumedPostCommit.chatRoomDao().getMlsGroupState(f.roomId))
            val after = requireNotNull(DatabaseSecretKeyStore.loadExisting(postCommitDir.absolutePath.toPath()))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, after.migrationState)
            after.dek.fill(0)
        } finally {
            resumedPostCommit.close()
        }
    }

    @Test
    fun `R12 - truncated or future-version GIZAENC1 and giza-aead-v envelopes fail closed and never re-encrypt under a replacement DEK`(): Unit = runBlocking {
        // 1. Truncated GIZAENC1 BLOB without aux-db-dek.enc fails closed on missing-key open.
        val truncDir = newDir("giza-r12-trunc-blob")
        val f = SecretFixture()
        val seedTrunc = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(truncDir)))
        try {
            seedBaseEntities(seedTrunc, f)
            seedTrunc.rawMarmotPublishObligationDao().upsert(
                MarmotPublishObligation(
                    obligationId = "88".repeat(32),
                    bytes = DatabaseSecretCipher.BLOB_MAGIC + byteArrayOf(1, 2, 3), // truncated (< 49 bytes)
                ),
            )
        } finally {
            seedTrunc.close()
        }
        JvmKeyStore.unlock("corrupt-envelope-passphrase".toCharArray(), truncDir)
        val truncDb = openPersistent(truncDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                truncDb.marmotPublishObligationDao().getAll()
            }
            assertFalse(File(truncDir, DatabaseSecretKeyStore.FILE_NAME).exists(), "Must never mint a replacement DEK for truncated GIZAENC1")
        } finally {
            truncDb.close()
        }

        // 2. Version-flipped GIZAENC1\x02... BLOB without aux-db-dek.enc also fails closed.
        val verDir = newDir("giza-r12-ver-blob")
        val seedVer = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(verDir)))
        try {
            seedBaseEntities(seedVer, f)
            seedVer.rawMarmotPublishObligationDao().upsert(
                MarmotPublishObligation(
                    obligationId = "88".repeat(32),
                    bytes = DatabaseSecretCipher.BLOB_MAGIC + byteArrayOf(2) + ByteArray(64) { 0x55 },
                ),
            )
        } finally {
            seedVer.close()
        }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("corrupt-envelope-passphrase".toCharArray(), verDir)
        val verDb = openPersistent(verDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                verDb.marmotPublishObligationDao().getAll()
            }
            assertFalse(File(verDir, DatabaseSecretKeyStore.FILE_NAME).exists(), "Must never mint a replacement DEK for future-version GIZAENC1")
        } finally {
            verDb.close()
        }

        // 3. Future-version giza-aead-v2:... TEXT without aux-db-dek.enc also fails closed.
        val textDir = newDir("giza-r12-ver-text")
        val seedText = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(textDir)))
        try {
            seedBaseEntities(seedText, f)
            seedText.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "v2", description = null, mlsGroupState = "giza-aead-v2:AAAA"),
            )
        } finally {
            seedText.close()
        }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("corrupt-envelope-passphrase".toCharArray(), textDir)
        val textDb = openPersistent(textDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                textDb.chatRoomDao().getMlsGroupState(f.roomId)
            }
            assertFalse(File(textDir, DatabaseSecretKeyStore.FILE_NAME).exists(), "Must never mint a replacement DEK for future-version giza-aead-v*")
        } finally {
            textDb.close()
        }
    }

    @Test
    fun `R12 - deleted-last-secret legacy database scrubs residual free-page plaintext even when migrated count is zero`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-deleted-secret-scrub")
        val f = SecretFixture()
        val canary = "DELETED_LEGACY_MLS_SECRET_CANARY_9876543210_" + "ab".repeat(32)

        // Create schema + plaintext secret row via raw DAO, then delete the row with
        // secure_delete=OFF (simulating a pre-R12 install where the last secret was deleted
        // leaving plaintext bytes inside SQLite free pages).
        val schemaDb = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seedBaseEntities(schemaDb, f)
            schemaDb.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "gone", description = null, mlsGroupState = canary),
            )
        } finally {
            schemaDb.close()
        }
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("PRAGMA secure_delete = OFF")
            conn.execSQL("DELETE FROM ChatRoom WHERE id = '${f.roomId}'")
            conn.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        }

        // Control check: deleted plaintext canary is STILL sitting in SQLite free pages on disk.
        assertTrue(canary in dbFilesBytesAsLatin1(appDir), "Control: deleted pre-R12 secret should linger in free pages before upgrade")

        // Open under R12 PlatformKeyStore (migrated == 0 because 0 live secret rows remain).
        JvmKeyStore.unlock("deleted-scrub-passphrase".toCharArray(), appDir)
        val upgraded = openPersistent(appDir)
        try {
            assertTrue(upgraded.chatRoomDao().getChatRoomIdsWithMlsState().isEmpty())
        } finally {
            upgraded.close()
        }

        assertFalse(canary in dbFilesBytesAsLatin1(appDir), "R12 upgrade must VACUUM free-page plaintext even when migrated == 0")
    }

    @Test
    fun `R12 - busy WAL checkpoint fails closed without sealing COMPLETE and resumes cleanly once reader releases`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-busy-wal")
        val f = SecretFixture()
        val legacyDb = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seedBaseEntities(legacyDb, f)
            legacyDb.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "busy-wal", description = null, mlsGroupState = f.mlsState),
            )
        } finally {
            legacyDb.close()
        }

        // Hold an active read transaction on a second connection so PRAGMA wal_checkpoint(TRUNCATE)
        // cannot truncate the WAL and returns busy=1.
        val dbPath = File(appDir, "aux.db").absolutePath
        val blockingReader = BundledSQLiteDriver().open(dbPath)
        try {
            blockingReader.execSQL("PRAGMA journal_mode = WAL")
            blockingReader.execSQL("BEGIN")
            blockingReader.prepare("SELECT id FROM ChatRoom").use { stmt ->
                while (stmt.step()) {
                    // Keep read snapshot active to hold WAL read lock.
                }
            }

            JvmKeyStore.unlock("busy-wal-passphrase".toCharArray(), appDir)
            val blockedUpgrade = openPersistent(appDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    blockedUpgrade.chatRoomDao().getMlsGroupState(f.roomId)
                }
                // Migration MUST NOT seal COMPLETE while WAL truncation was busy!
                val dekAfterBlocked = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
                assertEquals(DatabaseSecretMigrationState.PENDING, dekAfterBlocked.migrationState)
                dekAfterBlocked.dek.fill(0)
            } finally {
                blockedUpgrade.close()
            }
        } finally {
            runCatching { blockingReader.execSQL("COMMIT") }
            blockingReader.close()
        }

        // Once the blocking reader releases, reopening resumes PENDING, truncates WAL, scrubs disk,
        // and seals COMPLETE.
        val recovered = openPersistent(appDir)
        try {
            assertEquals(f.mlsState, recovered.chatRoomDao().getMlsGroupState(f.roomId))
            val dekAfterRecovery = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
            assertEquals(DatabaseSecretMigrationState.COMPLETE_V2, dekAfterRecovery.migrationState)
            dekAfterRecovery.dek.fill(0)
        } finally {
            recovered.close()
        }
        assertFalse(f.mlsState in dbFilesBytesAsLatin1(appDir), "Plaintext must be scrubbed from WAL and DB once resumed")
    }

    @Test
    fun `R12 - JVM completion anchor survives a cold JVM process restart and fails closed on replay or tamper`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-cold-restart")
        val f = SecretFixture()
        val passphrase = "cold-restart-passphrase"

        // 1. Seed legacy plaintext DB, upgrade to encrypted COMPLETE, and capture a genuine PENDING DEK copy.
        val legacyDb = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seedBaseEntities(legacyDb, f)
            legacyDb.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "legacy", description = null, mlsGroupState = f.mlsState),
            )
        } finally {
            legacyDb.close()
        }
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val upgraded = openPersistent(appDir)
        try {
            assertEquals(f.mlsState, upgraded.chatRoomDao().getMlsGroupState(f.roomId))
        } finally {
            upgraded.close()
        }

        val anchorFile = File(appDir, JVM_MIGRATION_ANCHOR_FILE_NAME)
        assertTrue(anchorFile.isFile, "Persistent authenticated JVM migration anchor file must exist on disk")
        if (Files.getFileStore(anchorFile.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(anchorFile.toPath())))
        }
        val originalAnchorBytes = anchorFile.readBytes()

        // 2. Capture genuine PENDING DEK for the exact DEK, wipe all encrypted rows, reset
        //    PRAGMA application_id = 0, and inject attacker plaintext.
        val loaded = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
        try {
            DatabaseSecretKeyStore.write(
                dir = appDir.absolutePath.toPath(),
                dek = loaded.dek,
                migrationState = DatabaseSecretMigrationState.PENDING,
            )
        } finally {
            loaded.dek.fill(0)
        }
        val injectedRoomId = "55".repeat(32)
        val injectedPlaintext = "deadbeef".repeat(16)
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("DELETE FROM ChatRoom")
            conn.execSQL("PRAGMA application_id = 0")
        }
        val seedInjected = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seedInjected.rawChatRoomDao().upsert(
                ChatRoom(id = injectedRoomId, userPublicKey = f.user, subject = "injected", description = null, mlsGroupState = injectedPlaintext),
            )
        } finally {
            seedInjected.close()
        }

        // 3. Spawn a brand-new cold JVM process (zero shared memory with this process) to open
        //    the DB and verify the persistent anchor rejects PENDING replay and leaves plaintext unencrypted.
        val (exitCode, output) = runColdReplayProbe(appDir, passphrase, injectedRoomId)
        assertEquals(0, exitCode, "Cold JVM replay probe must observe DatabaseSecretKeyException (output=$output)")

        // Confirm the injected plaintext was NOT silently encrypted and aux-db-dek.enc remained PENDING.
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
            conn.prepare("SELECT mlsGroupState FROM ChatRoom WHERE id = ?").use { stmt ->
                stmt.bindText(1, injectedRoomId)
                assertTrue(stmt.step())
                assertEquals(injectedPlaintext, stmt.getText(0))
            }
        }

        // 4. Cold-process valid-old-snapshot anchor (omitting current DEK's anchor ID) still fails
        //    closed whenever PRAGMA application_id (or any encrypted row) remains intact.
        val oldSnapshotAnchorId = "0123456789abcdef0123456789abcdef"
        anchorFile.delete()
        recordMigrationCompleteAnchor(oldSnapshotAnchorId, appDir.absolutePath.toPath(), fr.acinq.phoenix.security.KeyStoreNames.KEY_NO_AUTH)
        val validOldSnapshotBytes = anchorFile.readBytes()
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("PRAGMA application_id = ${mobi.giza.compose.database.crypto.DatabaseSecretMigration.COMPLETE_APPLICATION_ID}")
        }
        val (oldSnapExit, oldSnapOut) = runColdReplayProbe(appDir, passphrase, injectedRoomId)
        assertEquals(0, oldSnapExit, "Valid old anchor snapshot with intact application_id must still fail closed (output=$oldSnapOut)")

        // 5. Cold-process deleted anchor still fails closed while PRAGMA application_id remains intact.
        anchorFile.delete()
        val (deletedAnchorExit, deletedAnchorOut) = runColdReplayProbe(appDir, passphrase, injectedRoomId)
        assertEquals(0, deletedAnchorExit, "Deleted anchor with intact application_id must still fail closed (output=$deletedAnchorOut)")

        // 6. Narrowed Desktop contract boundary: if an attacker with full appDir control simultaneously
        //    restores a valid old anchor snapshot (omitting current DEK), clears PRAGMA application_id = 0,
        //    wipes all encrypted rows, AND replays genuine PENDING, the state is indistinguishable from a
        //    legitimate pre-commit crash under file-backed JvmKeyStore (documenting why full-directory
        //    rollback resistance on Desktop requires a future OS keychain backend).
        anchorFile.writeBytes(validOldSnapshotBytes)
        BundledSQLiteDriver().open(File(appDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("PRAGMA application_id = 0")
        }
        val (fullRollbackExit, fullRollbackOut) = runColdReplayProbe(appDir, passphrase, injectedRoomId)
        assertEquals(
            2,
            fullRollbackExit,
            "Narrowed Desktop boundary: simultaneous anchor rollback + application_id reset + encrypted-row wipe clears file-backed guards (output=$fullRollbackOut)",
        )

        // 7. Restore original anchor bytes and verify tampering with aux-db-migration.anchor fails closed.
        val tamperedAnchor = originalAnchorBytes.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte()
        }
        anchorFile.writeBytes(tamperedAnchor)
        val tamperedDb = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                tamperedDb.chatRoomDao().getMlsGroupState(injectedRoomId)
            }
        } finally {
            tamperedDb.close()
        }

        // 8. Symlinking aux-db-migration.anchor fails closed.
        anchorFile.delete()
        val decoy = File(newDir("giza-r12-anchor-decoy"), "decoy.anchor").apply { writeBytes(originalAnchorBytes) }
        Files.createSymbolicLink(anchorFile.toPath(), decoy.toPath())
        val symlinkDb = openPersistent(appDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                symlinkDb.chatRoomDao().getMlsGroupState(injectedRoomId)
            }
        } finally {
            symlinkDb.close()
        }
    }

    private fun runColdReplayProbe(appDir: File, passphrase: String, roomId: String): Pair<Int, String> {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "mobi.giza.compose.security.JvmColdReplayProbe",
            appDir.absolutePath,
            passphrase,
            roomId,
        ).redirectErrorStream(true).start()
        val outputBuf = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().use { outputBuf.append(it.readText()) }
        }.apply { start() }
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(2_000)
            error("Cold JVM replay probe timed out after 30s (output=$outputBuf)")
        }
        reader.join(5_000)
        return process.exitValue() to outputBuf.toString()
    }

    @Test
    fun `R12 - JVM wrapping-key store keystore properties is durably persisted before DEK writes and rejects symlinks`(): Unit = runBlocking {
        // 1. Verify keystore.properties is durably replaced STRICTLY BEFORE aux-db-dek.enc on first open.
        val appDir = newDir("giza-r12-keystore-durable")
        val f = SecretFixture()
        JvmKeyStore.unlock("keystore-durable-passphrase".toCharArray(), appDir)

        val replacedFiles = mutableListOf<String>()
        jvmDurableReplacerOverrideForTest = object : DurableAtomicReplacer {
            override fun replaceDurably(
                dirPath: java.nio.file.Path,
                tmpPath: java.nio.file.Path,
                targetPath: java.nio.file.Path,
            ) {
                replacedFiles += targetPath.fileName.toString()
                PosixDurableAtomicReplacer.replaceDurably(dirPath, tmpPath, targetPath)
            }
        }
        try {
            val db = openPersistent(appDir)
            try {
                writeAllSecretsThroughPublicDaos(db, f)
            } finally {
                db.close()
            }
        } finally {
            jvmDurableReplacerOverrideForTest = null
        }

        val keystoreIdx = replacedFiles.indexOf(JVM_KEYSTORE_FILE_NAME)
        val dekIdx = replacedFiles.indexOf(DatabaseSecretKeyStore.FILE_NAME)
        assertTrue(keystoreIdx >= 0, "keystore.properties must be durably replaced via DurableAtomicReplacer")
        assertTrue(dekIdx > keystoreIdx, "keystore.properties must be durably persisted strictly BEFORE aux-db-dek.enc (order=$replacedFiles)")
        val storeFile = File(appDir, JVM_KEYSTORE_FILE_NAME)
        if (Files.getFileStore(storeFile.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(storeFile.toPath())))
        }

        // 2. If durable replacement of keystore.properties fails, fail closed BEFORE writing aux-db-dek.enc.
        val failDir = newDir("giza-r12-keystore-fail")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("keystore-durable-passphrase".toCharArray(), failDir)
        jvmDurableReplacerOverrideForTest = object : DurableAtomicReplacer {
            override fun replaceDurably(
                dirPath: java.nio.file.Path,
                tmpPath: java.nio.file.Path,
                targetPath: java.nio.file.Path,
            ) {
                if (targetPath.fileName.toString() == JVM_KEYSTORE_FILE_NAME) {
                    throw IOException("Simulated keystore.properties durable replace failure")
                }
                PosixDurableAtomicReplacer.replaceDurably(dirPath, tmpPath, targetPath)
            }
        }
        try {
            val db = openPersistent(failDir)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    db.chatRoomDao().getChatRoomIdsWithMlsState()
                }
            } finally {
                db.close()
            }
        } finally {
            jvmDurableReplacerOverrideForTest = null
        }
        assertFalse(
            File(failDir, DatabaseSecretKeyStore.FILE_NAME).exists(),
            "aux-db-dek.enc must never be written when keystore.properties durable persistence fails",
        )

        // 3. Symlinked keystore.properties.tmp fails closed before JvmKeyStore can overwrite decoy.
        val symDir = newDir("giza-r12-keystore-symlink")
        val decoy = File(newDir("giza-r12-keystore-decoy"), "decoy.properties").apply { writeText("decoy-keystore") }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("keystore-durable-passphrase".toCharArray(), symDir)
        val tmpLink = File(symDir, JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME).toPath()
        Files.createSymbolicLink(tmpLink, decoy.toPath())
        val symDb = openPersistent(symDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                symDb.chatRoomDao().getChatRoomIdsWithMlsState()
            }
        } finally {
            symDb.close()
        }
        assertEquals("decoy-keystore", decoy.readText(), "Symlinked keystore.properties.tmp must never overwrite decoy")
        Files.delete(tmpLink)
    }

    @Test
    fun `R12 - COMPLETE open independently repairs a missing JVM anchor even when application_id is already stamped`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-anchor-repair")
        val f = SecretFixture()
        JvmKeyStore.unlock("anchor-repair-passphrase".toCharArray(), appDir)
        val db1 = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db1, f)
        } finally {
            db1.close()
        }

        val anchorFile = File(appDir, JVM_MIGRATION_ANCHOR_FILE_NAME)
        assertTrue(anchorFile.isFile)
        assertTrue(anchorFile.delete())
        assertFalse(anchorFile.exists())

        // Reopening under COMPLETE (with PRAGMA application_id still stamped) must repair the missing anchor.
        val db2 = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(db2, f)
        } finally {
            db2.close()
        }
        assertTrue(anchorFile.isFile, "COMPLETE open must independently repair a missing JVM migration anchor")
        val loaded = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
        try {
            val anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
            assertTrue(
                isMigrationCompleteAnchored(anchorId, appDir.absolutePath.toPath(), fr.acinq.phoenix.security.KeyStoreNames.KEY_NO_AUTH),
            )
        } finally {
            loaded.dek.fill(0)
        }
    }

    @Test
    fun `R12 - DesktopKeyStoreBootstrap unlockDurably rejects pre-unlock planted symlinks and initializes salt and keys durably`(): Unit = runBlocking {
        // 1. Pre-unlock planted symlinks at keystore.properties, keystore.properties.tmp,
        //    keystore.properties.durable.tmp, and keystore.properties.lock MUST fail closed
        //    without clobbering decoy targets.
        for (linkName in listOf(
            JVM_KEYSTORE_FILE_NAME,
            JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME,
            JVM_KEYSTORE_DURABLE_TEMP_FILE_NAME,
            JVM_KEYSTORE_LOCK_FILE_NAME,
        )) {
            val dir = newDir("giza-r12-preunlock-$linkName")
            val decoy = File(newDir("giza-r12-preunlock-decoy"), "decoy.txt").apply { writeText("untouched-$linkName") }
            val link = File(dir, linkName).toPath()
            Files.createSymbolicLink(link, decoy.toPath())

            assertFailsWith<SecurityException>("Pre-unlock planted symlink at $linkName must be rejected") {
                DesktopKeyStoreBootstrap.unlockDurably("preunlock-passphrase".toCharArray(), dir)
            }
            assertEquals("untouched-$linkName", decoy.readText(), "Planted symlink at $linkName must never clobber decoy")
        }

        // 2. Partial/blank wrapped-key entries MUST fail closed rather than overwriting existing data.
        val partialDir = newDir("giza-r12-bootstrap-partial")
        val partialFile = File(partialDir, JVM_KEYSTORE_FILE_NAME)
        val partialContent = "version=1\nsalt=AAAAAAAAAAAAAAAAAAAAAA==\nkey.${KeyStoreNames.KEY_NO_AUTH}.iv=AAAAAAAAAAAAAAAAAAAAAA==\n"
        partialFile.writeText(partialContent)
        assertFailsWith<DatabaseSecretKeyException>("Partial wrapped-key entry must fail closed") {
            DesktopKeyStoreBootstrap.unlockDurably("bootstrap-passphrase".toCharArray(), partialDir)
        }
        assertEquals(partialContent, partialFile.readText(), "Partial keystore.properties must be preserved untouched")

        // 3. Clean first-use unlockDurably writes salt + KEY_NO_AUTH + KEY_FOR_PINCODE_V1 via
        //    writeDatabaseKeyFileDurably (never creating upstream keystore.properties.tmp), and
        //    both keys work immediately through JvmKeyStore without any further upstream writes.
        val freshDir = newDir("giza-r12-bootstrap-fresh")
        val replaced = mutableListOf<String>()
        jvmDurableReplacerOverrideForTest = object : DurableAtomicReplacer {
            override fun replaceDurably(
                dirPath: java.nio.file.Path,
                tmpPath: java.nio.file.Path,
                targetPath: java.nio.file.Path,
            ) {
                replaced += targetPath.fileName.toString()
                PosixDurableAtomicReplacer.replaceDurably(dirPath, tmpPath, targetPath)
            }
        }
        try {
            DesktopKeyStoreBootstrap.unlockDurably("bootstrap-passphrase".toCharArray(), freshDir)
        } finally {
            jvmDurableReplacerOverrideForTest = null
        }

        assertEquals(listOf(JVM_KEYSTORE_FILE_NAME), replaced)
        assertFalse(File(freshDir, JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME).exists())
        val storeFile = File(freshDir, JVM_KEYSTORE_FILE_NAME)
        assertTrue(storeFile.isFile)
        val lockFile = File(freshDir, JVM_KEYSTORE_LOCK_FILE_NAME)
        assertTrue(lockFile.isFile)
        if (Files.getFileStore(storeFile.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(storeFile.toPath())))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile.toPath())))
        }
        val beforeEncryptBytes = storeFile.readBytes()
        for (keyName in listOf(KeyStoreNames.KEY_NO_AUTH, KeyStoreNames.KEY_FOR_PINCODE_V1)) {
            val msg = "secret-for-$keyName".encodeToByteArray()
            val (iv, ct) = keyStoreEncryption(keyName, msg)
            assertContentEquals(msg, keyStoreDecryption(keyName, iv, ct))
        }
        // Because both keys were pre-created durably, upstream JvmKeyStore never rewrote keystore.properties.
        assertContentEquals(beforeEncryptBytes, storeFile.readBytes())
    }

    @Test
    fun `R12 - cold COMPLETE open fails closed when JVM keystore properties or its temp path is a symlink`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-cold-keystore-symlink")
        val f = SecretFixture()
        DesktopKeyStoreBootstrap.unlockDurably("cold-ks-passphrase".toCharArray(), appDir)
        val db1 = openPersistent(appDir)
        try {
            writeAllSecretsThroughPublicDaos(db1, f)
        } finally {
            db1.close()
        }

        // Move real keystore.properties elsewhere and replace it with a symlink pointing to it.
        val realStore = File(appDir, JVM_KEYSTORE_FILE_NAME)
        val movedStore = File(newDir("giza-r12-moved-ks"), JVM_KEYSTORE_FILE_NAME)
        Files.move(realStore.toPath(), movedStore.toPath())
        Files.createSymbolicLink(realStore.toPath(), movedStore.toPath())

        // Even though the symlink points to a valid keystore.properties and aux-db-dek.enc is
        // COMPLETE, loadExisting() MUST fail closed on startup before calling keyStoreDecryption.
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }

        // Restore real keystore.properties, then plant symlinks at keystore.properties.tmp and keystore.properties.lock.
        Files.delete(realStore.toPath())
        Files.move(movedStore.toPath(), realStore.toPath())
        val tmpLink = File(appDir, JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME).toPath()
        Files.createSymbolicLink(tmpLink, movedStore.toPath())
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }
        Files.delete(tmpLink)

        val lockPath = File(appDir, JVM_KEYSTORE_LOCK_FILE_NAME).toPath()
        Files.deleteIfExists(lockPath)
        Files.createSymbolicLink(lockPath, movedStore.toPath())
        assertFailsWith<DatabaseSecretKeyException> {
            openPersistent(appDir)
        }
        Files.delete(lockPath)

        // With symlinks removed, cold open succeeds cleanly.
        val db2 = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(db2, f)
        } finally {
            db2.close()
        }
    }

    @Test
    fun `R12 - concurrent KEY_FOR_PINCODE_V1 creation during ensurePlatformKeyStorePersisted is serialized without losing updates`(): Unit = runBlocking {
        val appDir = newDir("giza-r12-concurrent-ks")
        val dirPath = appDir.absolutePath.toPath()
        // Unlock via raw JvmKeyStore so KEY_FOR_PINCODE_V1 does not exist yet on disk.
        JvmKeyStore.unlock("concurrent-ks-passphrase".toCharArray(), appDir)

        val insideSnapshot = CountDownLatch(1)
        val concurrentDone = CountDownLatch(1)
        val concurrentCiphertext = AtomicReference<Pair<ByteArray, ByteArray>>()
        val concurrentError = AtomicReference<Throwable?>()
        val concurrentPayload = "pincode-secret-must-not-be-lost".encodeToByteArray()

        val writerThread = Thread {
            try {
                // Wait until ensurePlatformKeyStorePersisted has already snapshotted keystore.properties
                // and is about to run writeDatabaseKeyFileDurably.
                assertTrue(insideSnapshot.await(10, TimeUnit.SECONDS))
                // Because ensurePlatformKeyStorePersisted holds synchronized(JvmKeyStore), this call
                // must block until the durable replace finishes, then write KEY_FOR_PINCODE_V1 safely.
                concurrentCiphertext.set(keyStoreEncryption(KeyStoreNames.KEY_FOR_PINCODE_V1, concurrentPayload))
            } catch (t: Throwable) {
                concurrentError.set(t)
            } finally {
                concurrentDone.countDown()
            }
        }
        writerThread.start()

        onBeforeKeystoreDurableReplaceForTest = {
            insideSnapshot.countDown()
            // Briefly yield while still holding JvmKeyStore's monitor so writerThread actually
            // contends on synchronized(JvmKeyStore) before writeDatabaseKeyFileDurably completes.
            Thread.sleep(150)
        }
        try {
            ensurePlatformKeyStorePersisted(KeyStoreNames.KEY_NO_AUTH, dirPath)
        } finally {
            onBeforeKeystoreDurableReplaceForTest = null
        }

        assertTrue(concurrentDone.await(10, TimeUnit.SECONDS), "Concurrent KEY_FOR_PINCODE_V1 thread did not finish")
        val err = concurrentError.get()
        if (err != null) throw AssertionError("Concurrent KEY_FOR_PINCODE_V1 thread failed", err)

        val (pinIv, pinCt) = requireNotNull(concurrentCiphertext.get())
        // Re-lock and re-unlock from disk to prove KEY_FOR_PINCODE_V1 survived in keystore.properties!
        JvmKeyStore.lock()
        JvmKeyStore.unlock("concurrent-ks-passphrase".toCharArray(), appDir)
        assertContentEquals(
            concurrentPayload,
            keyStoreDecryption(KeyStoreNames.KEY_FOR_PINCODE_V1, pinIv, pinCt),
            "KEY_FOR_PINCODE_V1 update must survive concurrent ensurePlatformKeyStorePersisted",
        )
    }

    @Test
    fun `R12 - SQLite CAST storage-class tampering fails closed and never bypasses encrypted envelope detection`(): Unit = runBlocking {
        // 1. CAST(encrypted_text AS BLOB) on a TEXT secret column must still be detected as encrypted-like
        //    when aux-db-dek.enc is missing (refusing to mint a replacement DEK).
        val textCastDir = newDir("giza-r12-cast-text-as-blob")
        val f = SecretFixture()
        JvmKeyStore.unlock("cast-test-passphrase".toCharArray(), textCastDir)
        val db1 = openPersistent(textCastDir)
        try {
            writeAllSecretsThroughPublicDaos(db1, f)
        } finally {
            db1.close()
        }
        File(textCastDir, DatabaseSecretKeyStore.FILE_NAME).delete()
        BundledSQLiteDriver().open(File(textCastDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("PRAGMA application_id = 0")
            conn.execSQL("DELETE FROM MarmotKeyPackageBundle")
            conn.execSQL("DELETE FROM MarmotRetainedEpochSecret")
            conn.execSQL("DELETE FROM MarmotSenderRatchet")
            conn.execSQL("DELETE FROM MarmotConvergenceWindow")
            conn.execSQL("DELETE FROM DkgSession")
            conn.execSQL("DELETE FROM KeyShareGeneration")
            conn.execSQL("DELETE FROM ShareRefreshSession")
            conn.execSQL("DELETE FROM ShareRepairSession")
            conn.execSQL("DELETE FROM InboxKeyCeremony")
            conn.execSQL("DELETE FROM InboxKey")
            conn.execSQL("DELETE FROM FrostSigningItem")
            conn.execSQL("DELETE FROM GroupConversationKey")
            conn.execSQL("DELETE FROM ConfederationCeremony")
            conn.execSQL("DELETE FROM GovernanceProposal")
            conn.execSQL("DELETE FROM MarmotPublishObligation")
            conn.execSQL("DELETE FROM MarmotCommitResult")
            conn.execSQL("UPDATE ChatRoom SET mlsGroupState = CAST(mlsGroupState AS BLOB) WHERE id = '${f.roomId}'")
        }
        val missingAfterTextCast = openPersistent(textCastDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                missingAfterTextCast.chatRoomDao().getMlsGroupState(f.roomId)
            }
            assertFalse(
                File(textCastDir, DatabaseSecretKeyStore.FILE_NAME).exists(),
                "CAST(encrypted_text AS BLOB) must never allow minting a replacement DEK",
            )
        } finally {
            missingAfterTextCast.close()
        }

        // 2. CAST(encrypted_blob AS TEXT) on a BLOB secret column must also fail closed on missing-key open.
        val blobCastDir = newDir("giza-r12-cast-blob-as-text")
        JvmKeyStore.lock()
        JvmKeyStore.unlock("cast-test-passphrase".toCharArray(), blobCastDir)
        val db2 = openPersistent(blobCastDir)
        try {
            seedBaseEntities(db2, f)
            db2.marmotPublishObligationDao().upsert(
                MarmotPublishObligation(obligationId = "88".repeat(32), bytes = f.obligationBytes),
            )
        } finally {
            db2.close()
        }
        File(blobCastDir, DatabaseSecretKeyStore.FILE_NAME).delete()
        BundledSQLiteDriver().open(File(blobCastDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("PRAGMA application_id = 0")
            conn.execSQL("UPDATE MarmotPublishObligation SET bytes = CAST(bytes AS TEXT) WHERE obligationId = '${"88".repeat(32)}'")
        }
        val missingAfterBlobCast = openPersistent(blobCastDir)
        try {
            assertFailsWith<DatabaseSecretKeyException> {
                missingAfterBlobCast.marmotPublishObligationDao().getAll()
            }
            assertFalse(
                File(blobCastDir, DatabaseSecretKeyStore.FILE_NAME).exists(),
                "CAST(encrypted_blob AS TEXT) must never allow minting a replacement DEK",
            )
        } finally {
            missingAfterBlobCast.close()
        }

        // 3. Under a fresh PENDING DEK, a non-TEXT storage class (BLOB) in a TEXT secret column aborts migration.
        val pendingCastDir = newDir("giza-r12-pending-cast")
        val seedPending = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(pendingCastDir)))
        try {
            seedBaseEntities(seedPending, f)
            seedPending.rawChatRoomDao().upsert(
                ChatRoom(id = f.roomId, userPublicKey = f.user, subject = "blob-in-text", description = null, mlsGroupState = f.mlsState),
            )
        } finally {
            seedPending.close()
        }
        BundledSQLiteDriver().open(File(pendingCastDir, "aux.db").absolutePath).use { conn ->
            conn.execSQL("UPDATE ChatRoom SET mlsGroupState = CAST(mlsGroupState AS BLOB) WHERE id = '${f.roomId}'")
        }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("cast-test-passphrase".toCharArray(), pendingCastDir)
        val pendingCastDb = openPersistent(pendingCastDir)
        try {
            assertFailsWith<DatabaseSecretDecryptionException> {
                pendingCastDb.chatRoomDao().getMlsGroupState(f.roomId)
            }
        } finally {
            pendingCastDb.close()
        }
    }

    @Test
    fun `R12 - Windows durable replacer uses MOVEFILE_REPLACE_EXISTING and MOVEFILE_WRITE_THROUGH and fails closed without non-atomic fallback`(): Unit = runBlocking {
        assertEquals(
            WinBase.MOVEFILE_REPLACE_EXISTING or WinBase.MOVEFILE_WRITE_THROUGH,
            WINDOWS_DURABLE_REPLACE_FLAGS,
        )
        assertEquals(0, WINDOWS_DURABLE_REPLACE_FLAGS and WinBase.MOVEFILE_COPY_ALLOWED)

        val dir = newDir("giza-r12-win-durable")
        val dirPath = dir.absolutePath.toPath()
        val captured = mutableListOf<Triple<String, String, Int>>()

        // 1. Success path invokes MoveFileExW with exact MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH flags.
        val successReplacer = WindowsDurableAtomicReplacer(
            moveFileEx = { src, dst, flags ->
                captured += Triple(src, dst, flags)
                Files.move(
                    File(src).toPath(),
                    File(dst).toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                true
            },
            getLastError = { 0 },
        )
        jvmDurableReplacerOverrideForTest = successReplacer
        try {
            writeDatabaseKeyFileDurably(
                dir = dirPath,
                fileName = DatabaseSecretKeyStore.FILE_NAME,
                temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                bytes = byteArrayOf(1, 2, 3, 4),
            )
        } finally {
            jvmDurableReplacerOverrideForTest = null
        }
        assertEquals(1, captured.size)
        assertEquals(WINDOWS_DURABLE_REPLACE_FLAGS, captured.single().third)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), File(dir, DatabaseSecretKeyStore.FILE_NAME).readBytes())

        // 2. Failure path (MoveFileExW returns false) MUST fail closed with IOException, clean up .tmp,
        //    and NEVER overwrite the existing target file.
        val failingReplacer = WindowsDurableAtomicReplacer(
            moveFileEx = { _, _, _ -> false },
            getLastError = { 5 }, // ERROR_ACCESS_DENIED
        )
        jvmDurableReplacerOverrideForTest = failingReplacer
        try {
            assertFailsWith<IOException> {
                writeDatabaseKeyFileDurably(
                    dir = dirPath,
                    fileName = DatabaseSecretKeyStore.FILE_NAME,
                    temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                    bytes = byteArrayOf(9, 9, 9, 9),
                )
            }
        } finally {
            jvmDurableReplacerOverrideForTest = null
        }
        assertFalse(File(dir, DatabaseSecretKeyStore.TEMP_FILE_NAME).exists(), "Failed durable replace must remove .tmp file")
        assertContentEquals(
            byteArrayOf(1, 2, 3, 4),
            File(dir, DatabaseSecretKeyStore.FILE_NAME).readBytes(),
            "Failed durable replace must preserve prior target file intact",
        )
    }

    @Test
    fun `R12 - concurrent desktop processes serialize keystore bootstrap via OS file lock without split-brain keys`(): Unit = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val passphrase = "two-process-bootstrap-passphrase"

        fun spawnProbe(
            appDir: File,
            readyFile: File,
            goFile: File,
            outputFile: File,
            role: String,
        ): Process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "mobi.giza.compose.security.JvmConcurrentBootstrapProbe",
            appDir.absolutePath,
            passphrase,
            readyFile.absolutePath,
            goFile.absolutePath,
            outputFile.absolutePath,
            role,
        ).redirectErrorStream(true).start()

        fun waitForFile(file: File, label: String, process: Process) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (!file.exists()) {
                if (!process.isAlive) {
                    val out = process.inputStream.bufferedReader().readText()
                    throw AssertionError("Probe $label exited early (code=${process.exitValue()}): $out")
                }
                if (System.nanoTime() > deadline) {
                    process.destroyForcibly()
                    throw AssertionError("Timed out waiting for probe $label barrier file $file")
                }
                Thread.sleep(25)
            }
        }

        fun awaitSuccess(process: Process, label: String) {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw AssertionError("Probe $label timed out after 30s")
            }
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.exitValue(), "Probe $label failed (exit=${process.exitValue()}): $output")
        }

        fun loadProps(file: File): Properties = Properties().apply {
            ByteArrayInputStream(file.readBytes()).use { load(it) }
        }

        // 1. Barrier-synchronized two-process race against a fresh appDir.
        val raceDir = newDir("giza-r12-two-proc-race")
        val coordDir = newDir("giza-r12-two-proc-coord")
        val readyA = File(coordDir, "ready-a")
        val readyB = File(coordDir, "ready-b")
        val goFile = File(coordDir, "go")
        val outA = File(coordDir, "out-a.properties")
        val outB = File(coordDir, "out-b.properties")

        val procA = spawnProbe(raceDir, readyA, goFile, outA, "proc-a")
        val procB = spawnProbe(raceDir, readyB, goFile, outB, "proc-b")
        try {
            waitForFile(readyA, "proc-a", procA)
            waitForFile(readyB, "proc-b", procB)
            // Release both JVMs simultaneously so both race into DesktopKeyStoreBootstrap.unlockDurably.
            goFile.writeText("go")

            awaitSuccess(procA, "proc-a")
            awaitSuccess(procB, "proc-b")
        } finally {
            if (procA.isAlive) procA.destroyForcibly()
            if (procB.isAlive) procB.destroyForcibly()
        }

        val propsA = loadProps(outA)
        val propsB = loadProps(outB)
        val diskStore = File(raceDir, JVM_KEYSTORE_FILE_NAME)
        assertTrue(diskStore.isFile, "keystore.properties must exist after concurrent bootstrap")
        val diskProps = loadProps(diskStore)

        for (key in listOf(
            "salt",
            "key.${KeyStoreNames.KEY_NO_AUTH}.iv",
            "key.${KeyStoreNames.KEY_NO_AUTH}.wrapped",
            "key.${KeyStoreNames.KEY_FOR_PINCODE_V1}.iv",
            "key.${KeyStoreNames.KEY_FOR_PINCODE_V1}.wrapped",
        )) {
            val expected = requireNotNull(diskProps.getProperty(key)) { "Missing $key in disk keystore.properties" }
            assertEquals(expected, propsA.getProperty(key), "Process A diverged on $key")
            assertEquals(expected, propsB.getProperty(key), "Process B diverged on $key")
        }

        // Unlock in parent JVM and prove BOTH processes' ciphertexts (for BOTH keys) decrypt cleanly.
        DesktopKeyStoreBootstrap.unlockDurably(passphrase.toCharArray(), raceDir)
        for ((role, props) in listOf("proc-a" to propsA, "proc-b" to propsB)) {
            for (keyName in listOf(KeyStoreNames.KEY_NO_AUTH, KeyStoreNames.KEY_FOR_PINCODE_V1)) {
                val iv = Base64.getDecoder().decode(props.getProperty("ct.$keyName.iv"))
                val ct = Base64.getDecoder().decode(props.getProperty("ct.$keyName.data"))
                val decrypted = keyStoreDecryption(keyName, iv, ct).decodeToString()
                assertEquals("probe-$role-$keyName", decrypted, "Split-brain mismatch for $role / $keyName")
            }
        }
        val strayTemps = raceDir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
        assertTrue(strayTemps.isEmpty(), "Expected no leftover temp files after concurrent bootstrap, found: $strayTemps")

        // 2. Deterministic OS lock-hold proof: hold keystore.properties.lock from parent, launch
        //    Child C, confirm Child C stays blocked with keystore.properties absent, then write
        //    valid keystore.properties and release the lock so Child C re-reads without overwriting.
        val lockHoldDir = newDir("giza-r12-os-lock-hold")
        val lockPath = File(lockHoldDir, JVM_KEYSTORE_LOCK_FILE_NAME).toPath()
        val readyC = File(coordDir, "ready-c")
        val goC = File(coordDir, "go-c")
        val outC = File(coordDir, "out-c.properties")
        val canonicalStoreBytes = diskStore.readBytes()

        var procC: Process? = null
        try {
            FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { lockChannel ->
                lockChannel.lock().use {
                    val spawned = spawnProbe(lockHoldDir, readyC, goC, outC, "proc-c")
                    procC = spawned
                    waitForFile(readyC, "proc-c", spawned)
                    goC.writeText("go")
                    // Give Child C ample time to reach channel.lock() and confirm it stays blocked.
                    Thread.sleep(400)
                    assertTrue(spawned.isAlive, "Child C must block while parent holds keystore.properties.lock")
                    assertFalse(
                        File(lockHoldDir, JVM_KEYSTORE_FILE_NAME).exists(),
                        "Child C must not create keystore.properties before acquiring keystore.properties.lock",
                    )
                    // Simulate Process A finishing bootstrap before releasing the OS lock.
                    File(lockHoldDir, JVM_KEYSTORE_FILE_NAME).writeBytes(canonicalStoreBytes)
                }
            }

            awaitSuccess(requireNotNull(procC), "proc-c")
        } finally {
            procC?.let { if (it.isAlive) it.destroyForcibly() }
        }

        // Child C must have re-read keystore.properties after acquiring the lock and preserved it verbatim.
        assertContentEquals(
            canonicalStoreBytes,
            File(lockHoldDir, JVM_KEYSTORE_FILE_NAME).readBytes(),
            "Child C must re-read keystore.properties after acquiring OS lock without overwriting it",
        )
        val propsC = loadProps(outC)
        for (keyName in listOf(KeyStoreNames.KEY_NO_AUTH, KeyStoreNames.KEY_FOR_PINCODE_V1)) {
            val iv = Base64.getDecoder().decode(propsC.getProperty("ct.$keyName.iv"))
            val ct = Base64.getDecoder().decode(propsC.getProperty("ct.$keyName.data"))
            assertEquals("probe-proc-c-$keyName", keyStoreDecryption(keyName, iv, ct).decodeToString())
        }
    }

    @Test
    fun `R12 - concurrent desktop processes preconstructing fresh database holders adopt a single DEK and decrypt each others rows`(): Unit = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val passphrase = "two-process-fresh-db-passphrase"

        fun spawnDbProbe(
            appDir: File,
            readyFile: File,
            goFile: File,
            outputFile: File,
            roomId: String,
            secretHex: String,
        ): Process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "mobi.giza.compose.security.JvmConcurrentFreshDbProbe",
            appDir.absolutePath,
            passphrase,
            readyFile.absolutePath,
            goFile.absolutePath,
            outputFile.absolutePath,
            roomId,
            secretHex,
        ).redirectErrorStream(true).start()

        fun waitForFile(file: File, label: String, process: Process) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (!file.exists()) {
                if (!process.isAlive) {
                    val out = process.inputStream.bufferedReader().readText()
                    throw AssertionError("Fresh-DB probe $label exited early (code=${process.exitValue()}): $out")
                }
                if (System.nanoTime() > deadline) {
                    process.destroyForcibly()
                    throw AssertionError("Timed out waiting for fresh-DB probe $label barrier file $file")
                }
                Thread.sleep(25)
            }
        }

        fun awaitSuccess(process: Process, label: String) {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw AssertionError("Fresh-DB probe $label timed out after 30s")
            }
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.exitValue(), "Fresh-DB probe $label failed (exit=${process.exitValue()}): $output")
        }

        fun loadProps(file: File): Properties = Properties().apply {
            ByteArrayInputStream(file.readBytes()).use { load(it) }
        }

        // 1. Two processes both pre-construct GizaDatabase BEFORE aux-db-dek.enc exists (so both
        //    start with cipher == null), then simultaneously open & write distinct encrypted rows.
        val raceDir = newDir("giza-r12-two-proc-fresh-db")
        val coordDir = newDir("giza-r12-two-proc-fresh-db-coord")
        val readyA = File(coordDir, "ready-a")
        val readyB = File(coordDir, "ready-b")
        val goFile = File(coordDir, "go")
        val outA = File(coordDir, "out-a.properties")
        val outB = File(coordDir, "out-b.properties")
        val secretHexA = "aa".repeat(48)
        val secretHexB = "bb".repeat(48)

        val procA = spawnDbProbe(raceDir, readyA, goFile, outA, "room-proc-a", secretHexA)
        val procB = spawnDbProbe(raceDir, readyB, goFile, outB, "room-proc-b", secretHexB)
        try {
            waitForFile(readyA, "proc-a", procA)
            waitForFile(readyB, "proc-b", procB)
            // Confirm aux-db-dek.enc does NOT exist yet while both holders are already constructed.
            assertFalse(File(raceDir, DatabaseSecretKeyStore.FILE_NAME).exists())
            goFile.writeText("go")

            awaitSuccess(procA, "proc-a")
            awaitSuccess(procB, "proc-b")
        } finally {
            if (procA.isAlive) procA.destroyForcibly()
            if (procB.isAlive) procB.destroyForcibly()
        }

        val dekFile = File(raceDir, DatabaseSecretKeyStore.FILE_NAME)
        assertTrue(dekFile.isFile, "aux-db-dek.enc must exist after concurrent fresh DB initialization")
        val diskDekB64 = Base64.getEncoder().encodeToString(dekFile.readBytes())
        val propsA = loadProps(outA)
        val propsB = loadProps(outB)
        assertEquals(diskDekB64, propsA.getProperty("dek.b64"), "Process A saw a different aux-db-dek.enc")
        assertEquals(diskDekB64, propsB.getProperty("dek.b64"), "Process B saw a different aux-db-dek.enc")
        val strayTemps = raceDir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
        assertTrue(strayTemps.isEmpty(), "Expected no leftover temp files after concurrent fresh DB init, found: $strayTemps")

        // Open in parent JVM and verify BOTH processes' rows decrypt cleanly under the single DEK.
        DesktopKeyStoreBootstrap.unlockDurably(passphrase.toCharArray(), raceDir)
        val verifyDb = openPersistent(raceDir)
        try {
            assertEquals(secretHexA, verifyDb.chatRoomDao().getMlsGroupState("room-proc-a"))
            assertEquals(secretHexB, verifyDb.chatRoomDao().getMlsGroupState("room-proc-b"))
            val rawA = requireNotNull(verifyDb.rawChatRoomDao().getMlsGroupState("room-proc-a"))
            val rawB = requireNotNull(verifyDb.rawChatRoomDao().getMlsGroupState("room-proc-b"))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawA) && !rawA.contains(secretHexA))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawB) && !rawB.contains(secretHexB))
        } finally {
            verifyDb.close()
        }

        // 2. Deterministic OS lock-hold proof specifically for pre-constructed holder -> DEK adoption:
        //    Child C unlocks keystore and constructs GizaDatabase (cipher == null), signals readyC,
        //    parent then holds keystore.properties.lock and releases goC, confirms Child C stays
        //    blocked with aux-db-dek.enc absent, installs the winning DEK + anchor, and releases the
        //    lock so Child C adopts the winning DEK verbatim and writes a row decryptable by parent.
        val adoptDir = newDir("giza-r12-fresh-db-adopt")
        File(adoptDir, JVM_KEYSTORE_FILE_NAME).writeBytes(File(raceDir, JVM_KEYSTORE_FILE_NAME).readBytes())
        val readyC = File(coordDir, "ready-c")
        val goC = File(coordDir, "go-c")
        val outC = File(coordDir, "out-c.properties")
        val secretHexC = "cc".repeat(48)
        val winningDekBytes = dekFile.readBytes()

        var procC: Process? = null
        try {
            val spawned = spawnDbProbe(adoptDir, readyC, goC, outC, "room-proc-c", secretHexC)
            procC = spawned
            // Wait until Child C has already finished unlockDurably and constructed GizaDatabase (cipher == null).
            waitForFile(readyC, "proc-c", spawned)
            assertFalse(File(adoptDir, DatabaseSecretKeyStore.FILE_NAME).exists())

            val adoptLockPath = File(adoptDir, JVM_KEYSTORE_LOCK_FILE_NAME).toPath()
            FileChannel.open(
                adoptLockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { lockChannel ->
                lockChannel.lock().use {
                    goC.writeText("go")
                    Thread.sleep(400)
                    assertTrue(spawned.isAlive, "Child C must block in initializePersistentKeyAndMigrate while OS lock is held")
                    assertFalse(
                        File(adoptDir, DatabaseSecretKeyStore.FILE_NAME).exists(),
                        "Child C must not write aux-db-dek.enc before acquiring OS directory lock",
                    )
                    // Simulate Process A winning fresh-DB DEK creation before releasing the OS lock.
                    // Do not copy its GZE3 anchor onto this separate, still-unmigrated database.
                    File(adoptDir, DatabaseSecretKeyStore.FILE_NAME).writeBytes(winningDekBytes)
                }
            }

            awaitSuccess(spawned, "proc-c")
        } finally {
            procC?.let { if (it.isAlive) it.destroyForcibly() }
        }

        assertContentEquals(
            winningDekBytes,
            File(adoptDir, DatabaseSecretKeyStore.FILE_NAME).readBytes(),
            "Child C must adopt the winning aux-db-dek.enc instead of overwriting it",
        )
        DesktopKeyStoreBootstrap.unlockDurably(passphrase.toCharArray(), adoptDir)
        val verifyAdoptDb = openPersistent(adoptDir)
        try {
            assertEquals(secretHexC, verifyAdoptDb.chatRoomDao().getMlsGroupState("room-proc-c"))
        } finally {
            verifyAdoptDb.close()
        }
    }
}

/**
 * Standalone process entry point spawned by `DatabaseSecretEncryptionJvmTest` to verify that
 * concurrent desktop processes serialize `DesktopKeyStoreBootstrap.unlockDurably` via the OS file
 * lock (`keystore.properties.lock`) and never overwrite each other's salt or wrapped DEKs.
 */
object JvmConcurrentBootstrapProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val appDir = File(args[0])
        val passphrase = args[1]
        val readyFile = File(args[2])
        val goFile = File(args[3])
        val outputFile = File(args[4])
        val role = args[5]

        readyFile.writeText("ready")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (!goFile.exists()) {
            if (System.nanoTime() > deadline) {
                System.err.println("Probe $role timed out waiting for barrier file $goFile")
                kotlin.system.exitProcess(2)
            }
            Thread.sleep(10)
        }

        DesktopKeyStoreBootstrap.unlockDurably(passphrase.toCharArray(), appDir)
        try {
            val storeProps = Properties().apply {
                ByteArrayInputStream(File(appDir, JVM_KEYSTORE_FILE_NAME).readBytes()).use { load(it) }
            }
            val result = Properties()
            for (key in listOf(
                "salt",
                "key.${KeyStoreNames.KEY_NO_AUTH}.iv",
                "key.${KeyStoreNames.KEY_NO_AUTH}.wrapped",
                "key.${KeyStoreNames.KEY_FOR_PINCODE_V1}.iv",
                "key.${KeyStoreNames.KEY_FOR_PINCODE_V1}.wrapped",
            )) {
                result.setProperty(key, requireNotNull(storeProps.getProperty(key)) { "Missing $key" })
            }
            for (keyName in listOf(KeyStoreNames.KEY_NO_AUTH, KeyStoreNames.KEY_FOR_PINCODE_V1)) {
                val (iv, ct) = keyStoreEncryption(keyName, "probe-$role-$keyName".encodeToByteArray())
                result.setProperty("ct.$keyName.iv", Base64.getEncoder().encodeToString(iv))
                result.setProperty("ct.$keyName.data", Base64.getEncoder().encodeToString(ct))
            }
            outputFile.outputStream().use { result.store(it, "probe-$role") }
        } finally {
            JvmKeyStore.lock()
        }
    }
}

/**
 * Standalone process entry point spawned by `DatabaseSecretEncryptionJvmTest` to verify that
 * concurrent desktop processes pre-constructing `GizaDatabase` holders BEFORE `aux-db-dek.enc`
 * exists serialize DEK initialization under the OS directory lock, adopt a single DEK, and write
 * SQLite rows decryptable by all processes.
 */
object JvmConcurrentFreshDbProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val appDir = File(args[0])
        val passphrase = args[1]
        val readyFile = File(args[2])
        val goFile = File(args[3])
        val outputFile = File(args[4])
        val roomId = args[5]
        val secretHex = args[6]

        DesktopKeyStoreBootstrap.unlockDurably(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        // Pre-construct GizaDatabase BEFORE the barrier while aux-db-dek.enc is still absent,
        // so both concurrent processes start with DatabaseSecretCipherHolder.cipher == null.
        val db = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            readyFile.writeText("ready")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (!goFile.exists()) {
                if (System.nanoTime() > deadline) {
                    System.err.println("Fresh-DB probe $roomId timed out waiting for barrier file $goFile")
                    kotlin.system.exitProcess(2)
                }
                Thread.sleep(10)
            }

            val userPubKey = KeyPair().pubKey.toHexKey()
            val eventId = (roomId.hashCode().toUInt().toString(16).padStart(8, '0')).repeat(8)
            runBlocking {
                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = eventId,
                        pubKey = userPubKey,
                        kind = 0,
                        tags = emptyArray(),
                        content = "{}",
                        sig = "0".repeat(128),
                    ),
                )
                db.profileDao().upsert(
                    Profile(
                        publicKey = userPubKey,
                        userName = "probe-$roomId",
                        nostrEventId = eventId,
                    ),
                )
                db.chatRoomDao().upsert(
                    ChatRoom(
                        id = roomId,
                        userPublicKey = userPubKey,
                        subject = "probe-$roomId",
                        description = null,
                        mlsGroupState = secretHex,
                    ),
                )
                val roundTrip = db.chatRoomDao().getMlsGroupState(roomId)
                if (roundTrip != secretHex) {
                    throw AssertionError("Fresh-DB probe $roomId round-trip mismatch")
                }
            }

            val dekBytes = File(appDir, DatabaseSecretKeyStore.FILE_NAME).readBytes()
            val result = Properties()
            result.setProperty("dek.b64", Base64.getEncoder().encodeToString(dekBytes))
            outputFile.outputStream().use { result.store(it, "fresh-db-probe-$roomId") }
        } finally {
            db.close()
            JvmKeyStore.lock()
        }
    }
}

/**
 * Standalone cold-process entry point spawned by `DatabaseSecretEncryptionJvmTest` to verify
 * that `aux-db-migration.anchor` rejects replayed `PENDING` key files across a real JVM restart.
 */
object JvmColdReplayProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val appDir = File(args[0])
        val passphrase = args[1]
        val roomId = args[2]
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        val db = getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
        try {
            val threw = try {
                runBlocking { db.chatRoomDao().getMlsGroupState(roomId) }
                false
            } catch (_: DatabaseSecretKeyException) {
                true
            }
            if (!threw) {
                System.err.println("Expected DatabaseSecretKeyException on cold-process PENDING replay")
                kotlin.system.exitProcess(2)
            }
        } finally {
            db.close()
            JvmKeyStore.lock()
        }
    }
}
