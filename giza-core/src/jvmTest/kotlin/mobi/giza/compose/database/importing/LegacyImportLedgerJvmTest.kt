package mobi.giza.compose.database.importing

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.keyStoreEncryption
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The old database goes only after an import committed, a later launch opened and verified the
 * library database, and the old file is found gone (docs/giza-library.md, D11).
 */
class LegacyImportLedgerJvmTest {

    private val dir: File = Files.createTempDirectory("legacy-ledger-").toFile()
    private val oldFile = File(dir, "curare.db")
    private val source: SQLiteConnection = BundledSQLiteDriver().open(":memory:")

    @AfterTest
    fun cleanUp() {
        source.close()
        dir.deleteRecursively()
    }

    private fun inMemory(): GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    /** A one-row legacy database is enough: the ledger reads the record, not the rows. */
    private fun seedSource() {
        source.execSQL(
            "CREATE TABLE `Relay` (`publicKey` TEXT NOT NULL, `type` TEXT NOT NULL, `url` TEXT NOT NULL, " +
                "`read` INTEGER NOT NULL, `write` INTEGER NOT NULL, PRIMARY KEY(`publicKey`, `type`, `url`))",
        )
        source.execSQL("INSERT INTO `Relay` VALUES ('${"a".repeat(64)}', 'GENERAL', 'wss://relay.example', 1, 1)")
    }

    private val suffixes = listOf("", "-wal", "-shm", "-journal")

    private fun writeOldFiles() {
        for (suffix in suffixes) File(dir, "curare.db$suffix").writeText("old$suffix")
    }

    private fun assertOldFilesIntact() {
        for (suffix in suffixes) assertEquals("old$suffix", File(dir, "curare.db$suffix").readText(), "curare.db$suffix")
    }

