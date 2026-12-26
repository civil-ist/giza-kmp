package mobi.giza.compose.security

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent

class DesktopStoragePermissionsJvmTest {

    private val createdRoots = mutableListOf<File>()

    private fun newTempRoot(): File =
        Files.createTempDirectory("giza-storage-perms-test").toFile().also { createdRoots += it }

    private fun runBoundedTest(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(30_000, block)
    }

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
            val walFile = File(appDir, "aux.db-wal")
            val shmFile = File(appDir, "aux.db-shm")
            assertTrue(dbFile.exists(), "aux.db should exist on disk")
            assertTrue(walFile.exists(), "aux.db-wal must be materialized after a committed write")
            assertTrue(shmFile.exists(), "aux.db-shm must be materialized after a committed write")

            if (supportsPosix(appDir)) {
                assertEquals("rwx------", posixPerms(appDir), "appDir must be 0700")
                assertEquals("rw-------", posixPerms(dbFile), "aux.db must be 0600")
                assertEquals("rw-------", posixPerms(walFile), "aux.db-wal must be 0600")
                assertEquals("rw-------", posixPerms(shmFile), "aux.db-shm must be 0600")
                val journalFile = File(appDir, "aux.db-journal")
                if (journalFile.exists()) {
                    assertEquals("rw-------", posixPerms(journalFile), "aux.db-journal must be 0600")
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `post-open permissive WAL and SHM sidecars are re-hardened on write without reopening`() = runBlocking {
        val root = newTempRoot()
        val appDir = File(root, "giza")
        val db = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = "1".repeat(64),
                    pubKey = "2".repeat(64),
                    kind = 1,
                    tags = emptyArray(),
                    content = "initial",
                    sig = "3".repeat(128),
                )
            )
            val walFile = File(appDir, "aux.db-wal")
            val shmFile = File(appDir, "aux.db-shm")
            assertTrue(walFile.exists(), "aux.db-wal must exist after first write")
            assertTrue(shmFile.exists(), "aux.db-shm must exist after first write")

            if (supportsPosix(appDir)) {
                // Simulate sidecars materialized or recreated under a permissive umask after open().
                Files.setPosixFilePermissions(walFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
                Files.setPosixFilePermissions(shmFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))

                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = "4".repeat(64),
                        pubKey = "5".repeat(64),
                        kind = 1,
                        tags = emptyArray(),
                        content = "second-write",
                        sig = "6".repeat(128),
                    )
                )

                assertEquals("rw-------", posixPerms(walFile), "aux.db-wal must be re-hardened to 0600 on write")
                assertEquals("rw-------", posixPerms(shmFile), "aux.db-shm must be re-hardened to 0600 on write")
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

    @Test
    fun `R13 - symlinked app directory, database file, or SQLite sidecar fails closed with SecurityException`() {
        val root = newTempRoot()
        val outsideDir = File(root, "outside-dir").apply { mkdirs() }
        val outsideDb = File(root, "outside.db").apply { writeText("keep-db") }
        val outsideWal = File(root, "outside.db-wal").apply { writeText("keep-wal") }
        if (supportsPosix(outsideDir)) {
            Files.setPosixFilePermissions(outsideDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.setPosixFilePermissions(outsideDb.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            Files.setPosixFilePermissions(outsideWal.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        }

        // 1. Symlinked application directory root must fail closed.
        val symlinkAppDir = File(root, "symlink-giza")
        Files.createSymbolicLink(symlinkAppDir.toPath(), outsideDir.toPath())
        assertFailsWith<SecurityException> {
            DesktopStoragePermissions.prepareApplicationDirectory(symlinkAppDir)
        }
        assertFailsWith<SecurityException> {
            PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(symlinkAppDir))
        }
        if (supportsPosix(outsideDir)) {
            assertEquals("rwxr-xr-x", posixPerms(outsideDir), "symlinked appDir target must not be modified")
        }

        // 2. Symlinked database file must fail closed.
        val appDirForDbLink = File(root, "giza-db-link").apply { mkdirs() }
        val symlinkDb = File(appDirForDbLink, "aux.db")
        Files.createSymbolicLink(symlinkDb.toPath(), outsideDb.toPath())
        assertFailsWith<SecurityException> {
            DesktopStoragePermissions.hardenDatabaseFiles(symlinkDb)
        }
        assertFailsWith<SecurityException> {
            PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDirForDbLink))
        }
        if (supportsPosix(outsideDb)) {
            assertEquals("rw-r--r--", posixPerms(outsideDb), "symlinked db target must not be modified")
        }

        // 3. Symlinked SQLite WAL sidecar must fail closed.
        val appDirForWalLink = File(root, "giza-wal-link").apply { mkdirs() }
        val realDb = File(appDirForWalLink, "aux.db").apply { writeText("db") }
        val symlinkWal = File(appDirForWalLink, "aux.db-wal")
        Files.createSymbolicLink(symlinkWal.toPath(), outsideWal.toPath())
        assertFailsWith<SecurityException> {
            DesktopStoragePermissions.hardenDatabaseFiles(realDb)
        }
        if (supportsPosix(outsideWal)) {
            assertEquals("rw-r--r--", posixPerms(outsideWal), "symlinked WAL target must not be modified")
        }
    }

