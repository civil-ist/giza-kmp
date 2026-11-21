package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalRejectionEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalWithdrawalEvent
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * The confederation's events on this device: filing them, and reading a proposal's state back
 * (docs/confederation.md).
 */
object ConfederationManager {
    private val logger = Logger.withTag("ConfederationManager")

    /**
     * Files [event] if it is a well-formed confederation event that its author's key signed.
     * Returns whether it was new.
     *
     * The author is a group's npub, which is also its room id, so "did this group sign it" is
     * [GroupKeyStateEvent.isSignedByRoom] with the event's own author -- a plain nostr signature
     * check, since a FROST signature is an ordinary BIP 340 one.
     */
    suspend fun record(database: GizaDatabase, event: Event): Boolean {
        if (!ConfederationKinds.isConfederationKind(event.kind)) return false
        if (!GroupKeyStateEvent.isSignedByRoom(event, event.pubKey)) {
            logger.w("Confederation event ${event.id.take(8)} does not verify as its author's; dropping")
            return false
        }

        val (proposalId, invitees) = when (event.kind) {
            ConfederationKinds.PROPOSAL -> ConfederationProposalEvent.parse(event)
                ?.let { it.id to it.groupPublicKeys }
            ConfederationKinds.ACCEPTANCE -> ConfederationProposalAcceptanceEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            ConfederationKinds.REJECTION -> ConfederationProposalRejectionEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            ConfederationKinds.WITHDRAWAL -> ConfederationProposalWithdrawalEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            else -> null
        } ?: run {
            logger.w("Confederation event ${event.id.take(8)} of kind ${event.kind} is not well formed; dropping")
            return false
        }

        return database.confederationDao().record(
            ConfederationEvent(
                id = event.id,
                kind = event.kind,
                pubKey = event.pubKey,
                proposalId = proposalId,
                eventCreatedAt = event.createdAt,
                eventJson = event.toJson(),
            ),
            invitees = invitees,
        )
    }

    /** The proposal [proposalId], if this device holds it. */
    suspend fun proposal(database: GizaDatabase, proposalId: HexKey): ConfederationProposalEvent.Proposal? =
        database.confederationDao().getEvent(proposalId)
            ?.takeIf { it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationProposalEvent.parse(it.toEvent()) }

    /** Where [proposalId] stands on this device, or null if this device does not hold it. */
    suspend fun status(
        database: GizaDatabase,
        proposalId: HexKey,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus? {
        val events = database.confederationDao().getEventsForProposal(proposalId)
        val proposal = events.firstOrNull { it.id == proposalId && it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationProposalEvent.parse(it.toEvent()) } ?: return null
        return statusOf(proposal, events, now)
    }

    fun statusOf(
        proposal: ConfederationProposalEvent.Proposal,
        events: List<ConfederationEvent>,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus = ConfederationStatus.of(
        proposal,
        events.filter { it.kind in ConfederationKinds.ANSWERS }.map { it.toEvent() },
        now,
    )

    /**
     * What this group would disclose in an acceptance of [proposalId], read off this device's
     * own view of it: the room's live admins and the threshold its key signs with. Null when
     * this device cannot say -- no admin policy, no key -- or the group could not take part as
     * it stands (fewer admins than its threshold, a threshold of one).
     *
     * The same function on the proposer's device and every signer's, so the list each of them
     * seals comes out the same when they see the same group (docs/confederation.md, D5).
     */
    suspend fun adminListFor(database: GizaDatabase, chatRoomId: String, proposalId: HexKey): ConfederationAdminList? {
        val admins = RoomAdmins.of(database, chatRoomId)?.admins ?: return null
        val threshold = FrostSigningManager.completedKey(database, chatRoomId)?.threshold ?: return null
        return ConfederationAdminList.of(proposalId, chatRoomId, threshold, admins)
    }
}
