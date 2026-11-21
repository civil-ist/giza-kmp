package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent.Acceptance
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Proposal

/** Where a proposal stands (docs/confederation.md, D8). Part B adds the ceremony's states. */
enum class ConfederationProposalState { OPEN, ACCEPTED, REJECTED, EXPIRED, WITHDRAWN }

/** One group's answer to a proposal, as far as the events a device holds say. */
enum class ConfederationAnswer { WAITING, ACCEPTED, REJECTED }

/**
 * A proposal's state, computed from the events a device holds -- never stored, so every device
 * holding the same events agrees (D8).
 *
 * The rules, in the order they are applied:
 *
 * 1. Only answers that reference the proposal by id, come from a group it lists, and are
 *    addressed as [ConfederationProposalAcceptanceEvent.answers] requires are counted. A
 *    withdrawal counts only from the proposing group.
 * 2. An answer counts only if it was made by the proposal's expiry -- its own `created_at` --
 *    so whether a proposal was accepted in time is a fact about the events, not about when this
 *    device heard of them.
 * 3. Any rejection: **REJECTED**. A group with both an acceptance and a rejection has rejected:
 *    answers are final, and of two contradictory ones the safe one wins.
 * 4. A withdrawal: **WITHDRAWN**.
 * 5. Every listed group accepted: **ACCEPTED**.
 * 6. Past the expiry: **EXPIRED**. Otherwise **OPEN**.
 *
 * Signatures are not checked here. Every event reaching this was checked when it was stored.
 */
data class ConfederationStatus(
    val proposal: Proposal,
    val state: ConfederationProposalState,
    val answers: Map<HexKey, ConfederationAnswer>,
    /** Each accepting group's acceptance: the earliest, ties broken by id, if it gave more than one. */
    val acceptances: Map<HexKey, Acceptance>,
) {
    val waitingOn: List<HexKey>
        get() = proposal.groupPublicKeys.filter { answers[it] == ConfederationAnswer.WAITING }

    fun answerOf(group: HexKey): ConfederationAnswer = answers[group] ?: ConfederationAnswer.WAITING

    fun hasAnswered(group: HexKey): Boolean = answerOf(group) != ConfederationAnswer.WAITING

    companion object {
        fun of(proposal: Proposal, events: Collection<Event>, now: Long): ConfederationStatus {
            val inTime = events.filter { it.createdAt <= proposal.expiresAt }

            val acceptances = inTime.mapNotNull(ConfederationProposalAcceptanceEvent::parse)
                .filter { ConfederationProposalAcceptanceEvent.answers(it, proposal) }
                .groupBy { it.group }
                .mapValues { (_, all) -> all.minWith(compareBy<Acceptance> { it.createdAt }.thenBy { it.id }) }

            val rejecting = inTime.mapNotNull(ConfederationProposalRejectionEvent::parse)
                .filter { it.proposalId == proposal.id && proposal.lists(it.group) }
                .map { it.group }
                .toSet()

            val withdrawn = inTime.mapNotNull(ConfederationProposalWithdrawalEvent::parse)
                .any { it.proposalId == proposal.id && it.group == proposal.proposingGroup }

            val answers = proposal.groupPublicKeys.associateWith { group ->
                when {
                    group in rejecting -> ConfederationAnswer.REJECTED
                    group in acceptances -> ConfederationAnswer.ACCEPTED
                    else -> ConfederationAnswer.WAITING
                }
            }

            val state = when {
                rejecting.isNotEmpty() -> ConfederationProposalState.REJECTED
                withdrawn -> ConfederationProposalState.WITHDRAWN
                answers.values.all { it == ConfederationAnswer.ACCEPTED } -> ConfederationProposalState.ACCEPTED
                proposal.isExpiredAt(now) -> ConfederationProposalState.EXPIRED
                else -> ConfederationProposalState.OPEN
            }

            return ConfederationStatus(
                proposal = proposal,
                state = state,
                answers = answers,
                acceptances = acceptances.filterKeys { answers[it] == ConfederationAnswer.ACCEPTED },
            )
        }
    }
}
