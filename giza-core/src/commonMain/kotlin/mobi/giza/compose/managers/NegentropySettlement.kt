package mobi.giza.compose.managers

import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.nostr.GroupBackfill
import mobi.giza.compose.repository.NostrRepository

/**
 * What the negentropy pump records once an exchange is over, for the one purpose whose exchange is
 * the only record of what it is after: a crowded second ([GroupBackfill.SAME_SECOND_PURPOSE]). The
 * page that queued it is done, so nothing else would ask for the events past the relay's cap in
 * that second.
 *
 * A request sits at `sent` from the moment its exchange opens. One that finished, and whose fetches
 * are queued -- those are REQs, which come back after a crash on their own -- is [COMPLETE]. One the
 * relay would not reconcile is [UNRESOLVED], which says the events are still out there. One cut off
 * part-way stays `sent` and goes back to pending: within the run after a pause ([SameSecondRetries]),
 * and at the next launch once those tries are spent
 * ([NostrRepository.requeueStaleSentNegentropySynchronizeRequests]).
 *
 * Other purposes are left at `sent`, which is where they have always ended.
 */
internal object NegentropySettlement {
    const val COMPLETE = "complete"
    const val UNRESOLVED = "unresolved"

    enum class Outcome {
        /** The exchange ran until there was nothing left to ask about. */
        SETTLED,

        /** The relay will not reconcile it: NEG-ERR, a CLOSED that is not back-pressure, negentropy disabled. */
        REFUSED,

        /** Anything else: a timeout, a dropped socket, a peer that never stopped splitting ranges. */
        INTERRUPTED,
    }

    /**
     * Records how [request]'s exchange ended. True when it is left `sent` to be run again -- a
     * crowded second cut off part-way, or whose fetches were not queued -- which the pump hands to
     * [SameSecondRetries].
     */
    suspend fun settle(
        nostrRepository: NostrRepository,
        request: NegentropySynchronizeRequest,
        outcome: Outcome,
        followUpsQueued: Boolean,
    ): Boolean {
        if (request.purpose != GroupBackfill.SAME_SECOND_PURPOSE) return false
        val status = when (outcome) {
            Outcome.SETTLED -> if (followUpsQueued) COMPLETE else null
            Outcome.REFUSED -> UNRESOLVED
            Outcome.INTERRUPTED -> null
        } ?: return true
        nostrRepository.negentropySynchronizeRequestSettled(request, status)
        return false
    }
}
