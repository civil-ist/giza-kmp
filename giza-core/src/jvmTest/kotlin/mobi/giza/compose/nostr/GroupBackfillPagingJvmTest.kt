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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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
        dao.insertIfAbsent(listOf(assertNotNull(GroupBackfill.nextPage(page(), received))))
        dao.insertIfAbsent(listOf(assertNotNull(GroupBackfill.nextPage(page(), received))))

        assertEquals(1, dao.observeSynchronizeNostrEventRequestByPurposeAndStatusCount(GroupBackfill.PURPOSE, listOf("pending")).first())
    }

    private fun reconciliation(id: String) = mobi.giza.compose.database.model.NegentropySynchronizeRequest(
        id = id,
        purpose = GroupBackfill.RECONCILE_PURPOSE,
        relayURL = "wss://relay.example",
        level = 0,
        synchronizationFilter = SynchronizationFilter(kinds = arrayOf(GroupEvent.KIND), tags = mapOf("h" to listOf("a".repeat(64)))),
    )

    /**
     * One exchange can fall back twice: a NOTICE saying negentropy is disabled, then the CLOSED that
     * follows it. Each started a chain of its own, paging the same history twice over.
     */
    @Test
    fun `a reconciliation that falls back twice starts one chain`() = runBlocking {
        val watermark = Instant.fromEpochSeconds(1_700_000_000)
        val first = GroupBackfill.firstPage(reconciliation("neg-1"), watermark)
        val again = GroupBackfill.firstPage(reconciliation("neg-1"), watermark)
        val other = GroupBackfill.firstPage(reconciliation("neg-2"), watermark)

        assertEquals(first.id, again.id)
        assertNotEquals(first.id, other.id)

        val dao = db.synchronizeNostrEventRequestDao()
        dao.insertIfAbsent(listOf(first))
        dao.insertIfAbsent(listOf(again))
        assertEquals(1, dao.observeSynchronizeNostrEventRequestByPurposeAndStatusCount(GroupBackfill.PURPOSE, listOf("pending")).first())
    }

    // ---- A relay that caps what one REQ returns -------------------------------------

    private data class Stored(val id: String, val createdAt: Long)

    /**
     * A relay holding [events] that hands back at most [cap] per REQ, newest first, and reconciles a
     * filter in full when [reconciles] -- a relay that speaks NIP-77 for a narrow window, or not at all.
     */
    private class CappedRelay(val events: List<Stored>, val cap: Int, val reconciles: Boolean) {
        private fun matching(filter: SynchronizationFilter) = events.filter { event ->
            (filter.since == null || event.createdAt >= filter.since!!.epochSeconds) &&
                (filter.until == null || event.createdAt <= filter.until!!.epochSeconds)
        }

        fun req(filter: SynchronizationFilter): List<Stored> =
            matching(filter)
                .sortedWith(compareByDescending<Stored> { it.createdAt }.thenByDescending { it.id })
                .take(minOf(cap, filter.limit ?: cap))

        fun reconcile(filter: SynchronizationFilter): List<Stored>? = if (reconciles) matching(filter) else null
    }

    /** Runs a backfill against [relay] the way the sync pump does, and returns every id it fetched. */
    private fun backfill(relay: CappedRelay): Set<String> {
        val fetched = mutableSetOf<String>()
        val pages = ArrayDeque(listOf(page()))
        var steps = 0
        while (pages.isNotEmpty()) {
            check(steps++ < 10_000) { "the backfill never stopped" }
            val page = pages.removeFirst()
            val got = relay.req(page.synchronizationFilters.single())
            fetched += got.map { it.id }
            val received = got.map { it.createdAt }
            GroupBackfill.sameSecondReconciliation(page, received)?.let { reconciliation ->
                relay.reconcile(reconciliation.synchronizationFilter)?.let { all -> fetched += all.map { it.id } }
            }
            GroupBackfill.nextPage(page, received)?.let(pages::addLast)
        }
        return fetched
    }

    private val crowded = 1_700_005_000L
    private val newer = (1..50).map { Stored("newer-$it", crowded + it) }
    private val cohort = (1..501).map { Stored("cohort-${it.toString().padStart(3, '0')}", crowded) }
    private val older = (1..300).map { Stored("older-$it", crowded - it) }
    private val history = newer + cohort + older

    /**
     * More events in one second than a page holds. Paging by `until` alone cannot get past that
     * second -- an inclusive `until` hands the same capped cohort back -- and stopped there, with the
     * rest of the second and everything older unfetched (pr-kimi's probe: 501 in one second, 500
     * fetched).
     */
    @Test
    fun `a second holding more than a page is reconciled, and the history under it still pages`() {
        val fetched = backfill(CappedRelay(history, cap = GroupBackfill.PAGE_LIMIT, reconciles = true))

        assertEquals(history.map { it.id }.toSet(), fetched)
    }

    /**
     * Where the relay will not reconcile even one second, what a REQ cannot reach in that second
     * stays out of reach -- and nothing older is lost with it.
     */
    @Test
    fun `on a relay that will not reconcile, the history under a crowded second still pages`() {
        val fetched = backfill(CappedRelay(history, cap = GroupBackfill.PAGE_LIMIT, reconciles = false))

        assertTrue(fetched.containsAll((newer + older).map { it.id }), "everything older than the crowded second")
        assertEquals(GroupBackfill.PAGE_LIMIT, fetched.count { it.startsWith("cohort-") })
    }

    @Test
    fun `the crowded second is reconciled on its own`() {
        val stuck = page().let { it.copy(synchronizationFilters = arrayOf(it.synchronizationFilters.single().copy(until = Instant.fromEpochSeconds(crowded)))) }
        val reconciliation = assertNotNull(GroupBackfill.sameSecondReconciliation(stuck, List(500) { crowded }))
        val filter = reconciliation.synchronizationFilter

        assertEquals(Instant.fromEpochSeconds(crowded), filter.since)
        assertEquals(Instant.fromEpochSeconds(crowded), filter.until)
        assertEquals(null, filter.limit)
        assertEquals(stuck.relayURL, reconciliation.relayURL)
        assertEquals(GroupBackfill.SAME_SECOND_PURPOSE, reconciliation.purpose)
    }
}
