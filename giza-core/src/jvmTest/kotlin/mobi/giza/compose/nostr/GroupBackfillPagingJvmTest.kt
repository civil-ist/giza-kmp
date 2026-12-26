package mobi.giza.compose.nostr

import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.time.Instant

/**
 * A backfill page that runs twice queues one next page, not two. A page runs again when its
 * completion is not recorded -- the app killed between queueing the next page and marking this one
 * done, or a completion reset to pending -- and each run used to queue a next page under a fresh id,
 * so the chain doubled at every page below.
 */
class GroupBackfillPagingJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private fun page(id: String = "page-1") = SynchronizeNostrEventRequest(
        id = id,
        purpose = GroupBackfill.PURPOSE,
        relayURL = "wss://relay.example",
        level = 0,
        synchronizationFilters = arrayOf(
            SynchronizationFilter(
                kinds = arrayOf(GroupEvent.KIND),
                tags = mapOf("h" to listOf("a".repeat(64))),
                since = Instant.fromEpochSeconds(1_700_000_000),
                limit = GroupBackfill.PAGE_LIMIT,
            )
        ),
    )

    private val received = listOf(1_700_000_900L, 1_700_000_500L, 1_700_000_700L)

    @Test
    fun `a page run twice asks for the same next page`() {
        val first = assertNotNull(GroupBackfill.nextPage(page(), received))
        val again = assertNotNull(GroupBackfill.nextPage(page(), received))

        assertEquals(first.id, again.id)
        assertEquals(Instant.fromEpochSeconds(1_700_000_500), first.synchronizationFilters.single().until)
    }

    /** A later resync starts from a page of its own, so its chain is not taken for this one. */
    @Test
    fun `another page with the same filter asks for a next page of its own`() {
        val first = assertNotNull(GroupBackfill.nextPage(page("page-1"), received))
        val other = assertNotNull(GroupBackfill.nextPage(page("page-2"), received))

        assertNotEquals(first.id, other.id)
    }

    @Test
    fun `the queue holds the second run's next page once`() = runBlocking {
        val dao = db.synchronizeNostrEventRequestDao()
        dao.insert(listOf(assertNotNull(GroupBackfill.nextPage(page(), received))))

        assertFailsWith<Exception> {
            dao.insert(listOf(assertNotNull(GroupBackfill.nextPage(page(), received))))
        }
        assertEquals(1, dao.observeSynchronizeNostrEventRequestByPurposeAndStatusCount(GroupBackfill.PURPOSE, listOf("pending")).first())
    }
}