    @Test
    fun `an import is retired only by a later launch, and only once its files are gone`(): Unit = runBlocking {
        seedSource()
        writeOldFiles()
        val database = inMemory()
        try {
            val importing = LegacyImportLedger(database, launch = "one", FileSystem.SYSTEM)
            assertEquals(LegacyImportLedger.State.NOT_IMPORTED, importing.onLaunch())

            LegacyImport(database, LegacyImportPlan.Default, launch = "one").run(source)

            // However often the importing launch asks, the old file stays.
            assertEquals(LegacyImportLedger.State.IMPORTED, importing.onLaunch())
            assertEquals(LegacyImportLedger.State.IMPORTED, importing.onLaunch())
            assertFailsWith<IllegalStateException> { importing.retire(oldFile.path) }
            assertTrue(oldFile.exists())

            val next = LegacyImportLedger(database, launch = "two", FileSystem.SYSTEM)
            assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, next.onLaunch())
            assertTrue(next.retire(oldFile.path))

            assertEquals(emptyList(), dir.list()!!.filter { it.startsWith("curare.db") }, "the old file or a sidecar survived")
            assertEquals(LegacyImportLedger.State.RETIRED, next.onLaunch())
        } finally {
            database.close()
        }
    }

    @Test
    fun `an old file that will not delete stays ready to retire`(): Unit = runBlocking {
        seedSource()
        writeOldFiles()
        val stuck = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun delete(path: Path, mustExist: Boolean) {
                if (path.name == "curare.db") throw IOException("locked")
                super.delete(path, mustExist)
            }
        }
        val database = inMemory()
        try {
            LegacyImport(database, LegacyImportPlan.Default, launch = "one").run(source)
            val next = LegacyImportLedger(database, launch = "two", stuck)

            assertFalse(next.retire(oldFile.path))

            // Not a sidecar touched while the main file survives: a -wal can hold rows it lacks.
            assertOldFilesIntact()
            assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, next.onLaunch())
            assertTrue(LegacyImportLedger(database, launch = "three", FileSystem.SYSTEM).retire(oldFile.path))
        } finally {
            database.close()
        }
    }

    /** A directory that cannot be read reports every file in it absent, on some platforms. That is not absence. */
    @Test
    fun `a file that cannot be seen is not taken for gone`(): Unit = runBlocking {
        seedSource()
        writeOldFiles()
        val blind = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun delete(path: Path, mustExist: Boolean) = Unit
            override fun metadataOrNull(path: Path): FileMetadata? = null
            override fun list(dir: Path): List<Path> = throw IOException("Permission denied")
        }
        val database = inMemory()
        try {
            LegacyImport(database, LegacyImportPlan.Default, launch = "one").run(source)

            assertFalse(LegacyImportLedger(database, launch = "two", blind).retire(oldFile.path))

            assertOldFilesIntact()
            assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, LegacyImportLedger(database, "two", blind).onLaunch())
        } finally {
            database.close()
        }
    }

    @Test
    fun `a retire cut short after the main file went finishes on the next launch`(): Unit = runBlocking {
        seedSource()
        writeOldFiles()
        val database = inMemory()
        try {
            LegacyImport(database, LegacyImportPlan.Default, launch = "one").run(source)
            // The process died after deleting the main file, before recording anything.
            oldFile.delete()
            val next = LegacyImportLedger(database, launch = "two", FileSystem.SYSTEM)
            assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, next.onLaunch())

            assertTrue(next.retire(oldFile.path))

            assertEquals(emptyList(), dir.list()!!.filter { it.startsWith("curare.db") })
            assertEquals(LegacyImportLedger.State.RETIRED, next.onLaunch())
        } finally {
            database.close()
        }
    }

    @Test
    fun `an old database whose whole folder is gone is retired`(): Unit = runBlocking {
        seedSource()
        val folder = File(dir, "old-data").apply { mkdirs() }
        val old = File(folder, "curare.db").apply { writeText("old") }
        val database = inMemory()
        try {
            LegacyImport(database, LegacyImportPlan.Default, launch = "one").run(source)
            folder.deleteRecursively()

            assertTrue(LegacyImportLedger(database, launch = "two", FileSystem.SYSTEM).retire(old.path))
            assertEquals(LegacyImportLedger.State.RETIRED, LegacyImportLedger(database, "two", FileSystem.SYSTEM).onLaunch())
        } finally {
            database.close()
        }
    }

    @Test
    fun `an import that fails leaves nothing recorded`(): Unit = runBlocking {
        seedSource()
        val database = inMemory()
        try {
            val failing = LegacyImport(database, LegacyImportPlan.Default, launch = "one").apply {
                afterStageForTest = { stage -> if (stage == "relays and settings") throw IllegalStateException("power cut") }
            }
            assertFailsWith<IllegalStateException> { failing.run(source) }

            assertEquals(LegacyImportLedger.State.NOT_IMPORTED, LegacyImportLedger(database, "two", FileSystem.SYSTEM).onLaunch())
        } finally {
            database.close()
        }
    }

    @Test
    fun `the library's own files are never retired, however the path is spelled`(): Unit = runBlocking {
        LegacyFixture.seedLegacy(source)
        withFileBackedDatabase { open, auxDb ->
            val first = open()
            try {
                LegacyImport(first, LegacyImportPlan.Default, launch = "one").run(source)
            } finally {
                first.close()
            }
            val reopened = open()
            try {
                val ledger = LegacyImportLedger(reopened, launch = "two", FileSystem.SYSTEM)
                // The same files through a link to their folder: only a canonical path sees through it.
                val link = File(dir, "link").toPath()
                Files.createSymbolicLink(link, auxDb.parentFile.toPath())
                val spellings = listOf("", "-wal", "-shm", "-journal").flatMap { suffix ->
                    listOf(auxDb.path + suffix, link.resolve(auxDb.name + suffix).toString())
                }
                for (path in spellings) {
                    assertFailsWith<IllegalArgumentException>(path) { ledger.retire(path) }
                }
                assertTrue(auxDb.exists())
            } finally {
                reopened.close()
            }
            // And it still opens with everything in it, after a restart.
            val restarted = open()
            try {
                assertEquals(
                    FrostSigningStage.COMPLETE,
                    restarted.frostSigningSessionDao().getSessionById("signed", LegacyFixture.user)!!.stage,
                )
                assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, LegacyImportLedger(restarted, "three", FileSystem.SYSTEM).onLaunch())
            } finally {
                restarted.close()
            }
        }
    }

    private suspend fun withFileBackedDatabase(block: suspend (open: () -> GizaDatabase, auxDb: File) -> Unit) {
        val keys = File(dir, "keys").apply { mkdirs() }
        val auxDb = File(keys, "aux.db")
        JvmKeyStore.unlock("legacy-ledger".toCharArray(), keys)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            block({
                getRoomDatabase(
                    builder = Room.databaseBuilder<GizaDatabase>(name = auxDb.absolutePath),
                    secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(keys.absolutePath.toPath()),
                )
            }, auxDb)
        } finally {
            JvmKeyStore.lock()
        }
    }

    /**
     * Room opens lazily, and the open is where the key, the state epoch and the FROST sessions are
     * checked. A launch whose library database fails that check must not get as far as deleting
     * the only other copy of the user's data.
     */
    @Test
    fun `a library database that fails its open-time check keeps the old file`(): Unit = runBlocking {
        LegacyFixture.seedLegacy(source)
        writeOldFiles()
        val keys = File(dir, "keys").apply { mkdirs() }
        val auxDb = File(keys, "aux.db")
        JvmKeyStore.unlock("legacy-ledger".toCharArray(), keys)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            fun open() = getRoomDatabase(
                builder = Room.databaseBuilder<GizaDatabase>(name = auxDb.absolutePath),
                secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(keys.absolutePath.toPath()),
            )
            val first = open()
            try {
                LegacyImport(first, LegacyImportPlan.Default, launch = "one").run(source)
            } finally {
                first.close()
            }

            // A signing session changed behind the library's back: its MAC no longer matches the ledger.
            BundledSQLiteDriver().open(auxDb.absolutePath).use {
                it.execSQL("UPDATE `FrostSigningSession` SET `signerId` = 2 WHERE `id` = 'signed'")
            }

            val reopened = open()
            try {
                val next = LegacyImportLedger(reopened, launch = "two", FileSystem.SYSTEM)
                assertFailsWith<Exception> { next.onLaunch() }
                assertFailsWith<Exception> { next.retire(oldFile.path) }
            } finally {
                reopened.close()
            }
            assertTrue(oldFile.exists(), "the old file went before the library database proved it opens")
        } finally {
            JvmKeyStore.lock()
        }
    }
}
