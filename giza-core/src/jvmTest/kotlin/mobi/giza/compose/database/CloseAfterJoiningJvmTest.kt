package mobi.giza.compose.database

import androidx.room3.Room
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.builder.getRoomDatabase

/**
 * The identity tests in giza-ui tore down with `scope.cancel(); db.close()` while the notary was
 * inside `retireSupersededBundles` on that scope. Cancelling does not stop a statement that is
 * already stepping, and `close()` does not wait for it, so now and then the bundled driver freed
 * the connection under `sqlite3VdbeExec` and the test JVM died with SIGSEGV.
 *
 * `closeAfterJoining` is the teardown they use now. Here the work on the scope cannot see the
 * cancellation until a gate opens, which is what a native step looks like from outside, and the
 * database must still be open when it does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CloseAfterJoiningJvmTest {

    @Test
    fun theDatabaseClosesOnlyAfterWorkOnTheScopeHasFinished() = runTest {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))

        val gate = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Result<Int>>()
        scope.launch {
            withContext(NonCancellable) {
                gate.await()
                retired.complete(runCatching { db.marmotKeyPackageBundleDao().retireSupersededBundles("ab".repeat(32)) })
            }
        }
        runCurrent()

        val closing = launch { db.closeAfterJoining(scope) }
        runCurrent()
        // `scope.cancel(); db.close()` would be done by now, with the work still to run.
        assertFalse(closing.isCompleted, "the database closed while work on the scope was still running")
        assertTrue(db.lifetime.isActive)

        gate.complete(Unit)
        closing.join()

        assertEquals(0, retired.await().getOrThrow(), "the retire ran against an open database")
        assertFalse(db.lifetime.isActive, "the database is closed once the scope has finished")
    }
}
