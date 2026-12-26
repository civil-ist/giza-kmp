package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
    fun `paging stops on an empty page, at the watermark, and when a page gets no further back`() {
        val first = GroupBackfill.firstPage(reconcile, watermark = Instant.fromEpochSeconds(1_700_001_000))
        assertNull(GroupBackfill.nextPage(first, emptyList()), "nothing returned")

        val since = assertNotNull(first.synchronizationFilters.single().since).epochSeconds
        assertNull(GroupBackfill.nextPage(first, listOf(since + 5, since)), "reached the watermark")

        val stuck = assertNotNull(GroupBackfill.nextPage(first, listOf(since + 50, since + 40)))
        assertNull(GroupBackfill.nextPage(stuck, listOf(since + 40, since + 40)), "nothing older than the last page")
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
}
