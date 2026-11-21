package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationSigning
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Proposal
import mobi.giza.compose.nostr.confederation.ConfederationProposalRejectionEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationProposalWithdrawalEvent
import mobi.giza.compose.nostr.confederation.ConfederationSeal
import mobi.giza.compose.nostr.confederation.tags.ConfederationCarriedProposalTag
import mobi.giza.compose.nostr.confederation.tags.ConfederationSealTag
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * What a member's device refuses to sign for its group about a confederation, out loud
 * (docs/confederation.md, D6).
 *
 * Giza has no allowlist: a kind nothing refuses reaches the approval prompt. So these kinds get
 * their refusals beside `WalletRefusal`, `GroupStatementRefusal` and the governance check, run
 * when a proposal arrives and again when the member approves -- a group's admins can change in
 * between, and the seal has to hold the admins the group has when it signs.
 *
 * What is refused is what is wrong: a shape this device does not sign, a coordinator who is not
 * the one proposing, an admin list that is not this group's. What a device merely cannot see --
 * a listed group's profile it cannot find right now -- is a warning on the approval screen, for
 * the member to weigh.
 */
object ConfederationRefusal {
    private val logger = Logger.withTag("ConfederationRefusal")

    const val SHAPE = "Declined a confederation event in a form this device does not sign"
    const val NOT_LISTED = "Declined: the proposal does not name this group"
    const val COORDINATOR = "Declined: the coordinator must be the member who proposed it"
    const val COORDINATOR_NOT_ADMIN = "Declined: the coordinator is not one of this group's admins"
    const val EXPIRY = "Declined: the proposal has expired, or stays open longer than 30 days"
    const val UNKNOWN_PROPOSAL = "Declined: this device has not seen the proposal being answered"
    const val CLOSED = "Declined: the proposal is no longer open"
    const val ANSWERED = "Declined: this group has already answered the proposal"
    const val NO_ADMINS = "Declined: this device cannot read the group's admins to check them"
    const val SEAL = "Declined: the sealed admin list is not this group's admins"
    const val NOT_PROPOSER = "Declined: only the group that proposed it can withdraw it"

    /** Leeway on the 30-day ceiling, for a proposer whose clock runs ahead of this one's. */
    private const val CLOCK_SLACK_SECONDS = 60L * 60

    /** What the FROST proposal carries beside the events: the seal's secret, and the proposal answered. */
    data class Carried(val sealSecret: String?, val proposalJson: String?) {
        fun toTags(): Array<Array<String>> = listOfNotNull(
            sealSecret?.let(ConfederationSealTag::assemble),
            proposalJson?.let(ConfederationCarriedProposalTag::assemble),
        ).toTypedArray()

        companion object {
            fun from(tags: Array<Array<String>>) = Carried(
                sealSecret = ConfederationSealTag.valueIn(tags),
                proposalJson = ConfederationCarriedProposalTag.valueIn(tags),
            )

            fun from(signing: ConfederationSigning?) = Carried(signing?.sealSecret, signing?.proposalJson)
        }
    }

    fun involves(events: List<Event>): Boolean = events.any { ConfederationKinds.isConfederationKind(it.kind) }

    /**
     * Why this device declines to sign [events] for the room [chatRoomId], or null if it may be
     * put to its member. [proposer] is the member who opened the signing session.
     */
    suspend fun of(
        database: GizaDatabase,
        chatRoomId: String,
        proposer: HexKey,
        events: List<Event>,
        carried: Carried,
        now: Long = Clock.System.now().epochSeconds,
    ): String? {
        if (!involves(events)) return null
        if (!events.all { ConfederationKinds.isConfederationKind(it.kind) }) return SHAPE

        val kinds = events.map { it.kind }
        return when (kinds) {
            listOf(ConfederationKinds.PROPOSAL, ConfederationKinds.ACCEPTANCE) -> {
                val proposal = ConfederationProposalEvent.parse(events[0]) ?: return SHAPE
                proposalRefusal(database, chatRoomId, proposer, proposal, now)
                    ?: acceptanceRefusal(database, chatRoomId, proposal, events[1], carried)
            }

            listOf(ConfederationKinds.ACCEPTANCE) -> {
                val proposal = answered(database, carried) ?: return UNKNOWN_PROPOSAL
                answerRefusal(database, chatRoomId, proposal, now)
                    ?: acceptanceRefusal(database, chatRoomId, proposal, events[0], carried)
            }

            listOf(ConfederationKinds.REJECTION) -> {
                val proposal = answered(database, carried) ?: return UNKNOWN_PROPOSAL
                val rejection = ConfederationProposalRejectionEvent.parse(events[0]) ?: return SHAPE
                if (rejection.proposalId != proposal.id) return SHAPE
                answerRefusal(database, chatRoomId, proposal, now)
            }

            listOf(ConfederationKinds.WITHDRAWAL) -> {
                val proposal = answered(database, carried) ?: return UNKNOWN_PROPOSAL
                val withdrawal = ConfederationProposalWithdrawalEvent.parse(events[0]) ?: return SHAPE
                if (withdrawal.proposalId != proposal.id) return SHAPE
                if (proposal.proposingGroup != chatRoomId) return NOT_PROPOSER
                val state = ConfederationManager.status(database, proposal.id, now)?.state
                if (state != null && state != ConfederationProposalState.OPEN) return CLOSED
                null
            }

            else -> SHAPE
        }
    }

