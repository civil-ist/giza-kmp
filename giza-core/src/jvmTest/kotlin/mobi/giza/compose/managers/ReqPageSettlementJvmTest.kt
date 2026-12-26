package mobi.giza.compose.managers

import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.nostr.GroupBackfill
import mobi.giza.compose.repository.NostrRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A backfill page is settled only once what follows it is queued. The next page is the only record
 * of the history below this one, so a page that completes without it ends the backfill there for
 * good; one that goes back to pending runs again and queues it then.
 */
class ReqPageSettlementJvmTest {

    private class Recording(
        val failQueue: Boolean = false,
        val failReconciliation: Boolean = false,
    ) : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        val queued = mutableListOf<SynchronizeNostrEventRequest>()
        val reconciliations = mutableListOf<NegentropySynchronizeRequest>()
        var completed = 0
        var reset = 0

        override suspend fun queueSynchronizeNostrEvent(synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>) {
            if (failQueue) error("disk full")
            queued += synchronizeNostrEventRequests
        }

        override suspend fun queueSynchronizeNostrEventIfAbsent(synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>) {
            if (failQueue) error("disk full")
            queued += synchronizeNostrEventRequests
        }

        override suspend fun queueNegentropySynchronizeRequest(negentropySynchronizeRequests: List<NegentropySynchronizeRequest>) {
            if (failReconciliation) error("disk full")
            reconciliations += negentropySynchronizeRequests
        }

        override suspend fun synchronizeNostrEventRequestCompleted(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
            completed++
        }

        override suspend fun resetSentSynchronizeNostrEventRequestToPending(synchronizeNostrEventRequest: SynchronizeNostrEventRequest) {
            reset++
        }
    }

    private fun page(until: Long? = null) = SynchronizeNostrEventRequest(
        id = "page-1",
        purpose = GroupBackfill.PURPOSE,
        relayURL = "wss://relay.example",
        level = 0,
        synchronizationFilters = arrayOf(
            SynchronizationFilter(
                kinds = arrayOf(GroupEvent.KIND),
                tags = mapOf("h" to listOf("a".repeat(64))),
                until = until?.let(Instant::fromEpochSeconds),
                limit = GroupBackfill.PAGE_LIMIT,
            )
        ),
    )

    @Test
    fun `a page whose next page is queued completes`() = runBlocking {
        val repository = Recording()

        ReqPageSettlement.settle(repository, page(), listOf(1_700_000_900L, 1_700_000_500L))

        assertEquals(Instant.fromEpochSeconds(1_700_000_500), repository.queued.single().synchronizationFilters.single().until)
        assertEquals(1, repository.completed)
        assertEquals(0, repository.reset)
    }

    /** pr-kimi's finding: the failed insert was logged, and the page completed over it. */
    @Test
    fun `a page whose next page could not be queued goes back to pending rather than completing`() = runBlocking {
        val repository = Recording(failQueue = true)

        ReqPageSettlement.settle(repository, page(), listOf(1_700_000_900L, 1_700_000_500L))

        assertEquals(0, repository.completed, "completed with no record of the history below it")
        assertEquals(1, repository.reset)
    }

    @Test
    fun `a page whose crowded second could not be queued for reconciling goes back to pending too`() = runBlocking {
        val repository = Recording(failReconciliation = true)

        ReqPageSettlement.settle(repository, page(until = 1_700_000_500), List(500) { 1_700_000_500L })

        assertEquals(0, repository.completed)
        assertEquals(1, repository.reset)
    }

    @Test
    fun `a page with nothing after it completes`() = runBlocking {
        val repository = Recording(failQueue = true)

        ReqPageSettlement.settle(repository, page(), emptyList())

        assertTrue(repository.queued.isEmpty())
        assertEquals(1, repository.completed)
        assertEquals(0, repository.reset)
    }
}
