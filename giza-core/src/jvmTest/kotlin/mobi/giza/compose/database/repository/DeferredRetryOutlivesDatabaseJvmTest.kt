package mobi.giza.compose.database.repository

import androidx.room3.Room
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter

/**
 * The in-memory deferred-retry flusher runs on the repository's scope, and most tests hand the
 * repository a scope nobody cancels. When a test closed its database with a retry still queued,
 * the flusher went on querying the closed database -- every pass, for the rest of the test
 * process -- and the failure surfaced in whichever test happened to be running then.
 *
 * The retry belongs to the database it writes to, so it ends when that database closes,
 * whatever the scope the repository was given.
 */
class DeferredRetryOutlivesDatabaseJvmTest {
    // The scope tests have always passed: nothing ever cancels it.
    private val neverCancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() = neverCancelledScope.cancel()

    @Test
    fun aQueuedResetRetryStopsWhenItsDatabaseCloses() = runBlocking {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val repo = DatabaseNostrRepository(db, neverCancelledScope)
        val request = SynchronizeNostrEventRequest(
            id = "deferred-retry-outlives-database",
            purpose = "test",
            status = "sent",
            relayURL = "wss://relay.example",
            level = 0,
            synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf("a".repeat(64)))),
        )
        db.synchronizeNostrEventRequestDao().insert(listOf(request))

        // Every reset fails, so the request stays in the in-memory retry queue and the
        // flusher keeps going round. No backoff, so it goes round as fast as it can.
        // The first reset is the call below; every one after it is the flusher's.
        val resets = AtomicInteger(0)
        val flusherWentRound = CompletableDeferred<Unit>()
        repo.deferredInMemoryRetryDelayForTest = { Duration.ZERO }
        repo.beforeDeferredSyncResetHookForTest = {
            if (resets.incrementAndGet() > 1) flusherWentRound.complete(Unit)
            error("reset outage")
        }

        repo.resetSentSynchronizeNostrEventRequestToPending(request)
        val flusher = assertNotNull(repo.deferredRetryFlusherJobForTest, "the failed reset queues a retry")

        // The flusher has reached the database at least once, so it is mid-loop, not just queued.
        // The bound is only for a broken build; a working one passes the first time round.
        assertNotNull(withTimeoutOrNull(10.seconds) { flusherWentRound.await() })

        db.close()

        // Joining, not sleeping: a flusher that stops with its database completes at once.
        // Before the fix it never completed, and kept querying the closed database.
        assertNotNull(
            withTimeoutOrNull(10.seconds) { flusher.join() },
            "the deferred retry is still running against a closed database",
        )
        assertNull(repo.deferredRetryFlusherJobForTest)
    }

    @Test
    fun aRetryQueuedAfterTheDatabaseClosedNeverStarts() = runBlocking {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val repo = DatabaseNostrRepository(db, neverCancelledScope)
        val request = SynchronizeNostrEventRequest(
            id = "retry-queued-after-close",
            purpose = "test",
            status = "sent",
            relayURL = "wss://relay.example",
            level = 0,
            synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf("b".repeat(64)))),
        )
        db.synchronizeNostrEventRequestDao().insert(listOf(request))
        db.close()

        // The reset fails because the database is closed, which is what queues an in-memory
        // retry in the first place -- and there is nothing for that retry to do.
        repo.resetSentSynchronizeNostrEventRequestToPending(request)

        assertNull(repo.deferredRetryFlusherJobForTest, "a retry started against a closed database")
    }
}
