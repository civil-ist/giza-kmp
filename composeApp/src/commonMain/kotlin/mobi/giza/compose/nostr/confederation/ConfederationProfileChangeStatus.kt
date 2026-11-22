package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements.Answer
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements.Change
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements.Voucher

/** Where a proposed change to a confederation's profile stands (docs/confederation-profile.md, D4). */
enum class ConfederationProfileChangeState {
    /** Waiting on groups to answer. */
    OPEN,

    /** Enough groups endorsed it: the confederation's signing is under way. */
    ENDORSED,

    /** The confederation signed it, and this device holds it signed. */
    PUBLISHED,

    /** A newer profile is held: relays keep only the newest, so this one would change nothing. */
    SUPERSEDED,

    /** So many groups objected that it can no longer reach the threshold. */
    DECLINED,

    /** Its proposing group took it back. */
    WITHDRAWN,

    /** Its expiry passed before it was signed. */
    EXPIRED,
}

/** What each group has said about a change. */
enum class ConfederationProfileAnswer { PROPOSED, ENDORSED, OBJECTED, WAITING }

/**
 * A change and everything said about it, and the state that follows, computed whenever it is read:
 * every device that holds the same statements computes the same thing.
 *
 * One answer counts per group: its first, by `created_at` and then id, and only if dated by the
 * change's expiry, so whether a change was endorsed in time does not depend on when a device heard
 * of it (docs/confederation.md, D8). The proposing group's own 9435 is its endorsement, and its 9437
 * a withdrawal.
 */
data class ConfederationProfileChangeStatus(
    val change: Change,
    /** Each answering group's counted answer. */
    val answers: Map<HexKey, Answer>,
    /** Each group's voucher for this kind:0, where this device holds one. */
    val vouchers: Map<HexKey, Voucher>,
    val state: ConfederationProfileChangeState,
) {
    /** The groups that endorsed it, the proposer first. */
    val endorsers: List<HexKey>
        get() = change.groups.filter { answerOf(it) == ConfederationProfileAnswer.PROPOSED || answerOf(it) == ConfederationProfileAnswer.ENDORSED }

    val objectors: List<HexKey> get() = change.groups.filter { answerOf(it) == ConfederationProfileAnswer.OBJECTED }

    fun answerOf(group: HexKey): ConfederationProfileAnswer = when {
        group == change.proposingGroup -> ConfederationProfileAnswer.PROPOSED
        else -> when (answers[group]?.isEndorsement) {
            true -> ConfederationProfileAnswer.ENDORSED
            false -> ConfederationProfileAnswer.OBJECTED
            null -> ConfederationProfileAnswer.WAITING
        }
    }

    fun hasAnswered(group: HexKey): Boolean = group == change.proposingGroup || group in answers

    /** The proposer's withdrawal, if it made one. */
    val withdrawal: Answer? get() = answers[change.proposingGroup]

    val isOpen: Boolean get() = state == ConfederationProfileChangeState.OPEN

    companion object {
        /**
         * The status of [change] given what this device holds: [answers] and [vouchers] about it, the
         * newest signed kind:0 of the confederation it holds ([newestProfile], by `created_at` and id),
         * and whether it holds [change]'s own kind:0 signed ([published]).
         */
        fun of(
            change: Change,
            answers: List<Answer>,
            vouchers: List<Voucher>,
            newestProfile: Pair<Long, HexKey>?,
            published: Boolean,
            now: Long,
        ): ConfederationProfileChangeStatus {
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
            val newer = newestProfile?.let { (createdAt, id) ->
                id != change.profileId && (createdAt > change.createdAt || (createdAt == change.createdAt && id < change.profileId))
            } == true

            val state = when {
                published -> ConfederationProfileChangeState.PUBLISHED
                counted.containsKey(change.proposingGroup) -> ConfederationProfileChangeState.WITHDRAWN
                newer -> ConfederationProfileChangeState.SUPERSEDED
                change.isExpiredAt(now) -> ConfederationProfileChangeState.EXPIRED
                endorsing >= change.threshold -> ConfederationProfileChangeState.ENDORSED
                groups - objecting < change.threshold -> ConfederationProfileChangeState.DECLINED
                else -> ConfederationProfileChangeState.OPEN
            }
            return ConfederationProfileChangeStatus(change, counted, vouched, state)
        }
    }
}