    /** The rules for a proposal this group makes (D3, D4, D6). */
    private suspend fun proposalRefusal(
        database: GizaDatabase,
        chatRoomId: String,
        proposer: HexKey,
        proposal: Proposal,
        now: Long,
    ): String? {
        if (proposal.proposingGroup != chatRoomId || !proposal.lists(chatRoomId)) return NOT_LISTED
        if (proposal.coordinator != proposer) return COORDINATOR
        val admins = RoomAdmins.of(database, chatRoomId)?.admins ?: return NO_ADMINS
        if (proposal.coordinator !in admins) return COORDINATOR_NOT_ADMIN
        if (proposal.expiresAt <= now) return EXPIRY
        if (proposal.expiresAt > now + ConfederationKinds.MAX_EXPIRY_SECONDS + CLOCK_SLACK_SECONDS) return EXPIRY
        return null
    }

    /** The rules for any answer this group gives to someone's proposal. */
    private suspend fun answerRefusal(database: GizaDatabase, chatRoomId: String, proposal: Proposal, now: Long): String? {
        if (!proposal.lists(chatRoomId)) return NOT_LISTED
        if (proposal.isExpiredAt(now)) return EXPIRY
        val status = ConfederationManager.status(database, proposal.id, now)
        if (status != null) {
            if (status.hasAnswered(chatRoomId)) return ANSWERED
            if (status.state != ConfederationProposalState.OPEN) return CLOSED
        }
        return null
    }

    /** The seal: the acceptance has to hold, byte for byte, the admins this device sees (D5). */
    private suspend fun acceptanceRefusal(
        database: GizaDatabase,
        chatRoomId: String,
        proposal: Proposal,
        event: Event,
        carried: Carried,
    ): String? {
        val acceptance = ConfederationProposalAcceptanceEvent.parse(event) ?: return SHAPE
        if (acceptance.group != chatRoomId) return NOT_LISTED
        if (!ConfederationProposalAcceptanceEvent.answers(acceptance, proposal)) return SHAPE
        val secret = carried.sealSecret?.takeIf(ConfederationKinds::isHex32) ?: return SEAL
        val expected = ConfederationManager.adminListFor(database, chatRoomId, proposal.id) ?: return NO_ADMINS
        val reproduces = ConfederationSeal.reproduces(
            ephemeralSecret = secret.hexToByteArray(),
            coordinator = proposal.coordinator,
            expected = expected,
            content = acceptance.content,
            ephemeralPublicKey = acceptance.ephemeralPublicKey,
        )
        if (!reproduces) {
            logger.w("Acceptance ${event.id.take(8)} does not seal the ${expected.admins.size} admins this device sees")
            return SEAL
        }
        return null
    }

    /**
     * The proposal an answer answers: carried on the signing proposal and verified as its
     * author's, or already on file. A carried copy that verifies is filed, as a relay's would be.
     */
    private suspend fun answered(database: GizaDatabase, carried: Carried): Proposal? {
        val carriedEvent = carried.proposalJson?.let { Event.fromJsonOrNull(it) }
        if (carriedEvent != null && GroupKeyStateEvent.isSignedByRoom(carriedEvent, carriedEvent.pubKey)) {
            ConfederationManager.record(database, carriedEvent)
            return ConfederationProposalEvent.parse(carriedEvent)
        }
        return null
    }

    /**
     * What a member should read before approving a session over a confederation event, beside
     * its summary (D6): who it names, what an acceptance discloses, and -- as warnings rather
     * than refusals -- each listed group whose public profile this device cannot find.
     */
    suspend fun notes(database: GizaDatabase, chatRoomId: String, sessionId: String, events: List<Event>): List<String> {
        if (!involves(events)) return emptyList()
        val carried = Carried.from(database.confederationDao().getSigning(sessionId))
        val proposal = events.firstOrNull { it.kind == ConfederationKinds.PROPOSAL }?.let(ConfederationProposalEvent::parse)
            ?: carried.proposalJson?.let { Event.fromJsonOrNull(it) }?.let(ConfederationProposalEvent::parse)
            ?: return emptyList()

        val names = proposal.groupPublicKeys.map { ConfederationManager.nameOf(database, it, chatRoomId) }
        val notes = mutableListOf(
            "Groups: ${names.joinToString()}",
            "${proposal.threshold} of ${proposal.groups.size} groups must take part to sign",
            "Coordinated by ${ConfederationManager.nameOf(database, proposal.coordinator)}",
        )
        if (events.any { it.kind == ConfederationKinds.ACCEPTANCE }) {
            ConfederationManager.adminListFor(database, chatRoomId, proposal.id)?.let { list ->
                notes += "Discloses this group's ${list.admins.size} admins and its threshold of ${list.threshold} " +
                    "to the coordinator, sealed so that only they can read them"
            }
        }
        proposal.groupPublicKeys.filter { it != chatRoomId }.forEach { group ->
            val found = database.profileDao().getProfileByPublicKey(group)?.isResolved() == true
            if (!found) notes += "No public profile found for ${ConfederationManager.nameOf(database, group)} on this device yet"
        }
        return notes
    }

    /** Keeps what a session over a confederation event must remember past its proposal (Phase 4's table). */
    suspend fun remember(database: GizaDatabase, sessionId: String, carried: Carried, refusal: String?) {
        database.confederationDao().upsertSigning(
            ConfederationSigning(
                sessionId = sessionId,
                sealSecret = carried.sealSecret,
                proposalJson = carried.proposalJson,
                refusal = refusal,
            )
        )
    }

    /** The reason this device declined [sessionId], if it was a confederation refusal. */
    suspend fun reasonFor(database: GizaDatabase, sessionId: String): String? =
        database.confederationDao().getSigning(sessionId)?.refusal

    /** The tags a resent proposal has to carry again, so a member who missed it can check it. */
    suspend fun carriedTagsFor(database: GizaDatabase, sessionId: String): Array<Array<String>> =
        database.confederationDao().getSigning(sessionId)?.let { Carried.from(it).toTags() } ?: emptyArray()
}
