package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The fallback that catches a returning member up on a relay without NIP-77 -- F5 in
 * docs/frost-round-robin-fixes.md. The rules here are the whole of it; the sync pump
 * only hands each page's `created_at`s back in and queues what comes out.
 */
class GroupBackfillTest {

    private val reconcile = NegentropySynchronizeRequest(
        id = "reconcile",
        purpose = GroupBackfill.RECONCILE_PURPOSE,
        relayURL = "wss://relay.example/",
        level = 0,
        synchronizationFilter = SynchronizationFilter(
            kinds = arrayOf(GroupEvent.KIND),
            tags = mapOf("h" to listOf("group-a", "group-b")),
        ),
        ownerPublicKey = "a".repeat(64),
        createdAt = Instant.fromEpochSeconds(1_800_000_000),
    )

    // ---- The watermark ---------------------------------------------------

    @Test
    fun `the watermark is the oldest of the groups' newest events`() {
        val older = Instant.fromEpochSeconds(1_700_000_000)
        val newer = Instant.fromEpochSeconds(1_700_000_500)

        assertEquals(older, GroupBackfill.watermark(listOf(newer, older)))
    }

    @Test
    fun `a group with nothing held pages the whole history`() {
        assertNull(GroupBackfill.watermark(listOf(Instant.fromEpochSeconds(1_700_000_000), null)))
        assertNull(GroupBackfill.watermark(emptyList()))
    }

    @Test
    fun `only what was saved before the reconciliation was queued counts as held`() {
        assertEquals(reconcile.createdAt - GroupBackfill.SAVED_BEFORE_MARGIN, GroupBackfill.savedBefore(reconcile))
        assertEquals(listOf("group-a", "group-b"), GroupBackfill.groupIdsOf(reconcile))
    }

    // ---- The first page --------------------------------------------------

    @Test
    fun `the first page asks for the same groups, back to the watermark less the clock slack`() {
        val watermark = Instant.fromEpochSeconds(1_700_000_000)
        val page = GroupBackfill.firstPage(reconcile, watermark)

        assertEquals(GroupBackfill.PURPOSE, page.purpose)
        assertEquals(reconcile.relayURL, page.relayURL)
        assertEquals(reconcile.ownerPublicKey, page.ownerPublicKey)

        val filter = page.synchronizationFilters.single()
        assertEquals(listOf(GroupEvent.KIND), filter.kinds?.toList())
        assertEquals(reconcile.synchronizationFilter.tags, filter.tags)
        assertEquals(watermark - GroupBackfill.CLOCK_SLACK, filter.since)
        assertNull(filter.until, "the first page starts from now")
        assertEquals(GroupBackfill.PAGE_LIMIT, filter.limit)
    }

    @Test
    fun `with no watermark the first page has no since`() {
        assertNull(GroupBackfill.firstPage(reconcile, watermark = null).synchronizationFilters.single().since)
    }

    // ---- Paging ----------------------------------------------------------

    @Test
    fun `the next page starts at the oldest second the last one returned`() {
        val first = GroupBackfill.firstPage(reconcile, watermark = null)
        val next = assertNotNull(GroupBackfill.nextPage(first, listOf(1_700_000_300, 1_700_000_100, 1_700_000_200)))

        assertEquals(Instant.fromEpochSeconds(1_700_000_100), next.synchronizationFilters.single().until)
        assertEquals(GroupBackfill.PURPOSE, next.purpose)
    }

    @Test
    fun `paging stops on an empty page and at the watermark`() {
        val first = GroupBackfill.firstPage(reconcile, watermark = Instant.fromEpochSeconds(1_700_001_000))
        assertNull(GroupBackfill.nextPage(first, emptyList()), "nothing returned")

        val since = assertNotNull(first.synchronizationFilters.single().since).epochSeconds
        assertNull(GroupBackfill.nextPage(first, listOf(since + 5, since)), "reached the watermark")
    }

    /**
     * A page that gets no further back holds only its `until` second, and asking up to it again
     * hands the same events back. It used to end the backfill there, with whatever that second held
     * past the relay's cap and everything older unfetched. The next page asks up to the second
     * before, and the second itself is reconciled; where nothing older is left, that page comes back
     * empty and paging stops as above.
     */
    @Test
    fun `a page that gets no further back pages on from the second before, and reconciles its own`() {
        val first = GroupBackfill.firstPage(reconcile, watermark = Instant.fromEpochSeconds(1_700_001_000))
        val since = assertNotNull(first.synchronizationFilters.single().since).epochSeconds

        val stuck = assertNotNull(GroupBackfill.nextPage(first, listOf(since + 50, since + 40)))
        val below = assertNotNull(GroupBackfill.nextPage(stuck, listOf(since + 40, since + 40)))
        assertEquals(Instant.fromEpochSeconds(since + 39), below.synchronizationFilters.single().until)
        assertNotNull(GroupBackfill.sameSecondReconciliation(stuck, listOf(since + 40, since + 40)))
        assertNull(GroupBackfill.nextPage(below, emptyList()), "nothing older than the stuck second")

        val atWatermark = stuck.copy(synchronizationFilters = arrayOf(stuck.synchronizationFilters.single().copy(until = Instant.fromEpochSeconds(since))))
        assertNull(GroupBackfill.nextPage(atWatermark, listOf(since)), "no second before the watermark to page to")
    }