    @Test
    fun `R13 - permission enforcement and fallback failures fail closed with SecurityException`() {
        val root = newTempRoot()
        val appDir = File(root, "giza-fail-closed")
        try {
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = { path, _ ->
                throw SecurityException("Simulated chmod failure on ${path.fileName}")
            }
            assertFailsWith<SecurityException> {
                DesktopStoragePermissions.prepareApplicationDirectory(appDir)
            }
            assertFailsWith<SecurityException> {
                PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir))
            }
        } finally {
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = null
        }

        // Fallback File.set* returning false (e.g. non-existent path) must fail closed.
        val missingFile = File(root, "does-not-exist.db")
        assertFailsWith<SecurityException> {
            DesktopStoragePermissions.enforceFallbackFilePermissions(missingFile, isDirectory = false)
        }
    }

    @Test
    fun `R13 - post-open SQLite write propagates permission failure and still hardens sidecars on SQL error`() = runBoundedTest {
        val root = newTempRoot()
        val appDir = File(root, "giza-post-open")
        val db = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            // Room's asynchronous invalidation refresh also uses the sole writer connection.
            // Observe its completion before enabling the fault so the refresh cannot fail and
            // strand the writer permit while the DAO write is waiting for it.
            val invalidation = async(start = CoroutineStart.UNDISPATCHED) {
                db.invalidationTracker.createFlow("NostrEvent", emitInitialState = false).first()
            }
            // 1. Seed initial write so aux.db-wal and aux.db-shm exist.
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = "a".repeat(64),
                    pubKey = "b".repeat(64),
                    kind = 1,
                    tags = emptyArray(),
                    content = "seed",
                    sig = "c".repeat(128),
                )
            )
            invalidation.await()
            val walFile = File(appDir, "aux.db-wal")
            val shmFile = File(appDir, "aux.db-shm")
            assertTrue(walFile.exists(), "aux.db-wal must exist after initial write")

            // 2. Post-open hardening failure must propagate SecurityException instead of failing open.
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = { path, _ ->
                throw SecurityException("Simulated post-open hardening failure on ${path.fileName}")
            }
            try {
                assertFailsWith<SecurityException> {
                    db.nostrEventDao().upsert(
                        NostrEvent(
                            id = "d".repeat(64),
                            pubKey = "b".repeat(64),
                            kind = 1,
                            tags = emptyArray(),
                            content = "must-fail-closed",
                            sig = "c".repeat(128),
                        )
                    )
                }
            } finally {
                DesktopStoragePermissions.permissionEnforcerOverrideForTest = null
            }

            // 3. Even when SQLite step() throws a SQL error, post-open hardening still runs in finally.
            if (supportsPosix(appDir)) {
                Files.setPosixFilePermissions(walFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
                Files.setPosixFilePermissions(shmFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))

                val rawDriver = mobi.giza.compose.database.builder.SecureDeleteDriver(
                    androidx.sqlite.driver.bundled.BundledSQLiteDriver()
                )
                val conn = rawDriver.open(File(appDir, "aux.db").absolutePath)
                try {
                    val stmt = conn.prepare("INSERT INTO NostrEvent(id) VALUES ('x')")
                    try {
                        assertFailsWith<Throwable> {
                            stmt.step()
                        }
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
                assertEquals("rw-------", posixPerms(walFile), "aux.db-wal must still be hardened when step() throws")
                assertEquals("rw-------", posixPerms(shmFile), "aux.db-shm must still be hardened when step() throws")
            }
        } finally {
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = null
            db.close()
        }
    }

    @Test
    fun `R13 - read-only SELECT after clean close and reopen hardens recreated WAL and SHM sidecars to 0600`() = runBlocking {
        val root = newTempRoot()
        val appDir = File(root, "giza-readonly-reopen")
        val walFile = File(appDir, "aux.db-wal")
        val shmFile = File(appDir, "aux.db-shm")

        // 1. Open, commit one write, and cleanly close so SQLite checkpoints and removes -wal/-shm.
        val db1 = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            db1.nostrEventDao().upsert(
                NostrEvent(
                    id = "9".repeat(64),
                    pubKey = "8".repeat(64),
                    kind = 1,
                    tags = emptyArray(),
                    content = "persisted-before-close",
                    sig = "7".repeat(128),
                )
            )
        } finally {
            db1.close()
        }
        // Ensure sidecars are absent before the read-only reopen (SQLite removes them on clean close).
        walFile.delete()
        shmFile.delete()

        // 2. Reopen and issue ONLY a read-only SELECT; SQLite recreates -wal and -shm on the read.
        val db2 = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            val found = db2.nostrEventDao().getNostrEventById("9".repeat(64))
            assertTrue(found != null, "Expected seeded row to be readable after reopen")
            assertTrue(walFile.exists(), "aux.db-wal must be materialized on read-only WAL reopen")
            assertTrue(shmFile.exists(), "aux.db-shm must be materialized on read-only WAL reopen")
            if (supportsPosix(appDir)) {
                assertEquals("rw-------", posixPerms(walFile), "recreated aux.db-wal must be 0600 after read-only SELECT")
                assertEquals("rw-------", posixPerms(shmFile), "recreated aux.db-shm must be 0600 after read-only SELECT")
            }
        } finally {
            db2.close()
        }
    }

    @Test
    fun `R13 - prepare-only and failing prepare harden recreated WAL and SHM sidecars immediately`() = runBlocking {
        val root = newTempRoot()
        val appDir = File(root, "giza-prepare-harden")
        val dbFile = File(appDir, "aux.db")
        val walFile = File(appDir, "aux.db-wal")
        val shmFile = File(appDir, "aux.db-shm")

        // Seed a WAL database and cleanly close so SQLite checkpoints and drops sidecars.
        val seeded = getRoomDatabase(PlatformDatabaseBuilder.getDatabaseBuilder(PlatformContext(appDir)))
        try {
            seeded.nostrEventDao().upsert(
                NostrEvent(
                    id = "6".repeat(64),
                    pubKey = "5".repeat(64),
                    kind = 1,
                    tags = emptyArray(),
                    content = "seed-for-prepare",
                    sig = "4".repeat(128),
                )
            )
        } finally {
            seeded.close()
        }

        val driver = mobi.giza.compose.database.builder.SecureDeleteDriver(
            androidx.sqlite.driver.bundled.BundledSQLiteDriver()
        )

        // 1. Valid unstepped SELECT prepare(): sidecars recreated by sqlite3_prepare_v2 must be 0600 BEFORE step()/close().
        walFile.delete()
        shmFile.delete()
        val conn1 = driver.open(dbFile.absolutePath)
        try {
            val stmt = conn1.prepare("SELECT id FROM NostrEvent LIMIT 1")
            try {
                assertTrue(walFile.exists(), "aux.db-wal should exist after prepare() on WAL DB")
                assertTrue(shmFile.exists(), "aux.db-shm should exist after prepare() on WAL DB")
                if (supportsPosix(appDir)) {
                    assertEquals("rw-------", posixPerms(walFile), "aux.db-wal must be 0600 immediately after prepare()")
                    assertEquals("rw-------", posixPerms(shmFile), "aux.db-shm must be 0600 immediately after prepare()")
                }
            } finally {
                stmt.close()
            }
        } finally {
            conn1.close()
        }

        // 2. Failing prepare(): SQLite exception propagates AND any sidecars materialized during prepare are 0600.
        walFile.delete()
        shmFile.delete()
        val conn2 = driver.open(dbFile.absolutePath)
        try {
            assertFailsWith<Throwable> {
                conn2.prepare("SELECT * FROM nonexistent_table_r13")
            }
            if (supportsPosix(appDir)) {
                if (walFile.exists()) {
                    assertEquals("rw-------", posixPerms(walFile), "aux.db-wal must be 0600 after failing prepare()")
                }
                if (shmFile.exists()) {
                    assertEquals("rw-------", posixPerms(shmFile), "aux.db-shm must be 0600 after failing prepare()")
                }
            }

            // 3. Failing prepare() + failing hardening preserves primary SQLite error with SecurityException suppressed.
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = { path, _ ->
                throw SecurityException("Simulated prepare hardening failure on ${path.fileName}")
            }
            try {
                val primary = assertFailsWith<Throwable> {
                    conn2.prepare("SELECT * FROM nonexistent_table_r13")
                }
                assertTrue(
                    primary.suppressed.any { it is SecurityException },
                    "Hardening failure after failing prepare() must be attached as suppressed exception",
                )
            } finally {
                DesktopStoragePermissions.permissionEnforcerOverrideForTest = null
            }
        } finally {
            DesktopStoragePermissions.permissionEnforcerOverrideForTest = null
            conn2.close()
        }
    }

    private fun supportsPosix(file: File): Boolean =
        Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java) != null

    private fun posixPerms(file: File): String =
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
}
