package mobi.giza.compose.security

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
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
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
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

    private fun openPersistent(appDir: File): GizaDatabase =
        getRoomDatabase(
            builder = PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)),
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(
                PlatformDatabaseBuilder.getDatabaseKeyDirectory(PlatformContext(appDir)),
            ),
        )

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
        )

        val allBlobSecrets: List<ByteArray> = listOf(
            senderDataSecret,
            encryptionSecret,
            exporterSecret,
            ratchetRecord,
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

        val dkg = requireNotNull(db.dkgSessionDao().getSessionById("dkg-1"))
        assertEquals(f.dkgRound1, dkg.round1Random)
        assertEquals(f.dkgRound2, dkg.round2AuxRandom)
        assertEquals(f.dkgShare, dkg.secretShare)

        assertEquals(f.gen1Share, db.keyShareDao().getGeneration("dkg-1", 1)?.secretShare)

        val refresh = requireNotNull(db.shareRefreshDao().getSessionById("refresh-1"))
        assertEquals(f.refreshRound1, refresh.round1Random)
        assertEquals(f.refreshAux, refresh.auxRandom)

        assertEquals(f.repairRandom, db.shareRepairDao().getSessionById("repair-1")?.sessionRandom)

        val inboxCeremony = requireNotNull(db.inboxKeyDao().getCeremony("inbox-ceremony-1"))
        assertEquals(f.inboxRound1, inboxCeremony.round1Random)
        assertEquals(f.inboxRound2, inboxCeremony.round2AuxRandom)

        assertEquals(f.inboxSecret, db.inboxKeyDao().getKey(f.roomId, f.user, 1)?.secretKey)
        assertEquals(f.frostNonce, db.frostSigningSessionDao().getItem("frost-1", 0)?.nonceRandom)
        assertEquals(f.groupConvKey, db.groupDmDao().getConversationKey(f.roomId, f.peer)?.conversationKey)

        val confed = requireNotNull(db.confederationCeremonyDao().getCeremony("confed-1"))
        assertEquals(f.dealerSeeds, confed.dealerSeeds)
        assertEquals(f.recoveryNonces, confed.recoveryNonces)
    }

    @Test
    fun `R12 - all 13 MLS and FROST secret tables are AEAD-encrypted on disk and survive restart under JvmKeyStore`(): Unit = runBlocking {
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
        } finally {
            legacyDb.close()
        }

        // Control check: plaintext really IS sitting on disk before upgrade.
        assertTrue(f.mlsState in dbFilesBytesAsLatin1(appDir), "Control: legacy plaintext mlsGroupState should be on disk")
        assertTrue(f.dkgShare in dbFilesBytesAsLatin1(appDir), "Control: legacy plaintext secretShare should be on disk")
        assertTrue(dbFilesRawBytes(appDir).containsSubarray(f.ratchetRecord), "Control: legacy plaintext ratchet should be on disk")
        assertFalse(File(appDir, DatabaseSecretKeyStore.FILE_NAME).exists())

        // 2. Open with persistent PlatformKeyStore: migration runs synchronously in onOpen().
        JvmKeyStore.unlock("migration-passphrase".toCharArray(), appDir)
        val upgraded = openPersistent(appDir)
        try {
            assertAllSecretsDecryptCleanly(upgraded, f)
            val loadedDek = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
            assertEquals(DatabaseSecretMigrationState.COMPLETE, loadedDek.migrationState)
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
            val rawDkg = requireNotNull(db.rawDkgSessionDao().getSessionById("dkg-1"))
            assertNotEquals(rawDkg.round1Random, rawDkg.secretShare)
            db.rawDkgSessionDao().upsert(rawDkg.copy(secretShare = rawDkg.round1Random))
            assertFailsWith<DatabaseSecretDecryptionException> {
                db.dkgSessionDao().getSessionById("dkg-1")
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

        // 7. Interrupted PENDING migration resumes cleanly and transitions to COMPLETE.
        dekFile.writeBytes(originalDekBytes)
        val loaded = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
        try {
            // Re-seal DEK as PENDING and insert one raw plaintext row to simulate mid-upgrade crash.
            DatabaseSecretKeyStore.write(
                dir = appDir.absolutePath.toPath(),
                dek = loaded.dek,
                migrationState = DatabaseSecretMigrationState.PENDING,
            )
            val resumeDb = openPersistent(appDir)
            try {
                // Inject a plaintext row before closing, then reopen under PENDING to verify resume.
                resumeDb.rawChatRoomDao().upsert(
                    ChatRoom(id = "44".repeat(32), userPublicKey = f.user, subject = "resumed", description = null, mlsGroupState = "55".repeat(32)),
                )
            } finally {
                resumeDb.close()
            }
            DatabaseSecretKeyStore.write(
                dir = appDir.absolutePath.toPath(),
                dek = loaded.dek,
                migrationState = DatabaseSecretMigrationState.PENDING,
            )
            val resumed = openPersistent(appDir)
            try {
                assertEquals("55".repeat(32), resumed.chatRoomDao().getMlsGroupState("44".repeat(32)))
                assertTrue(DatabaseSecretCipher.isEncryptedText(requireNotNull(resumed.rawChatRoomDao().getMlsGroupState("44".repeat(32)))))
                val afterResume = requireNotNull(DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath()))
                assertEquals(DatabaseSecretMigrationState.COMPLETE, afterResume.migrationState)
                afterResume.dek.fill(0)
            } finally {
                resumed.close()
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
                    baseGeneration = 1,
                    refreshSessionId = "refresh-1",
                    confirmedAt = Instant.fromEpochSeconds(2000),
                ),
                generation = KeyShareGeneration(
                    dkgSessionId = "dkg-1",
                    generation = 2,
                    secretShare = refreshedSecret,
                    publicShares = "02" + "bb".repeat(32),
                    state = ShareGenerationState.ACTIVE,
                ),
                members = emptyList(),
            )
            assertEquals("refresh-1", winner)
            val rawRow = requireNotNull(db.rawKeyShareDao().getGeneration("dkg-1", 2))
            assertTrue(DatabaseSecretCipher.isEncryptedText(requireNotNull(rawRow.secretShare)))
            assertEquals(refreshedSecret, db.keyShareDao().getGeneration("dkg-1", 2)?.secretShare)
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
}
