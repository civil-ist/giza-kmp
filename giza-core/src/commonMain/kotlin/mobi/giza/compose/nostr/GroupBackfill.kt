package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.network.serialization.encodeToJsonString
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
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
 *
 * ### Resync
 *
 * A backfill killed between two pages is not resumed, and the next one's watermark
 * is the top of what the live window stored, so the rest of that gap would stay
 * unfetched. The room details' *Resync events* is for that: it asks every relay for
 * the room's whole group history with no watermark -- reconciled where a relay
 * speaks NIP-77, and paged all the way back where it does not.
 */
object GroupBackfill {
    /** Its own purpose, so the sync pump knows to page it and nothing else. */
    const val PURPOSE = "mlsMessages-backfill"

    /** What a negentropy request for group events is queued under. */
    const val RECONCILE_PURPOSE = "mlsMessages"

    /**
     * A resync, and everything it leads to: its reconciliations, the fetches they
     * queue, and its pages where a relay will not reconcile. One purpose for all of
     * them, so the button can tell when the queue has nothing of its left.
     */
    const val RESYNC_PURPOSE = "mlsMessages-resync"

    /** The purposes whose REQs page backwards. */
    private val PAGED = setOf(PURPOSE, RESYNC_PURPOSE)

    /** How long nothing may be queued or arrive before a resync counts as finished. */
    val RESYNC_QUIET = 8.seconds

    /** How long the button waits at most; the queue carries on without it. */
    val RESYNC_TIMEOUT = 3.minutes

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

    /**
     * The first page of the REQ that stands in for [request], reaching back to
     * [watermark]. A resync's keeps its purpose, so its pages count as its own.
     */
    fun firstPage(request: NegentropySynchronizeRequest, watermark: Instant?): SynchronizeNostrEventRequest =
        SynchronizeNostrEventRequest(
            purpose = if (request.purpose == RESYNC_PURPOSE) RESYNC_PURPOSE else PURPOSE,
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
        if (page.purpose !in PAGED || received.isEmpty()) return null
        val filter = page.synchronizationFilters.singleOrNull() ?: return null
        // A fetch by id is what a reconciliation queues, and is complete as asked.
        if (filter.ids != null) return null

        val oldest = Instant.fromEpochSeconds(received.min())

        val until = filter.until
        if (until != null && oldest >= until) return null

        val since = filter.since
        if (since != null && oldest <= since) return null

        val nextFilter = filter.copy(until = oldest)
        return SynchronizeNostrEventRequest(
            id = nextPageId(page.id, nextFilter),
            purpose = page.purpose,
            relayURL = page.relayURL,
            level = page.level,
            ownerPublicKey = page.ownerPublicKey,
            synchronizationFilters = arrayOf(nextFilter),
        )
    }

    /**
     * The next page's id, from the page that asked for it. A page runs again when its
     * completion is not recorded -- the app killed between queueing its next page and
     * marking it done, or a completion reset to pending -- and each run used to queue
     * a next page of its own under a fresh id, so the chain doubled at every page
     * below. Keyed on the parent, the second run's next page is the first's, and the
     * queue refuses it; a later resync starts from a page of its own, and pages anew.
     */
    internal fun nextPageId(parentId: String, nextFilter: SynchronizationFilter): String =
        sha256((parentId + "\n" + nextFilter.encodeToJsonString()).encodeToByteArray()).toHexKey()

    /**
     * A resync of one room at each of [relayURLs]: a reconciliation over every group
     * event under any of the room's addresses, with no `since` and no limit.
     */
    fun resyncRequests(
        routingIds: List<HexKey>,
        relayURLs: List<String>,
        ownerPublicKey: HexKey?,
    ): List<NegentropySynchronizeRequest> {
        val filter = SynchronizationFilter(
            kinds = arrayOf(GroupEvent.KIND),
            tags = mapOf("h" to routingIds.distinct().sorted()),
        )
        return relayURLs.map { relayURL ->
            NegentropySynchronizeRequest(
                id = NegentropySynchronizeRequest.computeId(relayURL = relayURL, synchronizationFilter = filter),
                purpose = RESYNC_PURPOSE,
                synchronizationFilter = filter,
                relayURL = relayURL,
                level = 0,
                ownerPublicKey = ownerPublicKey,
            )
        }
    }

    /**
     * Waits for a resync to go quiet: nothing of it left on the queue, and no new
     * group event stored, for [quiet]. True when it did, false when [timeout] came
     * first.
     *
     * A wait rather than an answer because the queue gives none: a reconciliation is
     * marked sent the moment it opens and never marked done, and a REQ that brought
     * something back stays `processed` while it is still open. What can be seen is
     * whether anything is still waiting to go out and whether events are still
     * arriving, so that is what this watches -- either changing starts the quiet
     * period again.
     *
     * @param outstanding the resync's requests not yet sent.
     * @param stored the room's group events on this device.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun awaitQuiet(
        outstanding: Flow<Int>,
        stored: Flow<Int>,
        quiet: Duration = RESYNC_QUIET,
        timeout: Duration = RESYNC_TIMEOUT,
    ): Boolean = withTimeoutOrNull(timeout) {
        combine(outstanding, stored) { waiting, held -> waiting to held }
            .distinctUntilChanged()
            .transformLatest { (waiting, _) ->
                if (waiting == 0) {
                    delay(quiet)
                    emit(Unit)
                }
            }
            .first()
        true
    } ?: false
}
