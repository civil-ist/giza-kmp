package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.nostr.GroupBackfill
import mobi.giza.compose.repository.NostrRepository

/**
 * What the REQ pump does with a request the relay has finished answering: queue what follows it,
 * then mark it done.
 *
 * In that order, and only that far. A backfill page's next page is the only record of the history
 * below it, so a page marked done without one ends the backfill there for good. A page whose
 * follow-ups could not be queued goes back to pending instead, and runs again: its next page is
 * keyed on it ([GroupBackfill.nextPage]), so a run that did queue it before is not doubled, and its
 * reconciliation is an upsert.
 */
internal object ReqPageSettlement {
    private val logger = Logger.withTag("ReqPageSettlement")

    suspend fun settle(
        nostrRepository: NostrRepository,
        request: SynchronizeNostrEventRequest,
        received: List<Long>,
    ) {
        val followUpsQueued = try {
            GroupBackfill.nextPage(request, received)?.let { next ->
                nostrRepository.queueSynchronizeNostrEventIfAbsent(listOf(next))
            }
            GroupBackfill.sameSecondReconciliation(request, received)?.let { second ->
                nostrRepository.queueNegentropySynchronizeRequest(listOf(second))
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.e("Could not queue what follows sync request ${request.id.take(16)}…; resetting it to pending", t)
            false
        }

        if (!followUpsQueued) {
            resetToPending(nostrRepository, request)
            return
        }

        try {
            nostrRepository.synchronizeNostrEventRequestCompleted(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.e("Failed to record sync completion; resetting to pending", t)
            resetToPending(nostrRepository, request)
        }
    }

    private suspend fun resetToPending(nostrRepository: NostrRepository, request: SynchronizeNostrEventRequest) {
        runCatching {
            nostrRepository.resetSentSynchronizeNostrEventRequestToPending(request)
        }.onFailure { logger.e("Failed to reset unacknowledged sync request", it) }
    }
}
