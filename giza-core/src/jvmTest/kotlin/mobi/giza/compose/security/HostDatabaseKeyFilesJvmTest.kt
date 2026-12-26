package mobi.giza.compose.security

import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import okio.Path.Companion.toPath
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * A host's DEK file goes through the same primitives as the library's (HostDatabaseKeyFiles): sealed
 * under the library's wrapping key and bound to the host's AAD, written durably under the key
 * directory's lock, read back without following links, owner-only on disk -- and a key name or file
 * name of the library's own is refused before anything happens.
 */
class HostDatabaseKeyFilesJvmTest {

    private val dir = Files.createTempDirectory("host-key-files-").toFile()
    private val path = dir.absolutePath.toPath()
    private val hostAad = "host-product-db-dek-v1".encodeToByteArray()
    private val dek = ByteArray(32) { (it * 7).toByte() }

    @AfterTest
    fun cleanUp() {
        JvmKeyStore.lock()
        dir.deleteRecursively()
    }

    @Test
    fun `a host key file written durably under the lock reads back as written`() {
        val bytes = ByteArray(48) { it.toByte() }
        HostDatabaseKeyFiles.withDatabaseKeyDirectoryLock(path) {
            HostDatabaseKeyFiles.hardenDatabaseKeyDirectory(path)
            HostDatabaseKeyFiles.writeDatabaseKeyFileDurably(path, "host-dek.enc", "host-dek.enc.tmp", bytes)
            HostDatabaseKeyFiles.hardenDatabaseKeyFile(path / "host-dek.enc")
        }
        val file = path / "host-dek.enc"
        val read = HostDatabaseKeyFiles.withDatabaseKeyDirectoryLock(path) {
            HostDatabaseKeyFiles.verifyDatabaseKeyFileBeforeRead(file)
            HostDatabaseKeyFiles.readDatabaseKeyFileNoFollow(file)
        }
        assertContentEquals(bytes, read)
        // The temporary file is renamed away, not left beside the key.
        assertEquals(listOf("host-dek.enc"), dir.list()!!.filter { it.startsWith("host-dek") })
        if (posix()) {
            assertEquals("rwx------", mode(dir.toPath()))
            assertEquals("rw-------", mode(dir.toPath().resolve("host-dek.enc")))
        }
    }

    @Test
    fun `a key file that does not exist reads as null`() {
        assertNull(HostDatabaseKeyFiles.readDatabaseKeyFileNoFollow(path / "absent.enc"))
    }

    @Test
    fun `a host DEK sealed under the library's wrapping key opens again after a cold restart`() {
        DesktopKeyStoreBootstrap.unlockDurably(PASSPHRASE.toCharArray(), dir)
        HostDatabaseKeyFiles.ensurePlatformKeyStorePersisted(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path)
        val sealed = HostDatabaseKeyFiles.sealDatabaseDekAead(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path, hostAad, dek)
        assertFalse(sealed.asList().windowed(dek.size).any { it == dek.asList() }, "the DEK is not sealed in the clear")

        // A new process: the key store is locked, then unlocked again from keystore.properties alone.
        JvmKeyStore.lock()
        DesktopKeyStoreBootstrap.unlockDurably(PASSPHRASE.toCharArray(), dir)
        HostDatabaseKeyFiles.verifyPlatformKeyStoreBeforeRead(path)
        assertContentEquals(
            dek,
            HostDatabaseKeyFiles.openDatabaseDekAead(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path, hostAad, sealed),
        )
    }

    @Test
    fun `a host DEK does not open under another AAD or after tampering`() {
        DesktopKeyStoreBootstrap.unlockDurably(PASSPHRASE.toCharArray(), dir)
        HostDatabaseKeyFiles.ensurePlatformKeyStorePersisted(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path)
        val sealed = HostDatabaseKeyFiles.sealDatabaseDekAead(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path, hostAad, dek)

        assertFailsWith<Exception> {
            HostDatabaseKeyFiles.openDatabaseDekAead(
                HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path, "giza-db-dek-v2".encodeToByteArray(), sealed,
            )
        }
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFailsWith<Exception> {
            HostDatabaseKeyFiles.openDatabaseDekAead(HostDatabaseKeyFiles.HOST_WRAPPING_KEY, path, hostAad, tampered)
        }
    }

    @Test
    fun `a key name of the host's own is refused before the key store is touched`() {
        for (keyName in listOf("civilist_product_key", KeyStoreNames.KEY_FOR_PINCODE_V1)) {
            assertFailsWith<IllegalArgumentException> {
                HostDatabaseKeyFiles.ensurePlatformKeyStorePersisted(keyName, path)
            }
            assertFailsWith<IllegalArgumentException> {
                HostDatabaseKeyFiles.sealDatabaseDekAead(keyName, path, hostAad, dek)
            }
            assertFailsWith<IllegalArgumentException> {
                HostDatabaseKeyFiles.openDatabaseDekAead(keyName, path, hostAad, ByteArray(64))
            }
        }
        // Nothing was created: no keystore.properties, no lock file.
        assertEquals(emptyList(), dir.list()!!.toList())
    }

    @Test
    fun `a file named like one of the library's is refused before anything is written`() {
        val names = listOf(
            DatabaseSecretKeyStore.FILE_NAME to "host.tmp",
            "host.enc" to DatabaseSecretKeyStore.TEMP_FILE_NAME,
            JVM_KEYSTORE_FILE_NAME to "host.tmp",
            "host.enc" to JVM_KEYSTORE_DURABLE_TEMP_FILE_NAME,
            JVM_MIGRATION_ANCHOR_FILE_NAME to "host.tmp",
        )
        for ((fileName, temporaryFileName) in names) {
            assertFailsWith<IllegalArgumentException>("$fileName / $temporaryFileName") {
                HostDatabaseKeyFiles.writeDatabaseKeyFileDurably(path, fileName, temporaryFileName, ByteArray(8))
            }
        }
        assertEquals(emptyList(), dir.list()!!.toList())
    }

    private fun posix() = "posix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()

    private fun mode(p: java.nio.file.Path) =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS))

    private companion object {
        const val PASSPHRASE = "host-key-files-passphrase"
    }
}
