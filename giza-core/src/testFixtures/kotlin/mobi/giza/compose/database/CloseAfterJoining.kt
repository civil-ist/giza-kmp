package mobi.giza.compose.database

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job

/**
 * Cancels [scope], waits for what was running on it to finish, and only then closes the database.
 *
 * `scope.cancel(); db.close()` is a race. Cancellation is a request: a coroutine stepping a
 * statement in native SQLite cannot see it until the step returns, and `close()` does not wait
 * for it. The bundled driver then frees the connection under a running `sqlite3VdbeExec`, and
 * the test JVM dies with SIGSEGV. The notary is the case that did this: it calls
 * `retireSupersededBundles` in a transaction the moment it sees an identity, on the test's IO
 * scope.
 *
 * A teardown that cannot suspend calls this from `runBlocking`. That blocks on the join, not on
 * the clock.
 */
suspend fun GizaDatabase.closeAfterJoining(scope: CoroutineScope) {
    scope.coroutineContext.job.cancelAndJoin()
    close()
}
