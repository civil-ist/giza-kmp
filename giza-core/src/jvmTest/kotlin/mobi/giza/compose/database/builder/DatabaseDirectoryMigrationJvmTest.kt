package mobi.giza.compose.database.builder

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseDirectoryMigrationJvmTest {

    private val createdRoots = mutableListOf<File>()

    private fun newTempRoot(): File =
        Files.createTempDirectory("giza-db-migration-test").toFile().also { createdRoots += it }

    @AfterTest
    fun cleanup() {
        createdRoots.forEach { it.deleteRecursively() }
        createdRoots.clear()
    }

    /**
     * Creates a real SQLite WAL database snapshot in [docsDir] whose committed table and row
     * reside strictly in `aux.db-wal` (not checkpointed into `aux.db`), mirroring what remains
     * on disk after an OS kill or crash.
     */
    private fun seedUncheckpointedWalDatabase(docsDir: File, rowValue: String) {
        val staging = File(newTempRoot(), "staging").apply { mkdirs() }
        val stagingDb = File(staging, "aux.db")
        val driver = BundledSQLiteDriver()
        val conn = driver.open(stagingDb.absolutePath)
        try {
            conn.execSQL("PRAGMA journal_mode = WAL")
            conn.execSQL("PRAGMA wal_autocheckpoint = 0")
            conn.execSQL("CREATE TABLE committed_state (id INTEGER PRIMARY KEY, secret TEXT NOT NULL)")
            conn.execSQL("INSERT INTO committed_state (id, secret) VALUES (1, '$rowValue')")

            // Copy aux.db, aux.db-wal, and aux.db-shm while the WAL is still uncheckpointed
            // (closing the last SQLite connection checkpoints and removes -wal/-shm).
            docsDir.mkdirs()
            for (suffix in listOf("", "-wal", "-shm")) {
                val src = File(stagingDb.path + suffix)
                assertTrue(src.exists(), "expected SQLite file aux.db$suffix to exist before close")
                Files.copy(
                    src.toPath(),
                    File(docsDir, "aux.db$suffix").toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            val walFile = File(docsDir, "aux.db-wal")
            assertTrue(walFile.length() > 0L, "aux.db-wal must hold uncheckpointed committed pages")
        } finally {
            conn.close()
        }

        // Sanity check: confirm that opening aux.db WITHOUT its -wal loses the committed table.
        val probeDir = File(newTempRoot(), "probe-without-wal").apply { mkdirs() }
        val isolatedDb = File(probeDir, "aux.db")
        Files.copy(File(docsDir, "aux.db").toPath(), isolatedDb.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val probeConn = driver.open(isolatedDb.absolutePath)
        try {
            val tableExists = probeConn.prepare(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='committed_state'"
            ).use { stmt -> stmt.step() }
            assertFalse(
                tableExists,
                "fixture must store committed_state strictly in aux.db-wal so WAL loss is detectable",
            )
        } finally {
            probeConn.close()
        }
    }

    private fun readCommittedSecret(dbPath: String): String? {
        val conn = BundledSQLiteDriver().open(dbPath)
        return try {
            val tableExists = conn.prepare(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='committed_state'"
            ).use { stmt -> stmt.step() }
            if (!tableExists) return null
            conn.prepare("SELECT secret FROM committed_state WHERE id = 1").use { stmt ->
                if (stmt.step()) stmt.getText(0) else null
            }
        } finally {
            conn.close()
        }
    }

    private fun realFileOps(): DatabaseDirectoryMigration.FileOps =
        object : DatabaseDirectoryMigration.FileOps {
            override fun exists(path: String): Boolean = File(path).exists()
            override fun move(srcPath: String, dstPath: String): Boolean =
                runCatching {
                    Files.move(File(srcPath).toPath(), File(dstPath).toPath())
                    true
                }.getOrDefault(false)
        }

    private class SimulatedCrashException : RuntimeException("simulated crash after partial move")

    @Test
    fun `normal migration moves sidecars before main db and preserves committed WAL state`() {
        val docs = File(newTempRoot(), "Documents")
        val dbDir = File(docs, "database").apply { mkdirs() }
        val expected = "frost-share-committed-in-wal"
        seedUncheckpointedWalDatabase(docs, expected)

        val moveOrder = mutableListOf<String>()
        val baseOps = realFileOps()
        val recordingOps = object : DatabaseDirectoryMigration.FileOps {
            override fun exists(path: String): Boolean = baseOps.exists(path)
            override fun move(srcPath: String, dstPath: String): Boolean {
                moveOrder += File(srcPath).name
                return baseOps.move(srcPath, dstPath)
            }
        }

        val resolved = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = File(docs, "aux.db").absolutePath,
            newDbPath = File(dbDir, "aux.db").absolutePath,
            ops = recordingOps,
        )

        assertEquals(File(dbDir, "aux.db").absolutePath, resolved)
        assertEquals(listOf("aux.db-wal", "aux.db-shm", "aux.db"), moveOrder)
        assertEquals(expected, readCommittedSecret(resolved))
    }

    @Test
    fun `restart after crash at every partial move preserves committed WAL state`() {
        // 1 = crash right after moving aux.db-wal
        // 2 = crash right after moving aux.db-wal and aux.db-shm
        // 3 = crash right after moving aux.db-wal, aux.db-shm, and aux.db
        for (crashAfterMoveCount in 1..3) {
            val docs = File(newTempRoot(), "Documents-crash-$crashAfterMoveCount")
            val dbDir = File(docs, "database").apply { mkdirs() }
            val expected = "committed-row-after-crash-$crashAfterMoveCount"
            seedUncheckpointedWalDatabase(docs, expected)

            val legacyDbPath = File(docs, "aux.db").absolutePath
            val newDbPath = File(dbDir, "aux.db").absolutePath
            val baseOps = realFileOps()

            var completedMoves = 0
            val crashingOps = object : DatabaseDirectoryMigration.FileOps {
                override fun exists(path: String): Boolean = baseOps.exists(path)
                override fun move(srcPath: String, dstPath: String): Boolean {
                    val ok = baseOps.move(srcPath, dstPath)
                    assertTrue(ok)
                    completedMoves++
                    if (completedMoves == crashAfterMoveCount) {
                        throw SimulatedCrashException()
                    }
                    return true
                }
            }

            assertFailsWith<SimulatedCrashException>(
                "expected simulated crash after move #$crashAfterMoveCount"
            ) {
                DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
                    legacyDbPath = legacyDbPath,
                    newDbPath = newDbPath,
                    ops = crashingOps,
                )
            }

            // Restart cleanly and run migration again before opening SQLite.
            val resolved = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
                legacyDbPath = legacyDbPath,
                newDbPath = newDbPath,
                ops = baseOps,
            )

            assertEquals(newDbPath, resolved)
            assertEquals(
                expected,
                readCommittedSecret(resolved),
                "committed WAL row must survive crash after move #$crashAfterMoveCount",
            )
        }
    }

    @Test
    fun `orphaned legacy WAL sidecar is recovered when main db is already at new path`() {
        val docs = File(newTempRoot(), "Documents-orphaned-wal")
        val dbDir = File(docs, "database").apply { mkdirs() }
        val expected = "orphaned-wal-recovery-secret"
        seedUncheckpointedWalDatabase(docs, expected)

        val legacyDb = File(docs, "aux.db")
        val newDb = File(dbDir, "aux.db")
        // Simulate a prior partial state where aux.db moved first and aux.db-wal stayed at legacy path.
        Files.move(legacyDb.toPath(), newDb.toPath())

        val resolved = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDb.absolutePath,
            newDbPath = newDb.absolutePath,
            ops = realFileOps(),
        )

        assertEquals(newDb.absolutePath, resolved)
        assertEquals(expected, readCommittedSecret(resolved))
    }

    @Test
    fun `failure moving main db after resuming from earlier WAL move rolls back all sidecars cleanly`() {
        val docs = File(newTempRoot(), "Documents-rollback-after-resume")
        val dbDir = File(docs, "database").apply { mkdirs() }
        val expected = "rollback-preserves-wal-secret"
        seedUncheckpointedWalDatabase(docs, expected)

        val legacyDbPath = File(docs, "aux.db").absolutePath
        val newDbPath = File(dbDir, "aux.db").absolutePath
        val baseOps = realFileOps()

        // First attempt moves aux.db-wal then crashes before moving aux.db-shm or aux.db.
        Files.move(File(legacyDbPath + "-wal").toPath(), File(newDbPath + "-wal").toPath())

        // Second attempt fails when trying to move aux.db itself; it must roll back BOTH
        // aux.db-shm (moved in run 2) AND aux.db-wal (moved in run 1) to legacyDbPath.
        val failMainDbMoveOps = object : DatabaseDirectoryMigration.FileOps {
            override fun exists(path: String): Boolean = baseOps.exists(path)
            override fun move(srcPath: String, dstPath: String): Boolean {
                if (srcPath == legacyDbPath && dstPath == newDbPath) return false
                return baseOps.move(srcPath, dstPath)
            }
        }

        val resolved = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDbPath,
            newDbPath = newDbPath,
            ops = failMainDbMoveOps,
        )

        assertEquals(legacyDbPath, resolved)
        assertTrue(File(legacyDbPath + "-wal").exists(), "aux.db-wal must be rolled back to legacy path")
        assertFalse(File(newDbPath + "-wal").exists(), "aux.db-wal must not remain orphaned in database/")
        assertEquals(expected, readCommittedSecret(resolved))
    }

    @Test
    fun `unrecoverable WAL rollback failure fails closed instead of opening legacy db without WAL`() {
        val docs = File(newTempRoot(), "Documents-fail-closed")
        val dbDir = File(docs, "database").apply { mkdirs() }
        seedUncheckpointedWalDatabase(docs, "must-not-be-silently-dropped")

        val legacyDbPath = File(docs, "aux.db").absolutePath
        val newDbPath = File(dbDir, "aux.db").absolutePath
        val baseOps = realFileOps()

        val failMainAndWalRollbackOps = object : DatabaseDirectoryMigration.FileOps {
            override fun exists(path: String): Boolean = baseOps.exists(path)
            override fun move(srcPath: String, dstPath: String): Boolean {
                if (srcPath == legacyDbPath && dstPath == newDbPath) return false
                if (srcPath == newDbPath + "-wal" && dstPath == legacyDbPath + "-wal") return false
                return baseOps.move(srcPath, dstPath)
            }
        }

        assertFailsWith<IllegalStateException> {
            DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
                legacyDbPath = legacyDbPath,
                newDbPath = newDbPath,
                ops = failMainAndWalRollbackOps,
            )
        }
    }

    @Test
    fun `aux-db-dek enc moves with aux db, rolls back on main db move failure, and sweeps when orphaned`() {
        val docs = File(newTempRoot(), "Documents-dek-migrate")
        val dbDir = File(docs, "database").apply { mkdirs() }
        seedUncheckpointedWalDatabase(docs, "dek-companion-secret")
        val legacyDek = File(docs, "aux-db-dek.enc").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val newDek = File(dbDir, "aux-db-dek.enc")

        val legacyDbPath = File(docs, "aux.db").absolutePath
        val newDbPath = File(dbDir, "aux.db").absolutePath
        val baseOps = realFileOps()

        // 1. Failure moving aux.db must roll back aux-db-dek.enc to the legacy directory.
        val failMainDbMove = object : DatabaseDirectoryMigration.FileOps {
            override fun exists(path: String): Boolean = baseOps.exists(path)
            override fun move(srcPath: String, dstPath: String): Boolean {
                if (srcPath == legacyDbPath && dstPath == newDbPath) return false
                return baseOps.move(srcPath, dstPath)
            }
        }
        val rolledBack = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDbPath,
            newDbPath = newDbPath,
            ops = failMainDbMove,
        )
        assertEquals(legacyDbPath, rolledBack)
        assertTrue(legacyDek.exists(), "aux-db-dek.enc must be rolled back to legacy directory")
        assertFalse(newDek.exists(), "aux-db-dek.enc must not stay stranded in database/ after rollback")

        // 2. Normal migration moves aux-db-dek.enc alongside aux.db*.
        val migrated = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDbPath,
            newDbPath = newDbPath,
            ops = baseOps,
        )
        assertEquals(newDbPath, migrated)
        assertTrue(newDek.exists(), "aux-db-dek.enc must move into database/ with aux.db")
        assertFalse(legacyDek.exists())

        // 3. Orphaned legacy aux-db-dek.enc is swept into database/ when aux.db is already migrated.
        Files.move(newDek.toPath(), legacyDek.toPath())
        val swept = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDbPath,
            newDbPath = newDbPath,
            ops = baseOps,
        )
        assertEquals(newDbPath, swept)
        assertTrue(newDek.exists(), "orphaned legacy aux-db-dek.enc must be swept into database/")
        assertFalse(legacyDek.exists())
    }
}
