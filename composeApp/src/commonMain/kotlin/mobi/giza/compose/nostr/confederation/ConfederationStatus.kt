package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.confederation.ConfederationStatements.Answer
import mobi.giza.compose.nostr.confederation.ConfederationStatements.Proposal

/** Where a proposal stands (docs/confederation.md, D8). Part B adds the ceremony's states. */
enum class ConfederationProposalState { OPEN, ACCEPTED, REJECTED, EXPIRED, WITHDRAWN }

/** One group's answer to a proposal, as far as the statements a device holds say. */
enum class ConfederationAnswer { WAITING, ACCEPTED, REJECTED }

/**
 * A proposal's state, computed from the statements a device holds -- never stored, so every
 * device holding the same statements agrees (docs/confederation.md, D8).
 *
 * The rules, in the order they are applied:
 *
 * 1. The proposing group has accepted by proposing: a proposal carries its proposer's admins
 *    (docs/confederation-without-coordinator.md, D4).
 * 2. Only answers that name the proposal, come from a group it lists, and are addressed to every
 *    other group it lists ([Answer.answers]) are counted. A withdrawal counts only from the
 *    proposing group.
 * 3. An answer counts only if it was made by the proposal's expiry -- its own `created_at`, which
 *    the group's quorum signed the seal around -- so whether a proposal was accepted in time is a
 *    fact about the statements, not about when this device heard of them.
 * 4. Any rejection: **REJECTED**. A group with both an acceptance and a rejection has rejected:
 *    answers are final, and of two contradictory ones the safe one wins.
 * 5. A withdrawal: **WITHDRAWN**.
 * 6. Every listed group accepted: **ACCEPTED**.
 * 7. Past the expiry: **EXPIRED**. Otherwise **OPEN**.
 *
 * Seals are not checked here. Every statement reaching this was checked when it was filed.
 */
data class ConfederationStatus(
    val proposal: Proposal,
    val state: ConfederationProposalState,
    val answers: Map<HexKey, ConfederationAnswer>,
    /** Each accepting group other than the proposer's: the earliest acceptance, ties broken by id. */
    val acceptances: Map<HexKey, Answer>,
) {
    val waitingOn: List<HexKey>
        get() = proposal.groupPublicKeys.filter { answers[it] == ConfederationAnswer.WAITING }

    fun answerOf(group: HexKey): ConfederationAnswer = answers[group] ?: ConfederationAnswer.WAITING

    fun hasAnswered(group: HexKey): Boolean = answerOf(group) != ConfederationAnswer.WAITING

    /** Every accepting group's admins: the proposer's from its proposal, the others' from their acceptances. */
    val adminLists: Map<HexKey, ConfederationAdminList>
        get() = buildMap {
            if (answerOf(proposal.proposingGroup) == ConfederationAnswer.ACCEPTED) put(proposal.proposingGroup, proposal.proposerAdmins)
            acceptances.forEach { (group, answer) -> answer.admins?.let { put(group, it) } }
        }

    /** The statement each accepting group's admins came from: the proposal itself, for the proposer. */
    val acceptanceIds: Map<HexKey, HexKey>
        get() = buildMap {
            if (answerOf(proposal.proposingGroup) == ConfederationAnswer.ACCEPTED) put(proposal.proposingGroup, proposal.id)
            acceptances.forEach { (group, answer) -> put(group, answer.id) }
        }

    companion object {
        /** [proposal]'s state from the answer rumors [statements] a device holds; anything else among them is ignored. */
        fun of(proposal: Proposal, statements: Collection<Event>, now: Long): ConfederationStatus {
            val inTime = statements.filter { it.createdAt <= proposal.expiresAt }
                .mapNotNull(ConfederationStatements::parseAnswer)
                .filter { it.answers(proposal) }

            val acceptances = inTime.filter { it.isAcceptance && it.group != proposal.proposingGroup }
                .groupBy { it.group }
                .mapValues { (_, all) -> all.minWith(compareBy<Answer> { it.createdAt }.thenBy { it.id }) }

            val rejecting = inTime.filter { it.kind == ConfederationKinds.REJECTION }.map { it.group }.toSet()

            val withdrawn = inTime.any { it.kind == ConfederationKinds.WITHDRAWAL && it.group == proposal.proposingGroup }

            val answers = proposal.groupPublicKeys.associateWith { group ->
                when {
                    group in rejecting -> ConfederationAnswer.REJECTED
                    group == proposal.proposingGroup || group in acceptances -> ConfederationAnswer.ACCEPTED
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
