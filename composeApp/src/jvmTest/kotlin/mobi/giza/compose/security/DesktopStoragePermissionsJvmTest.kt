package mobi.giza.compose.security

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent

class DesktopStoragePermissionsJvmTest {

    private val createdRoots = mutableListOf<File>()

    private fun newTempRoot(): File =
        Files.createTempDirectory("giza-storage-perms-test").toFile().also { createdRoots += it }

    @AfterTest
    fun cleanup() {
        createdRoots.forEach { it.deleteRecursively() }
        createdRoots.clear()
    }

    @Test
    fun `fresh app directory and real Room database with sidecars get owner-only permissions`() = runBlocking {
        val root = newTempRoot()
        val appDir = File(root, "giza")
        val db = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            // Write a row so SQLite materializes aux.db and WAL/SHM sidecar files under the active umask.
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = "a".repeat(64),
                    pubKey = "b".repeat(64),
                    kind = 1,
                    tags = emptyArray(),
                    content = "hello",
                    sig = "c".repeat(128),
                )
            )
            val dbFile = File(appDir, "aux.db")
            assertTrue(dbFile.exists(), "aux.db should exist on disk")

            if (supportsPosix(appDir)) {
                assertEquals("rwx------", posixPerms(appDir), "appDir must be 0700")
                assertEquals("rw-------", posixPerms(dbFile), "aux.db must be 0600")
                for (suffix in listOf("-wal", "-shm", "-journal")) {
                    val sidecar = File(dbFile.path + suffix)
                    if (sidecar.exists()) {
                        assertEquals("rw-------", posixPerms(sidecar), "aux.db$suffix must be 0600")
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `existing permissive installation is repaired to 0700 dirs and 0600 files without following symlinks`() {
        val root = newTempRoot()
        val appDir = File(root, "giza").apply { mkdirs() }
        val nodeData = File(appDir, "node-data").apply { mkdirs() }
        val dbFile = File(appDir, "aux.db").apply { writeText("db") }
        val walFile = File(appDir, "aux.db-wal").apply { writeText("wal") }
        val shmFile = File(appDir, "aux.db-shm").apply { writeText("shm") }
        val seedFile = File(nodeData, "seed.dat").apply { writeText("seed") }

        val outsideFile = File(root, "outside.txt").apply { writeText("keep") }
        val linkInside = appDir.toPath().resolve("external-link")
        runCatching { Files.createSymbolicLink(linkInside, outsideFile.toPath()) }

        if (supportsPosix(appDir)) {
            Files.setPosixFilePermissions(appDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.setPosixFilePermissions(nodeData.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            listOf(dbFile, walFile, shmFile, seedFile, outsideFile).forEach {
                Files.setPosixFilePermissions(it.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            }
        }

        DesktopStoragePermissions.prepareApplicationDirectory(appDir)

        if (supportsPosix(appDir)) {
            assertEquals("rwx------", posixPerms(appDir), "repaired appDir must be 0700")
            assertEquals("rwx------", posixPerms(nodeData), "repaired node-data must be 0700")
            assertEquals("rw-------", posixPerms(dbFile), "repaired aux.db must be 0600")
            assertEquals("rw-------", posixPerms(walFile), "repaired aux.db-wal must be 0600")
            assertEquals("rw-------", posixPerms(shmFile), "repaired aux.db-shm must be 0600")
            assertEquals("rw-------", posixPerms(seedFile), "repaired seed.dat must be 0600")
            assertEquals("rw-r--r--", posixPerms(outsideFile), "symlink target outside appDir must not be modified")
        }
    }

    private fun supportsPosix(file: File): Boolean =
        Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java) != null

    private fun posixPerms(file: File): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
}
