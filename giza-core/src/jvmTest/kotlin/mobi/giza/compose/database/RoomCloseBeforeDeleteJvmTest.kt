package mobi.giza.compose.database

import androidx.room3.Room
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.builder.SecureDeleteDriver
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A test that deletes a file-backed database's directory has to close the database first.
 *
 * Every write Room makes ends by queueing an invalidation refresh on the database's own scope. The
 * refresh opens a transaction, and [SecureDeleteDriver] hardens the database's files on each
 * statement -- which, with the directory gone, means creating it again, or, when the refresh lands
 * halfway through `deleteRecursively`, a `NoSuchFileException` thrown into whichever `runTest`
 * comes next. Room's `close()` cancels a refresh still queued and waits out one already running
 * (its CloseBarrier), so close-then-delete leaves nothing behind.
 *
 * The database's queries run on a test dispatcher here, so the refresh stays queued until the test
 * lets it run and the race becomes an order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomCloseBeforeDeleteJvmTest {

    private val root: File = Files.createTempDirectory("room-close-before-delete").toFile()
    private val directory: File = File(root, "device").apply { mkdirs() }

    @AfterTest
    fun removeRoot() {
        root.deleteRecursively()
    }

    private fun TestScope.open(): GizaDatabase =
        Room.databaseBuilder<GizaDatabase>(name = File(directory, "aux.db").absolutePath)
            .setDriver(SecureDeleteDriver(BundledSQLiteDriver()))
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler))
            .build()

    /** A write, which leaves Room's refresh queued behind it. */
    private suspend fun write(db: GizaDatabase) {
        db.useWriterConnection { it.usePrepared("CREATE TABLE IF NOT EXISTS probe(x)") { s -> s.step() } }
    }

    @Test
    fun aRefreshQueuedOnAnOpenDatabaseRecreatesItsDeletedDirectory() = runTest {
        val db = open()
        write(db)
        directory.deleteRecursively()
        assertFalse(directory.exists())

        advanceUntilIdle()

        assertTrue(
            File(directory, "aux.db").exists(),
            "the hazard this guards against: the refresh's commit hardened files into the deleted directory",
        )
        db.close()
    }

    @Test
    fun closingFirstLeavesTheDeletedDirectoryGone() = runTest {
        val db = open()
        write(db)
        db.close()
        directory.deleteRecursively()

        advanceUntilIdle()

        assertFalse(directory.exists(), "a closed database must not touch its directory again")
    }
}