    @Test
    fun `only a backfill is paged`() {
        val other = SynchronizeNostrEventRequest(
            purpose = GroupBackfill.RECONCILE_PURPOSE,
            relayURL = "wss://relay.example/",
            level = 0,
            synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf("e".repeat(64)))),
        )
        assertNull(GroupBackfill.nextPage(other, listOf(1_700_000_000)))
    }

    /**
     * The property: against a relay that caps every answer, newest first, the pages
     * between them reach every event above the watermark and then stop. The cap is
     * smaller than the gap, and eight events share one second across a page boundary,
     * which is where an `until` of one second earlier would have lost some.
     */
    @Test
    fun `against a capped relay the pages reach every event above the watermark, and stop`() {
        val cap = 100
        val held = (0 until 40).map { 1_700_000_000L + it }               // before the member left
        val gap = (0 until 310).map { 1_700_010_000L + it / 3 } +          // while they were away
            List(8) { 1_700_010_250L }                                     // a burst in one second
        val relay = (held + gap).withIndex().map { (index, at) -> index to at }

        fun answer(filter: SynchronizationFilter): List<Pair<Int, Long>> = relay
            .filter { (_, at) -> filter.since?.let { at >= it.epochSeconds } ?: true }
            .filter { (_, at) -> filter.until?.let { at <= it.epochSeconds } ?: true }
            .sortedByDescending { (_, at) -> at }
            .take(cap)

        val watermark = Instant.fromEpochSeconds(held.max())
        var page: SynchronizeNostrEventRequest? = GroupBackfill.firstPage(reconcile, watermark)
        val fetched = mutableSetOf<Int>()
        var pages = 0

        while (page != null) {
            check(++pages < 50) { "paging did not stop" }
            val returned = answer(page.synchronizationFilters.single())
            fetched += returned.map { it.first }
            page = GroupBackfill.nextPage(page, returned.map { it.second })
        }

        val gapIndexes = relay.filter { (_, at) -> at > watermark.epochSeconds }.map { it.first }.toSet()
        assertTrue(fetched.containsAll(gapIndexes), "every event written while away; missing ${gapIndexes - fetched}")
        assertTrue(pages <= 6, "$pages pages for ${gap.size} events at $cap a page")
    }

    // ---- Resync ----------------------------------------------------------

    @Test
    fun `a resync asks each relay for the room's whole history, under every address it has had`() {
        val requests = GroupBackfill.resyncRequests(
            routingIds = listOf("route-2", "route-1", "route-2"),
            relayURLs = listOf("wss://one.example/", "wss://two.example/"),
            ownerPublicKey = "a".repeat(64),
        )

        assertEquals(listOf("wss://one.example/", "wss://two.example/"), requests.map { it.relayURL })
        requests.forEach { request ->
            assertEquals(GroupBackfill.RESYNC_PURPOSE, request.purpose)
            assertEquals("a".repeat(64), request.ownerPublicKey)
            val filter = request.synchronizationFilter
            assertEquals(listOf(GroupEvent.KIND), filter.kinds?.toList())
            assertEquals(mapOf("h" to listOf("route-1", "route-2")), filter.tags)
            assertNull(filter.since, "no watermark: the watermark is what an interrupted backfill leaves too high")
            assertNull(filter.limit)
        }
        assertEquals(2, requests.map { it.id }.toSet().size, "one row per relay")
    }

    @Test
    fun `a resync's pages stay its own, all the way back`() {
        val resync = GroupBackfill.resyncRequests(listOf("route-1"), listOf("wss://one.example/"), null).single()
        val first = GroupBackfill.firstPage(resync, watermark = null)
        assertEquals(GroupBackfill.RESYNC_PURPOSE, first.purpose)
        assertNull(first.synchronizationFilters.single().since)

        val next = assertNotNull(GroupBackfill.nextPage(first, listOf(1_700_000_100, 1_700_000_050)))
        assertEquals(GroupBackfill.RESYNC_PURPOSE, next.purpose)
    }

    @Test
    fun `a fetch by id is never paged, whatever it was queued under`() {
        val byId = SynchronizeNostrEventRequest(
            purpose = GroupBackfill.RESYNC_PURPOSE,
            relayURL = "wss://relay.example/",
            level = 0,
            synchronizationFilters = arrayOf(SynchronizationFilter(ids = arrayOf("e".repeat(64)))),
        )
        assertNull(GroupBackfill.nextPage(byId, listOf(1_700_000_000)))
    }

    // ---- Waiting for a resync to go quiet ----------------------------------

    @Test
    fun `a resync is done once nothing is waiting and nothing has arrived for the quiet period`() = runTest {
        val outstanding = MutableStateFlow(2)
        val stored = MutableStateFlow(10)
        val done = async { GroupBackfill.awaitQuiet(outstanding, stored, quiet = 8.seconds, timeout = 3.minutes) }

        advanceTimeBy(20.seconds); runCurrent()
        assertFalse(done.isCompleted, "requests still waiting to go out")

        outstanding.value = 0
        advanceTimeBy(5.seconds); runCurrent()
        stored.value = 25                      // events still arriving
        advanceTimeBy(5.seconds); runCurrent()
        assertFalse(done.isCompleted, "an arrival starts the quiet period again")

        advanceTimeBy(4.seconds); runCurrent()
        assertTrue(done.await())
    }

    @Test
    fun `a resync that never goes quiet stops waiting at the timeout`() = runTest {
        val done = async {
            GroupBackfill.awaitQuiet(MutableStateFlow(1), MutableStateFlow(0), quiet = 8.seconds, timeout = 1.minutes)
        }

        advanceTimeBy(61.seconds); runCurrent()
        assertFalse(done.await())
    }
}
