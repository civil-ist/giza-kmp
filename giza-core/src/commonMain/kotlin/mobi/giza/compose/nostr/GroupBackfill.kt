package mobi.giza.compose.nostr

import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Catching up on a room's group events from a relay that will not reconcile.
 *
 * Coming back to the foreground, the app reconciles each relay's group events with
 * negentropy, because the live group subscription hands back only its newest 500
 * (`LiveSubscriptionManager`) and a member away for longer misses everything
 * older -- every signing proposal, in the round-robin regression's Variant F
 * (docs/frost-round-robin-fixes.md, F5). A relay without NIP-77 refuses that, and
 * group events used to get no fallback at all (010e3084), so on such a relay the
 * window was all a returning member ever saw.
 *
 * The fallback is a REQ, and a REQ alone does not answer the question either:
 * relays cap what one query returns (strfry at 500), newest first, which is the
 * same window again. So it pages backwards, each page's `until` the oldest second
 * the last one returned, and stops at a watermark.
 *
 * ### The watermark
 *
 * Group events are stamped with `TimeUtils.now()`, so "what was written while I was
 * away" is "what was written after the newest event I already held" -- unlike gift
 * wraps, whose timestamps are randomised two days back and which no watermark can
 * serve. *Already held* has to mean before this foreground began: the live
 * subscription opens alongside the catch-up and stores the newest events within
 * moments, and a watermark taken after that would sit above the whole gap. So it is
 * the newest group event saved before the reconciliation was queued, less a minute
 * for the race between the two, less [CLOCK_SLACK] for members whose clocks run
 * behind.
 *
 * A room this device holds no group events for has no watermark, and its first
 * backfill pages through the room's whole history. That is the cost 010e3084 was
 * avoiding, and it is paid once: the next one starts from what this one stored.
 */
object GroupBackfill {
    /** Its own purpose, so the sync pump knows to page it and nothing else. */
    const val PURPOSE = "mlsMessages-backfill"

    /** What a negentropy request for group events is queued under. */
    const val RECONCILE_PURPOSE = "mlsMessages"

    /** Asked for per page. A relay that caps lower pages just the same, in smaller steps. */
    const val PAGE_LIMIT = 500

    /** How far behind a member's clock may run and still have their events counted as new. */
    val CLOCK_SLACK = 10.minutes

    /**
     * How long before a reconciliation was queued an event must have been saved to
     * count as already held. Covers the live subscription storing the newest events
     * in the moments between this foreground starting and the request being written.
     */
    val SAVED_BEFORE_MARGIN = 1.minutes

    /** The groups a reconciliation for group events covers, from its `#h`. */
    fun groupIdsOf(request: NegentropySynchronizeRequest): List<String> =
        request.synchronizationFilter.tags?.get("h").orEmpty()

    /** Saved before this, and an event counts as held before [request] was queued. */
    fun savedBefore(request: NegentropySynchronizeRequest): Instant =
        request.createdAt - SAVED_BEFORE_MARGIN

    /**
     * The watermark for several groups in one filter: the oldest of their newest
     * events, so no group's gap is skipped for another's being shorter. Null when
     * any group has none, which pages that filter's whole history.
     */
    fun watermark(newestPerGroup: List<Instant?>): Instant? =
        if (newestPerGroup.isEmpty() || newestPerGroup.any { it == null }) null
        else newestPerGroup.filterNotNull().min()

    /** The first page of the REQ that stands in for [request], reaching back to [watermark]. */
    fun firstPage(request: NegentropySynchronizeRequest, watermark: Instant?): SynchronizeNostrEventRequest =
        SynchronizeNostrEventRequest(
            purpose = PURPOSE,
            relayURL = request.relayURL,
            level = request.level,
            ownerPublicKey = request.ownerPublicKey,
            synchronizationFilters = arrayOf(
                SynchronizationFilter(
                    kinds = request.synchronizationFilter.kinds,
                    tags = request.synchronizationFilter.tags,
                    since = watermark?.let { it - CLOCK_SLACK },
                    limit = PAGE_LIMIT,
                )
            ),
        )

    /**
     * The page after [page], given the `created_at` of every event it returned, or
     * null when there is nothing older left to ask for.
     *
     * The next `until` is the oldest second returned, not one before it: `until` is
     * inclusive, and a page the relay cut off part way through a second would
     * otherwise lose the rest of that second for good. Re-reading those events costs
     * a duplicate each, which the store drops. It also means a page never comes back
     * empty while there is anything at its `until`, so the stop is a page that got
     * no further back than the last one -- or one that reached the watermark.
     */
    fun nextPage(page: SynchronizeNostrEventRequest, received: List<Long>): SynchronizeNostrEventRequest? {
        if (page.purpose != PURPOSE || received.isEmpty()) return null
        val filter = page.synchronizationFilters.singleOrNull() ?: return null

        val oldest = Instant.fromEpochSeconds(received.min())

        val until = filter.until
        if (until != null && oldest >= until) return null

        val since = filter.since
        if (since != null && oldest <= since) return null

        return SynchronizeNostrEventRequest(
            purpose = PURPOSE,
            relayURL = page.relayURL,
            level = page.level,
            ownerPublicKey = page.ownerPublicKey,
            synchronizationFilters = arrayOf(filter.copy(until = oldest)),
        )
    }
}
