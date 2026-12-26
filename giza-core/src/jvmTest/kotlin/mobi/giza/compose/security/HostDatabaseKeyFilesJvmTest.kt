package mobi.giza.compose.security

import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A host's DEK file goes through the same primitives as the library's (HostDatabaseKeyFiles): written
 * durably under the key directory's lock, read back without following links, and absent reads as null.
 */
class HostDatabaseKeyFilesJvmTest {

    private val dir = Files.createTempDirectory("host-key-files-").toFile()
    private val path = dir.absolutePath.toPath()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `a host key file written durably under the lock reads back as written`() {
        val bytes = ByteArray(48) { it.toByte() }
        HostDatabaseKeyFiles.withDatabaseKeyDirectoryLock(path) {
            HostDatabaseKeyFiles.hardenDatabaseKeyDirectory(path)
            HostDatabaseKeyFiles.writeDatabaseKeyFileDurably(path, "host-dek.enc", "host-dek.enc.tmp", bytes)
        }
        val file = path / "host-dek.enc"
        val read = HostDatabaseKeyFiles.withDatabaseKeyDirectoryLock(path) {
            HostDatabaseKeyFiles.verifyDatabaseKeyFileBeforeRead(file)
            HostDatabaseKeyFiles.readDatabaseKeyFileNoFollow(file)
        }
        assertContentEquals(bytes, read)
        // The temporary file is renamed away, not left beside the key.
        assertEquals(listOf("host-dek.enc"), dir.list()!!.filter { it.startsWith("host-dek") })
    }

    @Test
    fun `a key file that does not exist reads as null`() {
        assertNull(HostDatabaseKeyFiles.readDatabaseKeyFileNoFollow(path / "absent.enc"))
    }
}
