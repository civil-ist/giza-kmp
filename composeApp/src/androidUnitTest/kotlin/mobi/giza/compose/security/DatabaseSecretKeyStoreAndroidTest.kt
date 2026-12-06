package mobi.giza.compose.security

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.Path.Companion.toPath

class DatabaseSecretKeyStoreAndroidTest {
    private val tempDirs = mutableListOf<File>()

    private fun newDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @AfterTest
    fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test
    fun `Android durable write and no-follow read round-trip and enforce private permissions`() {
        val dir = newDir("giza-android-dek")
        val dirPath = dir.absolutePath.toPath()
        val payload = ByteArray(96) { (it * 7).toByte() }

        assertNull(readDatabaseKeyFileNoFollow(dirPath.resolve(DatabaseSecretKeyStore.FILE_NAME)))

        writeDatabaseKeyFileDurably(
            dir = dirPath,
            fileName = DatabaseSecretKeyStore.FILE_NAME,
            temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
            bytes = payload,
        )
        hardenDatabaseKeyFile(dirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))

        val readBack = readDatabaseKeyFileNoFollow(dirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
        assertContentEquals(payload, readBack)

        val target = File(dir, DatabaseSecretKeyStore.FILE_NAME)
        assertTrue(target.isFile)
        if (Files.getFileStore(target.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath())))
        }
    }

    @Test
    fun `Android verify, read, and durable write reject symlinked target, temp file, and parent directory`() {
        val dir = newDir("giza-android-symlink")
        val decoyDir = newDir("giza-android-decoy")
        val decoyFile = File(decoyDir, "decoy.enc").apply { writeText("decoy-content") }
        val dirPath = dir.absolutePath.toPath()

        // 1. Symlinked aux-db-dek.enc rejected by verify, read, and write.
        val dekLink = File(dir, DatabaseSecretKeyStore.FILE_NAME).toPath()
        Files.createSymbolicLink(dekLink, decoyFile.toPath())
        assertFailsWith<SecurityException> {
            verifyDatabaseKeyFileBeforeRead(dirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
        }
        assertFailsWith<SecurityException> {
            readDatabaseKeyFileNoFollow(dirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
        }
        assertFailsWith<SecurityException> {
            writeDatabaseKeyFileDurably(
                dir = dirPath,
                fileName = DatabaseSecretKeyStore.FILE_NAME,
                temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                bytes = byteArrayOf(1, 2, 3),
            )
        }
        Files.delete(dekLink)

        // 2. Symlinked aux-db-dek.enc.tmp rejected by verify and durable write (never overwrites decoy).
        val tmpLink = File(dir, DatabaseSecretKeyStore.TEMP_FILE_NAME).toPath()
        Files.createSymbolicLink(tmpLink, decoyFile.toPath())
        assertFailsWith<SecurityException> {
            verifyDatabaseKeyFileBeforeRead(dirPath.resolve(DatabaseSecretKeyStore.TEMP_FILE_NAME))
        }
        assertFailsWith<SecurityException> {
            writeDatabaseKeyFileDurably(
                dir = dirPath,
                fileName = DatabaseSecretKeyStore.FILE_NAME,
                temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                bytes = byteArrayOf(9, 8, 7),
            )
        }
        assertEquals("decoy-content", decoyFile.readText(), "Symlinked temp file must never overwrite its target")
        Files.delete(tmpLink)

        // 3. Symlinked parent directory rejected by verify and durable write.
        val parentLink = File(newDir("giza-android-parent-holder"), "linked-dir").toPath()
        Files.createSymbolicLink(parentLink, dir.toPath())
        val linkedDirPath = parentLink.toFile().absolutePath.toPath()
        assertFailsWith<SecurityException> {
            verifyDatabaseKeyFileBeforeRead(linkedDirPath.resolve(DatabaseSecretKeyStore.FILE_NAME))
        }
        assertFailsWith<SecurityException> {
            writeDatabaseKeyFileDurably(
                dir = linkedDirPath,
                fileName = DatabaseSecretKeyStore.FILE_NAME,
                temporaryFileName = DatabaseSecretKeyStore.TEMP_FILE_NAME,
                bytes = byteArrayOf(4, 5, 6),
            )
        }
    }

    @Test
    fun `Cond-1 Android AES-GCM DEK wrap round-trips and rejects tampered ciphertext or AAD`() {
        val kek = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
        val dek = ByteArray(32) { (it * 5 + 3).toByte() }
        val aad = "giza-db-dek-v2\u0002\u0001".encodeToByteArray()

        val sealed = encryptWithAndroidGcmKey(kek, aad, dek)
        val opened = decryptWithAndroidGcmKey(kek, aad, sealed)
        assertContentEquals(dek, opened)

        // Flip ciphertext bit -> uniform DatabaseSecretKeyException.
        val tamperedCt = sealed.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0x01).toByte() }
        val ctErr = assertFailsWith<DatabaseSecretKeyException> {
            decryptWithAndroidGcmKey(kek, aad, tamperedCt)
        }
        assertEquals("Database key file authentication failed", ctErr.message)

        // Flip AAD migration state byte -> uniform DatabaseSecretKeyException.
        val wrongAad = "giza-db-dek-v2\u0002\u0000".encodeToByteArray()
        val aadErr = assertFailsWith<DatabaseSecretKeyException> {
            decryptWithAndroidGcmKey(kek, wrongAad, sealed)
        }
        assertEquals("Database key file authentication failed", aadErr.message)
    }

    @Test
    fun `Cond-2 Android withDatabaseKeyDirectoryLock supports reentrancy, serializes threads, and rejects symlinks`() {
        val dir = newDir("giza-android-lock")
        val dirPath = dir.absolutePath.toPath()

        // 1. Reentrant acquisition on same thread succeeds without OverlappingFileLockException.
        val nestedResult = withDatabaseKeyDirectoryLock(dirPath) {
            withDatabaseKeyDirectoryLock(dirPath) {
                "reentrant-ok"
            }
        }
        assertEquals("reentrant-ok", nestedResult)
        val lockFile = File(dir, "aux-db-key.lock")
        assertTrue(lockFile.isFile, "Lock file must be created inside key directory")
        if (Files.getFileStore(lockFile.toPath()).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile.toPath())))
        }

        // 2. Concurrent threads serialize strictly (mutual exclusion).
        val active = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(4)
        val threads = (1..4).map {
            Thread {
                startGate.await(5, TimeUnit.SECONDS)
                withDatabaseKeyDirectoryLock(dirPath) {
                    val concurrent = active.incrementAndGet()
                    maxObservedConcurrency.accumulateAndGet(concurrent, ::maxOf)
                    Thread.sleep(25)
                    active.decrementAndGet()
                }
                doneGate.countDown()
            }.apply { start() }
        }
        startGate.countDown()
        assertTrue(doneGate.await(10, TimeUnit.SECONDS))
        threads.forEach { it.join(2000) }
        assertEquals(1, maxObservedConcurrency.get(), "Directory lock must enforce mutual exclusion")

        // 3. Symlinked lock file fails closed.
        lockFile.delete()
        val decoy = File(newDir("giza-android-lock-decoy"), "decoy.lock").apply { writeText("keep") }
        Files.createSymbolicLink(lockFile.toPath(), decoy.toPath())
        assertFailsWith<SecurityException> {
            withDatabaseKeyDirectoryLock(dirPath) { "must-not-run" }
        }
        assertEquals("keep", decoy.readText())
    }

    @Test
    fun `H3 Android key-alias ratcheting enforces crash-safe N to N+1 advances and retires superseded aliases`() {
        val dirPath = newDir("giza-android-epoch").absolutePath.toPath()
        val anchorId = "0123456789abcdef0123456789abcdef"
        val aliases = LinkedHashSet<String>()
        val fakeBackend = object : AndroidStateEpochAliasBackend {
            override fun listAliasesWithPrefix(prefix: String): Set<String> =
                aliases.filter { it.startsWith(prefix) }.toSet()

            override fun ensureAliasExists(alias: String) {
                aliases += alias
            }

            override fun deleteAlias(alias: String) {
                aliases.remove(alias)
            }
        }

        androidStateEpochBackendOverride = fakeBackend
        try {
            assertEquals(null, loadPlatformStateEpoch(anchorId, dirPath, "key"))

            // 1. Initialize at epoch 1 -> single alias {1}.
            initPlatformStateEpoch(anchorId, 1L, dirPath, "key")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, "key"),
            )
            assertEquals(setOf("giza_db_epoch_${anchorId}_1"), aliases)

            // 2. Begin advance 1 -> 2 -> both aliases {1, 2} present for crash safety.
            beginPlatformStateEpochAdvance(anchorId, committedEpoch = 1L, nextEpoch = 2L, dir = dirPath, keyName = "key")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 1L, pendingEpoch = 2L),
                loadPlatformStateEpoch(anchorId, dirPath, "key"),
            )
            assertEquals(setOf("giza_db_epoch_${anchorId}_1", "giza_db_epoch_${anchorId}_2"), aliases)

            // 3. Commit advance to 2 -> alias 1 retired, leaving ONLY {2}.
            commitPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, dir = dirPath, keyName = "key")
            assertEquals(
                PlatformStateEpochSnapshot(committedEpoch = 2L, pendingEpoch = null),
                loadPlatformStateEpoch(anchorId, dirPath, "key"),
            )
            assertEquals(setOf("giza_db_epoch_${anchorId}_2"), aliases)

            // 4. Advance to epoch 3, then verify attempting backwards init / begin / commit fails closed with DatabaseStateRollbackException.
            beginPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, nextEpoch = 3L, dir = dirPath, keyName = "key")
            commitPlatformStateEpochAdvance(anchorId, committedEpoch = 3L, dir = dirPath, keyName = "key")
            assertEquals(setOf("giza_db_epoch_${anchorId}_3"), aliases)
            assertFailsWith<DatabaseStateRollbackException> {
                initPlatformStateEpoch(anchorId, 1L, dirPath, "key")
            }
            assertFailsWith<DatabaseStateRollbackException> {
                beginPlatformStateEpochAdvance(anchorId, committedEpoch = 1L, nextEpoch = 2L, dir = dirPath, keyName = "key")
            }
            // Regressing steady N+1 (3) back to [N, N+1] ([2, 3]) MUST also fail closed without re-creating alias 2!
            assertFailsWith<DatabaseStateRollbackException> {
                beginPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, nextEpoch = 3L, dir = dirPath, keyName = "key")
            }
            assertEquals(setOf("giza_db_epoch_${anchorId}_3"), aliases)
            assertFailsWith<DatabaseStateRollbackException> {
                commitPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, dir = dirPath, keyName = "key")
            }
        } finally {
            androidStateEpochBackendOverride = null
        }
    }
}
