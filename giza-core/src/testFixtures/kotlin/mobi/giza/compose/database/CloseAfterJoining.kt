package mobi.giza.compose.database

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * Cancels [scopes], waits for what was running on them to finish, and only then closes the
 * database.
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
suspend fun GizaDatabase.closeAfterJoining(vararg scopes: CoroutineScope) {
    scopes.forEach { it.cancelAndJoin() }
    close()
}

/**
 * Cancels this scope and waits for what was running on it to finish: `scope.cancel()` for a test
 * that goes on to close, or let `@AfterTest` close, a database the scope's work was using.
 *
 * The join runs [NonCancellable], so a `finally` reached because the test failed or timed out
 * still waits rather than skipping the join and racing the close that follows.
 */
suspend fun CoroutineScope.cancelAndJoin() {
    val job = this.coroutineContext.job
    withContext(NonCancellable) { job.cancelAndJoin() }
}
