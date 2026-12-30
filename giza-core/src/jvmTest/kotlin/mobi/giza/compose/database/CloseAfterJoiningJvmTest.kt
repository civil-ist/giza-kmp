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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
 * `closeAfterJoining` is the teardown they use now, and `CoroutineScope.cancelAndJoin` is what a
 * test calls in its `finally` before `@AfterTest` closes the database. Here the work on the scope
 * cannot see the cancellation until a gate opens, which is what a native step looks like from
 * outside, and the database must still be open when it does. The first test is the old order,
 * reproduced: the work runs after the close.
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

    @Test
    fun cancelThenCloseLetsWorkOnTheScopeRunAgainstAClosedDatabase() = runTest {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val retired = retireBehind(gate, db, scope)

        scope.cancel()
        db.close()
        gate.complete(Unit)

        // In native SQLite this is the step a freed connection is pulled from under; here, with
        // the close already done, Room refuses it instead.
        assertTrue(retired.await().isFailure, "the old teardown closed before the work on its scope ran")
    }

    @Test
    fun cancelAndJoinWaitsForWorkOnTheScopeBeforeTheTestCloses() = runTest {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val retired = retireBehind(gate, db, scope)

        val closing = launch {
            scope.cancelAndJoin()
            db.close()
        }
        runCurrent()
        assertFalse(closing.isCompleted, "the join returned while work on the scope was still running")
        assertTrue(db.lifetime.isActive)

        gate.complete(Unit)
        closing.join()

        assertEquals(0, retired.await().getOrThrow(), "the retire ran against an open database")
        assertFalse(db.lifetime.isActive)
    }

    @Test
    fun aFinallyReachedByCancellationStillJoinsBeforeItCloses() = runTest {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val retired = retireBehind(gate, db, scope)

        // A test body that times out: its `finally` runs in a cancelled coroutine, where a plain
        // `join()` throws at once and the close that follows races the scope.
        val body = launch {
            try {
                awaitCancellation()
            } finally {
                scope.cancelAndJoin()
                db.close()
            }
        }
        runCurrent()
        body.cancel()
        runCurrent()
        assertFalse(body.isCompleted, "a cancelled finally skipped the join")
        assertTrue(db.lifetime.isActive)

        gate.complete(Unit)
        body.join()

        assertEquals(0, retired.await().getOrThrow(), "the retire ran against an open database")
        assertFalse(db.lifetime.isActive)
    }

    /** A real DAO call on [scope] that cannot see a cancellation until [gate] opens. */
    private fun TestScope.retireBehind(
        gate: CompletableDeferred<Unit>,
        db: GizaDatabase,
        scope: CoroutineScope,
    ): CompletableDeferred<Result<Int>> {
        val retired = CompletableDeferred<Result<Int>>()
        scope.launch {
            withContext(NonCancellable) {
                gate.await()
                retired.complete(runCatching { db.marmotKeyPackageBundleDao().retireSupersededBundles("ab".repeat(32)) })
            }
        }
        runCurrent()
        return retired
    }
}
