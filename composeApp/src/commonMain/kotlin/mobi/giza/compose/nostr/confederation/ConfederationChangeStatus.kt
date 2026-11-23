package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements.Answer
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements.Change
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements.Voucher

/**
 * Where a proposal for a confederation to sign something stands (docs/confederation-profile.md, D4;
 * docs/confederation-proposals.md): a new profile, a post or its charter.
 */
enum class ConfederationChangeState {
    /** Waiting on groups to answer. */
    OPEN,

    /** Enough groups endorsed it: the confederation's signing is under way. */
    ENDORSED,

    /** The confederation signed it, and this device holds it signed. */
    PUBLISHED,

    /**
     * Something that replaces it is signed: a newer profile, which relays keep instead, or another
     * charter. A post is never superseded.
     */
    SUPERSEDED,

    /** So many groups objected that it can no longer reach the threshold. */
    DECLINED,

    /** Its proposing group took it back. */
    WITHDRAWN,

    /** Its expiry passed before it was signed. */
    EXPIRED,
}

/** What each group has said about a proposal. */
enum class ConfederationChangeAnswer { PROPOSED, ENDORSED, OBJECTED, WAITING }

/**
 * A proposal and everything said about it, and the state that follows, computed whenever it is read:
 * every device that holds the same statements computes the same thing.
 *
 * One answer counts per group: its first, by `created_at` and then id, and only if dated by the
 * change's expiry, so whether a change was endorsed in time does not depend on when a device heard
 * of it (docs/confederation.md, D8). The proposing group's own 9435 is its endorsement, and its 9437
 * a withdrawal.
 */
data class ConfederationChangeStatus(
    val change: Change,
    /** Each answering group's counted answer. */
    val answers: Map<HexKey, Answer>,
    /** Each group's voucher for this event, where this device holds one. */
    val vouchers: Map<HexKey, Voucher>,
    val state: ConfederationChangeState,
) {
    /** The groups that endorsed it, the proposer first. */
    val endorsers: List<HexKey>
        get() = change.groups.filter { answerOf(it) == ConfederationChangeAnswer.PROPOSED || answerOf(it) == ConfederationChangeAnswer.ENDORSED }

    val objectors: List<HexKey> get() = change.groups.filter { answerOf(it) == ConfederationChangeAnswer.OBJECTED }

    fun answerOf(group: HexKey): ConfederationChangeAnswer = when {
        group == change.proposingGroup -> ConfederationChangeAnswer.PROPOSED
        else -> when (answers[group]?.isEndorsement) {
            true -> ConfederationChangeAnswer.ENDORSED
            false -> ConfederationChangeAnswer.OBJECTED
            null -> ConfederationChangeAnswer.WAITING
        }
    }

    fun hasAnswered(group: HexKey): Boolean = group == change.proposingGroup || group in answers

    /** The proposer's withdrawal, if it made one. */
    val withdrawal: Answer? get() = answers[change.proposingGroup]

    val isOpen: Boolean get() = state == ConfederationChangeState.OPEN

    companion object {
        /**
         * The status of [change] given what this device holds: [answers] and [vouchers] about it, the
         * newest signed event of its kind the confederation has that would replace it ([newestOfKind],
         * by `created_at` and id: a kind:0, or a charter), and whether it holds [change]'s own event
         * signed ([published]).
         */
        fun of(
            change: Change,
            answers: List<Answer>,
            vouchers: List<Voucher>,
            newestOfKind: Pair<Long, HexKey>?,
            published: Boolean,
            now: Long,
        ): ConfederationChangeStatus {
            val counted = answers
                .filter { it.answers(change) && it.createdAt <= change.expiresAt }
                .filter { it.group != change.proposingGroup || !it.isEndorsement }
                .sortedWith(compareBy({ it.createdAt }, { it.id }))
                .distinctBy { it.group }
                .associateBy { it.group }
            val vouched = vouchers.filter { it.vouchesFor(change) }.distinctBy { it.group }.associateBy { it.group }

            val endorsing = 1 + counted.values.count { it.isEndorsement && it.group != change.proposingGroup }
            val objecting = counted.values.count { !it.isEndorsement && it.group != change.proposingGroup }
            val groups = change.groups.size
            val newer = newestOfKind?.let { (createdAt, id) ->
                when (change.kind) {
                    // Relays keep the newest kind:0 only, so an older one signed now would change nothing.
                    0 -> id != change.eventId && (createdAt > change.createdAt || (createdAt == change.createdAt && id < change.eventId))
                    // A confederation has one charter: once one is signed, another says nothing new.
                    ConfederationKinds.CHARTER -> id != change.eventId
                    else -> false
                }
            } == true

            val state = when {
                published -> ConfederationChangeState.PUBLISHED
                counted.containsKey(change.proposingGroup) -> ConfederationChangeState.WITHDRAWN
                newer -> ConfederationChangeState.SUPERSEDED
                change.isExpiredAt(now) -> ConfederationChangeState.EXPIRED
                endorsing >= change.threshold -> ConfederationChangeState.ENDORSED
                groups - objecting < change.threshold -> ConfederationChangeState.DECLINED
                else -> ConfederationChangeState.OPEN
            }
            return ConfederationChangeStatus(change, counted, vouched, state)
        }
    }
}
