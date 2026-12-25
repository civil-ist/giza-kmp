package mobi.giza.compose.security

import android.content.pm.ApplicationInfo
import android.os.Build
import android.security.keystore.KeyInfo
import android.system.Os
import android.util.Log
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vitorpamplona.crypto.random.RandomInstance
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.RoomMlsGroupStateStore
import mobi.giza.compose.network.RemoteMediaPolicy
import mobi.giza.compose.network.platformClientPinsValidatedDns
import mobi.giza.compose.network.refreshPlatformNat64PrefixesIfStale
import mobi.giza.compose.network.resolvePublicRemoteMediaIps
import mobi.giza.compose.network.startPlatformNat64PrefixMonitoring
import okio.Path.Companion.toPath
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidDeviceSecurityValidationTest {
    companion object {
        private const val TAG = "GizaSecVal"
    }

    private val appContext
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun randomHex(byteCount: Int): String =
        RandomInstance.bytes(byteCount).joinToString("") { b ->
            val v = b.toInt() and 0xFF
            val hi = "0123456789abcdef"[v ushr 4]
            val lo = "0123456789abcdef"[v and 0x0F]
            "$hi$lo"
        }

    private fun snapshotKeyStoreAliases(): Set<String> {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val aliases = mutableSetOf<String>()
        val enum = ks.aliases()
        while (enum.hasMoreElements()) {
            aliases += enum.nextElement()
        }
        return aliases
    }

    private fun cleanupNewAliases(beforeAliases: Set<String>) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val after = ks.aliases()
        val toDelete = mutableListOf<String>()
        while (after.hasMoreElements()) {
            val alias = after.nextElement()
            if (alias !in beforeAliases) {
                toDelete += alias
            }
        }
        for (alias in toDelete) {
            runCatching { ks.deleteEntry(alias) }
        }
    }

    private inline fun withIsolatedEnv(block: (File) -> Unit) {
        val beforeAliases = snapshotKeyStoreAliases()
        val dir = File(appContext.cacheDir, "giza-android-sec-${UUID.randomUUID()}")
        assertTrue(dir.mkdirs(), "Failed to create isolated cache test directory: $dir")
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
            cleanupNewAliases(beforeAliases)
        }
    }

    private fun openIsolatedPersistentDb(dir: File, keyName: String): GizaDatabase {
        val dbFile = File(dir, "aux.db")
        val builder = Room.databaseBuilder<GizaDatabase>(
            context = appContext,
            name = dbFile.absolutePath,
        )
        return getRoomDatabase(
            builder = builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(
                directory = dir.absolutePath.toPath(),
                keyName = keyName,
            ),
        )
    }

    @Test
    fun androidKeyStoreAesGcmSealOpenHardwareBackingAndTamperRejection() {
        withIsolatedEnv { dir ->
            val dirPath = dir.absolutePath.toPath()
            val keyName = "val_dek_${randomHex(8)}"
            val aad = "aux.db:v2:android-device-val".encodeToByteArray()
            val plaintext = RandomInstance.bytes(32)

            val sealed1 = sealDatabaseDekAead(keyName, dirPath, aad, plaintext)
            val sealed2 = sealDatabaseDekAead(keyName, dirPath, aad, plaintext)
            assertFalse(sealed1.contentEquals(sealed2), "Randomized GCM IV must produce distinct ciphertexts")

            assertContentEquals(plaintext, openDatabaseDekAead(keyName, dirPath, aad, sealed1))
            assertContentEquals(plaintext, openDatabaseDekAead(keyName, dirPath, aad, sealed2))

            // Inspect hardware/TEE backing of the real AndroidKeyStore wrapping key.
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "giza_db_dek_gcm_$keyName"
            val secretKey = assertNotNull(ks.getKey(alias, null) as? SecretKey)
            val factory = SecretKeyFactory.getInstance(secretKey.algorithm, "AndroidKeyStore")
            val keyInfo = factory.getKeySpec(secretKey, KeyInfo::class.java) as KeyInfo
            assertEquals(256, keyInfo.keySize)
            assertTrue(keyInfo.blockModes.any { it.equals("GCM", ignoreCase = true) })
            val secLevelName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (keyInfo.securityLevel) {
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_STRONGBOX -> "STRONGBOX"
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TRUSTED_ENVIRONMENT"
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_SOFTWARE -> "SOFTWARE"
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> "UNKNOWN_SECURE"
                    else -> "OTHER(${keyInfo.securityLevel})"
                }
            } else {
                @Suppress("DEPRECATION")
                if (keyInfo.isInsideSecureHardware) "SECURE_HARDWARE" else "SOFTWARE"
            }
            Log.i(TAG, "AndroidKeyStore AES-GCM DEK alias=$alias keySize=${keyInfo.keySize} securityLevel=$secLevelName")

            // Tamper checks
            assertFailsWith<DatabaseSecretKeyException> {
                openDatabaseDekAead(keyName, dirPath, "wrong-aad".encodeToByteArray(), sealed1)
            }
            val flippedCiphertext = sealed1.copyOf().also {
                it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
            }
            assertFailsWith<DatabaseSecretKeyException> {
                openDatabaseDekAead(keyName, dirPath, aad, flippedCiphertext)
            }
            val flippedIv = sealed1.copyOf().also {
                it[1] = (it[1].toInt() xor 0x01).toByte()
            }
            assertFailsWith<DatabaseSecretKeyException> {
                openDatabaseDekAead(keyName, dirPath, aad, flippedIv)
            }
            assertFailsWith<DatabaseSecretKeyException> {
                openDatabaseDekAead(keyName, dirPath, aad, byteArrayOf(1, 2, 3))
            }
            assertFailsWith<DatabaseSecretKeyException> {
                openDatabaseDekAead("missing_${randomHex(6)}", dirPath, aad, sealed1)
            }
        }
    }

    @Test
    fun androidKeyStoreMigrationAnchorAndMonotonicEpochRollbackGuard() {
        withIsolatedEnv { dir ->
            val dirPath = dir.absolutePath.toPath()
            assertNull(androidStateEpochBackendOverride)

            val migrationAnchorId = randomHex(16)
            assertFalse(isMigrationCompleteAnchored(migrationAnchorId, dirPath, keyName = "unused"))
            recordMigrationCompleteAnchor(migrationAnchorId, dirPath, keyName = "unused")
            assertTrue(isMigrationCompleteAnchored(migrationAnchorId, dirPath, keyName = "unused"))
            recordMigrationCompleteAnchor(migrationAnchorId, dirPath, keyName = "unused")
            assertTrue(isMigrationCompleteAnchored(migrationAnchorId, dirPath, keyName = "unused"))

            val stateAnchorId = randomHex(16)
            assertNull(loadPlatformStateEpoch(stateAnchorId, dirPath, keyName = "unused"))

            initPlatformStateEpoch(stateAnchorId, initialEpoch = 1L, dir = dirPath, keyName = "unused")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = null),
                loadPlatformStateEpoch(stateAnchorId, dirPath, keyName = "unused"),
            )

            beginPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 1L, nextEpoch = 2L, dir = dirPath, keyName = "unused")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                loadPlatformStateEpoch(stateAnchorId, dirPath, keyName = "unused"),
            )

            commitPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 2L, dir = dirPath, keyName = "unused")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(stateAnchorId, dirPath, keyName = "unused"),
            )

            beginPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 2L, nextEpoch = 3L, dir = dirPath, keyName = "unused")
            commitPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 3L, dir = dirPath, keyName = "unused")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                loadPlatformStateEpoch(stateAnchorId, dirPath, keyName = "unused"),
            )

            // Reject monotonic rollback against real AndroidKeyStore aliases.
            assertFailsWith<DatabaseStateRollbackException> {
                initPlatformStateEpoch(stateAnchorId, initialEpoch = 2L, dir = dirPath, keyName = "unused")
            }
            assertFailsWith<DatabaseStateRollbackException> {
                beginPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 2L, nextEpoch = 3L, dir = dirPath, keyName = "unused")
            }
            assertFailsWith<DatabaseStateRollbackException> {
                commitPlatformStateEpochAdvance(stateAnchorId, committedEpoch = 2L, dir = dirPath, keyName = "unused")
            }
            Log.i(TAG, "AndroidKeyStore monotonic epoch & completion anchor verified for anchorId=$stateAnchorId")
        }
    }

    @Test
    fun androidDurableKeyFilePermissionsFlockAndSymlinkRejection() {
        withIsolatedEnv { dir ->
            val keyDir = File(dir, "keydir")
            val keyDirPath = keyDir.absolutePath.toPath()
            val payload = RandomInstance.bytes(64)

            withDatabaseKeyDirectoryLock(keyDirPath) {
                withDatabaseKeyDirectoryLock(keyDirPath) {
                    writeDatabaseKeyFileDurably(
                        dir = keyDirPath,
                        fileName = DatabaseSecretKeyStore.FILE_NAME,
                        temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                        bytes = payload,
                    )
                }
                val readBack = readDatabaseKeyFileNoFollow(keyDirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
                assertNotNull(readBack)
                assertContentEquals(payload, readBack)
            }

            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keyDir.toPath())))
            val dekFile = File(keyDir, DatabaseSecretKeyStore.FILE_NAME)
            val lockFile = File(keyDir, "aux-db-key.lock")
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dekFile.toPath())))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile.toPath())))

            // Symlink checks using real Android POSIX Os.symlink
            val decoy = File(dir, "decoy.bin").apply { writeText("decoy") }
            assertTrue(dekFile.delete())
            Os.symlink(decoy.absolutePath, dekFile.absolutePath)
            assertFailsWith<SecurityException> {
                readDatabaseKeyFileNoFollow(keyDirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
            }
            assertFailsWith<SecurityException> {
                writeDatabaseKeyFileDurably(
                    dir = keyDirPath,
                    fileName = DatabaseSecretKeyStore.FILE_NAME,
                    temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                    bytes = payload,
                )
            }
            dekFile.delete()

            assertTrue(lockFile.delete())
            Os.symlink(decoy.absolutePath, lockFile.absolutePath)
            assertFailsWith<SecurityException> {
                withDatabaseKeyDirectoryLock(keyDirPath) { Unit }
            }
            lockFile.delete()

            val symDir = File(dir, "symdir")
            Os.symlink(keyDir.absolutePath, symDir.absolutePath)
            assertFailsWith<SecurityException> {
                withDatabaseKeyDirectoryLock(symDir.absolutePath.toPath()) { Unit }
            }
        }
    }

    @Test
    fun realRoomDatabaseEncryptedAtRestAndWholeSnapshotRollbackDetection() = runBlocking<Unit> {
        withIsolatedEnv { dir ->
            val keyName = "val_room_${randomHex(8)}"
            val user = "b1".repeat(32)
            val roomId = "b2".repeat(32)
            val sessionId = "b3".repeat(32)
            val canaryNonce = "ANDROID_CANARY_NONCE_9911"

            val db1 = openIsolatedPersistentDb(dir, keyName)
            var anchorId = ""
            try {
                val now = Instant.fromEpochSeconds(1_700_000_100L)
                db1.nostrEventDao().upsert(
                    NostrEvent(
                        id = "10".repeat(32),
                        pubKey = user,
                        createdAt = now,
                        kind = 0,
                        tags = emptyArray(),
                        content = """{"name":"DeviceUser"}""",
                        sig = "00".repeat(64),
                    ),
                )
                db1.profileDao().insertPlaceholderProfile(
                    Profile(publicKey = user, displayName = "DeviceUser", nostrEventId = "10".repeat(32)),
                )
                db1.chatRoomDao().upsert(
                    ChatRoom(id = roomId, userPublicKey = user, subject = "DeviceRollbackRoom", description = null, mlsGroupState = null),
                )
                db1.frostSigningSessionDao().upsertSessionAndItems(
                    FrostSigningSession(
                        id = sessionId,
                        chatRoomId = roomId,
                        coordinatorPublicKey = user,
                        userPublicKey = user,
                        dkgSessionId = "dkg-android-val",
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
                            eventId = "b4".repeat(32),
                            unsignedEventJson = """{"kind":1,"content":"device-test"}""",
                            nonceRandom = canaryNonce,
                            aggregatedNonce = "b6".repeat(66),
                        ),
                    ),
                )
                assertEquals(1L, db1.secretCipherHolder.currentCommittedStateEpoch())
                anchorId = assertNotNull(db1.secretCipherHolder.currentAnchorIdForTest())
                db1.scrubFreedPagesVerified()
            } finally {
                db1.close()
            }

            val dekFile = File(dir, DatabaseSecretKeyStore.FILE_NAME)
            assertTrue(dekFile.isFile)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dekFile.toPath())))

            val rawDbBytes = dir.listFiles().orEmpty()
                .filter { it.name.startsWith("aux.db") && it.isFile }
                .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
            assertFalse(canaryNonce in rawDbBytes, "Canary secret must not appear in plaintext on disk")

            val epoch1DbBytes = File(dir, "aux.db").readBytes()
            val epoch1DekBytes = dekFile.readBytes()

            // Reopen and advance state across MLS save (Epoch 2) and FROST nonce wipe (Epoch 3).
            val db2 = openIsolatedPersistentDb(dir, keyName)
            try {
                val items = db2.frostSigningSessionDao().getItems(sessionId)
                assertEquals(canaryNonce, items.single().nonceRandom)

                RoomMlsGroupStateStore(db2).save(roomId, ByteArray(64) { 0x33 })
                assertEquals(2L, db2.secretCipherHolder.currentCommittedStateEpoch())

                db2.withMonotonicStateAdvance {
                    val s = assertNotNull(db2.frostSigningSessionDao().getSessionById(sessionId))
                    val curItems = db2.frostSigningSessionDao().getItems(sessionId)
                    db2.frostSigningSessionDao().upsertSessionAndItems(
                        s.copy(ownPartialSignedAt = Instant.fromEpochSeconds(1_700_000_200L)),
                        curItems.map { it.copy(nonceRandom = "") },
                    )
                }
                assertEquals(3L, db2.secretCipherHolder.currentCommittedStateEpoch())
                assertEquals(
                    PlatformStateEpochSnapshot(committedEpoch = 3L, pendingEpoch = null),
                    loadPlatformStateEpoch(anchorId, dir.absolutePath.toPath(), keyName),
                )
            } finally {
                db2.close()
            }

            // Restore Epoch-1 snapshot and verify real AndroidKeyStore anchor fails closed on reopen.
            File(dir, "aux.db-wal").delete()
            File(dir, "aux.db-shm").delete()
            File(dir, "aux.db").writeBytes(epoch1DbBytes)
            dekFile.writeBytes(epoch1DekBytes)

            val rolledBackDb = openIsolatedPersistentDb(dir, keyName)
            try {
                assertFailsWith<DatabaseStateRollbackException> {
                    rolledBackDb.frostSigningSessionDao().getSessionById(sessionId)
                }
            } finally {
                rolledBackDb.close()
            }
            Log.i(TAG, "Real Room DB encryption + AndroidKeyStore snapshot rollback test PASSED")
        }
    }

    @Test
    fun realAndroidKeyStoreRejectsPendingDowngradeReplayAfterComplete() = runBlocking<Unit> {
        withIsolatedEnv { dir ->
            val dirPath = dir.absolutePath.toPath()
            val keyName = "val_downgrade_${randomHex(8)}"
            val user = "c1".repeat(32)
            val roomId = "c2".repeat(32)

            val db = openIsolatedPersistentDb(dir, keyName)
            try {
                val now = Instant.fromEpochSeconds(1_700_000_300L)
                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = "20".repeat(32),
                        pubKey = user,
                        createdAt = now,
                        kind = 0,
                        tags = emptyArray(),
                        content = """{"name":"DowngradeUser"}""",
                        sig = "00".repeat(64),
                    ),
                )
                db.profileDao().insertPlaceholderProfile(
                    Profile(publicKey = user, displayName = "DowngradeUser", nostrEventId = "20".repeat(32)),
                )
                db.chatRoomDao().upsert(
                    ChatRoom(id = roomId, userPublicKey = user, subject = "DowngradeRoom", description = null, mlsGroupState = null),
                )
            } finally {
                db.close()
            }

            val injectRoomId = "44".repeat(32)
            val db2 = openIsolatedPersistentDb(dir, keyName)
            try {
                // Attack 1 setup: inject plaintext mlsGroupState row into already-encrypted DB.
                db2.rawChatRoomDao().upsert(
                    ChatRoom(
                        id = injectRoomId,
                        userPublicKey = user,
                        subject = "injected",
                        description = null,
                        mlsGroupState = "55".repeat(32),
                    ),
                )
            } finally {
                db2.close()
            }

            val loaded = assertNotNull(DatabaseSecretKeyStore.loadExisting(dirPath, keyName = keyName))
            assertNotEquals(DatabaseSecretMigrationState.PENDING, loaded.migrationState)
            try {
                DatabaseSecretKeyStore.write(
                    dir = dirPath,
                    dek = loaded.dek,
                    migrationState = DatabaseSecretMigrationState.PENDING,
                    keyName = keyName,
                )
            } finally {
                loaded.dek.fill(0)
            }

            val reopened1 = openIsolatedPersistentDb(dir, keyName)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    reopened1.chatRoomDao().getMlsGroupState(injectRoomId)
                }
            } finally {
                reopened1.close()
            }

            // Attack 2: reset PRAGMA application_id = 0 alongside replayed PENDING DEK; real AndroidKeyStore anchor still blocks.
            BundledSQLiteDriver().open(File(dir, "aux.db").absolutePath).use { conn ->
                conn.execSQL("PRAGMA application_id = 0")
            }

            val reopened2 = openIsolatedPersistentDb(dir, keyName)
            try {
                assertFailsWith<DatabaseSecretKeyException> {
                    reopened2.chatRoomDao().getMlsGroupState(roomId)
                }
            } finally {
                reopened2.close()
            }
            Log.i(TAG, "Real AndroidKeyStore PENDING downgrade replay rejected")
        }
    }

    @Test
    fun androidManifestBackupDisabledAndLiveNat64Monitoring() = runBlocking<Unit> {
        assertEquals(0, appContext.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertTrue(platformClientPinsValidatedDns())

        startPlatformNat64PrefixMonitoring(PlatformContext(appContext))
        refreshPlatformNat64PrefixesIfStale(force = true)

        assertTrue(resolvePublicRemoteMediaIps("127.0.0.1").isEmpty())
        assertTrue(resolvePublicRemoteMediaIps("10.0.0.1").isEmpty())
        assertTrue(resolvePublicRemoteMediaIps("169.254.169.254").isEmpty())
        assertTrue(resolvePublicRemoteMediaIps("::1").isEmpty())
        assertTrue(resolvePublicRemoteMediaIps("localhost").isEmpty())
        assertTrue(resolvePublicRemoteMediaIps("64:ff9b::10.0.0.1").isEmpty())
        assertTrue(RemoteMediaPolicy.isDisallowedLocalOrPrivateHost("64:ff9b::10.0.0.1"))
        Log.i(TAG, "Android manifest allowBackup=false and live NAT64 SSRF checks PASSED")
    }
}
