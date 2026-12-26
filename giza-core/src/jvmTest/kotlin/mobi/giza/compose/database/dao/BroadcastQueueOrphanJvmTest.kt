package mobi.giza.compose.database.dao

import androidx.room3.Room
import androidx.room3.useWriterConnection
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The broadcast pump's queries, read while a request's event is not in the table. Ported from
 * Curare's F8 (curated-kmp 2a43f170, docs/frost-round-robin-porting.md there).
 *
 * On Curare's desktop round-robin run the pump read a pending request without its event while the
 * coordinator sealed a signer set. The relation was non-null, so the read threw; the throw ended the
 * pump's `collect`; and nothing that device queued afterwards was published. How the read saw the
 * request alone is not settled -- the foreign key holds, which is why this test makes the orphan by
 * deleting the event with the check off. What is settled is that such a request has to wait for its
 * event rather than take the queue down.
 */
class BroadcastQueueOrphanJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    private val eventId = "ab".repeat(32)
    private val event = NostrEvent(id = eventId, pubKey = "cd".repeat(32), kind = 1059, tags = emptyArray(), content = "", sig = "ef".repeat(64))

    @AfterTest
    fun tearDown() = db.close()

    private suspend fun orphanedRequest() {
        db.nostrEventDao().upsert(event)
        db.broadcastNostrEventRequestDao().upsert(
            BroadcastNostrEventRequest(nostrEventId = eventId, relayURL = "ws://relay.e2e.test:7777/")
        )
        db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA foreign_keys = OFF") { it.step() }
            connection.usePrepared("DELETE FROM NostrEvent WHERE id = ?") { it.bindText(1, eventId); it.step() }
            connection.usePrepared("PRAGMA foreign_keys = ON") { it.step() }
        }
    }

    @Test
    fun `the pump's per-relay head waits for a request's event rather than throwing`() = runBlocking {
        orphanedRequest()

        val waiting = db.broadcastNostrEventRequestDao().observePendingBroadcastHeadPerRelay().first().single()
        assertEquals(eventId, waiting.broadcastNostrEventRequest.nostrEventId)
        assertNull(waiting.nostrEvent, "the request is there and its event is not")

        db.nostrEventDao().upsert(event)

        val ready = withTimeout(5_000) {
            db.broadcastNostrEventRequestDao().observePendingBroadcastHeadPerRelay()
                .first { heads -> heads.singleOrNull()?.nostrEvent != null }
                .single()
        }
        assertEquals(eventId, ready.nostrEvent?.id)
    }

    @Test
    fun `the oldest pending request is read the same way`() = runBlocking {
        orphanedRequest()

        val waiting = db.broadcastNostrEventRequestDao().observeBroadcastNostrEventRequestsByStatus("pending").first()
        assertEquals(eventId, waiting?.broadcastNostrEventRequest?.nostrEventId)
        assertNull(waiting?.nostrEvent)

        db.nostrEventDao().upsert(event)

        val ready = withTimeout(5_000) {
            db.broadcastNostrEventRequestDao().observeBroadcastNostrEventRequestsByStatus("pending")
                .filterNotNull().first { it.nostrEvent != null }
        }
        assertEquals(eventId, ready.nostrEvent?.id)
    }
}
