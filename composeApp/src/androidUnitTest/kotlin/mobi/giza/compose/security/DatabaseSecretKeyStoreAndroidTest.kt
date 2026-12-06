package mobi.giza.compose.security

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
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
}
