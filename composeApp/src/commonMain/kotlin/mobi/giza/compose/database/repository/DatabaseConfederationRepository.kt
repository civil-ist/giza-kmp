package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.identity.Identity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningMessage
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.managers.ConfederationRitualManager
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import fr.acinq.bitcoin.utils.Either
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.managers.RoomAdmins
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.managers.ConfederationManager
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.repository.ConfederationRepository

class DatabaseConfederationRepository(
    private val database: GizaDatabase,
    private val scope: CoroutineScope,
    /** The identity the app runs as: its key opens the acceptances when it coordinates. */
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
) : ConfederationRepository {
    override fun observeCeremony(proposalId: HexKey): Flow<ConfederationCeremony?> =
        database.confederationCeremonyDao().observeLatestForProposal(proposalId)

    override fun observeCeremonyMessages(sessionId: String): Flow<List<ConfederationCeremonyMessage>> =
        database.confederationCeremonyDao().observeMessages(sessionId)

    override fun ceremonyPlan(ceremony: ConfederationCeremony): ConfederationRosterBuilder.Plan? =
        ConfederationRitualEvents.Opening.decode(ceremony.openingJson)
            ?.let { ConfederationRitualManager.planFrom(it) as? Either.Right }
            ?.value

    override suspend fun openCeremony(proposalId: HexKey): ConfederationCeremony {
        val secret = activeIdentity.value?.nostrPrivateKey ?: throw IllegalStateException("This identity cannot sign")
        return ConfederationRitualManager.open(database, proposalId, secret)
    }

    override suspend fun joinCeremony(sessionId: String) {
        val secret = activeIdentity.value?.nostrPrivateKey ?: return
        ConfederationRitualManager.join(database, sessionId, secret.value.toByteArray())
    }

    override suspend fun abandonCeremony(sessionId: String) = ConfederationRitualManager.abandon(database, sessionId)

    override fun observeSigningAttempt(attemptId: String): Flow<ConfederationSigningAttempt?> =
        database.confederationCeremonyDao().observeAttempt(attemptId)

    override fun observeSigningMessages(attemptId: String): Flow<List<ConfederationSigningMessage>> =
        database.confederationCeremonyDao().observeSigningMessages(attemptId)

    override suspend fun confederationPlan(confederationId: HexKey): ConfederationRosterBuilder.Plan? =
        ConfederationSigningManager.held(database, confederationId)?.plan

    override suspend fun approveSigning(attemptId: String) {
        val secret = activeIdentity.value?.nostrPrivateKey ?: return
        ConfederationSigningManager.approve(database, attemptId, secret.value.toByteArray())
    }

    override suspend fun declineSigning(attemptId: String) = ConfederationSigningManager.decline(database, attemptId)

    override fun observeConfederationsOf(groupPublicKey: HexKey): Flow<List<Confederation>> =
        database.confederationCeremonyDao().observeConfederationsOf(groupPublicKey)

    override suspend fun outcome(proposalId: HexKey): ConfederationManager.Outcome? {
        val secret = activeIdentity.value?.nostrPrivateKey ?: return null
        return ConfederationManager.outcome(database, proposalId, secret)
    }

    override suspend fun record(event: Event): Boolean = ConfederationManager.record(database, event)

    override fun observeUnpublished(): Flow<List<ConfederationEvent>> =
        database.confederationDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.confederationDao().markPublished(eventId, at)

    override fun observeOpenProposalIds(): Flow<List<HexKey>> =
        database.confederationDao().observeProposals()
            .map { rows ->
                val now = Clock.System.now().epochSeconds
                rows.mapNotNull { ConfederationProposalEvent.parse(it.toEvent()) }
                    .filterNot { it.isExpiredAt(now) }
                    .map { it.id }
                    .sorted()
            }
            .distinctUntilChanged()

    override suspend fun relayHintsFor(proposalId: HexKey): List<String> =
        ConfederationManager.proposal(database, proposalId)?.groups?.mapNotNull { it.relayHint }?.distinct().orEmpty()

    override fun observeStatusesNaming(groupPublicKey: HexKey): Flow<List<ConfederationStatus>> =
        database.confederationDao().observeEventsNaming(groupPublicKey).map { rows ->
            val now = Clock.System.now().epochSeconds
            rows.groupBy { it.proposalId }.values.mapNotNull { events ->
                val proposal = events.firstOrNull { it.kind == ConfederationKinds.PROPOSAL && it.id == it.proposalId }
                    ?.let { ConfederationProposalEvent.parse(it.toEvent()) } ?: return@mapNotNull null
                ConfederationManager.statusOf(proposal, events, now)
            }.sortedWith(compareByDescending<ConfederationStatus> { it.proposal.createdAt }.thenBy { it.proposal.id })
        }

    override fun observeStatus(proposalId: HexKey): Flow<ConfederationStatus?> =
        database.confederationDao().observeEventsForProposal(proposalId).map { rows ->
            val proposal = rows.firstOrNull { it.kind == ConfederationKinds.PROPOSAL && it.id == proposalId }
                ?.let { ConfederationProposalEvent.parse(it.toEvent()) } ?: return@map null
            ConfederationManager.statusOf(proposal, rows)
        }

    override suspend fun isAdmin(chatRoomId: String, userPublicKey: HexKey): Boolean =
        RoomAdmins.of(database, chatRoomId)?.admins?.contains(userPublicKey) == true

    override suspend fun disclosure(chatRoomId: String): ConfederationManager.Disclosure? =
        ConfederationManager.disclosureFor(database, chatRoomId)

    override suspend fun nameOf(groupPublicKey: HexKey, inRoom: String?): String =
        ConfederationManager.nameOf(database, groupPublicKey, inRoom)

    override suspend fun proposeConfederation(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        invitees: List<ConfederationProposalEvent.Invitee>,
        threshold: Int,
        name: String,
        expiresAt: Long,
    ): FrostSigningSession = ConfederationManager.proposeConfederation(
        database, localChatRoom, userPublicKey, invitees, threshold, name, expiresAt,
    )

    override suspend fun proposeAcceptance(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey) =
        ConfederationManager.proposeAcceptance(database, localChatRoom, userPublicKey, proposalId)

    override suspend fun proposeRejection(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey, reason: String) =
        ConfederationManager.proposeRejection(database, localChatRoom, userPublicKey, proposalId, reason)

    override suspend fun proposeWithdrawal(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey) =
        ConfederationManager.proposeWithdrawal(database, localChatRoom, userPublicKey, proposalId)

    override fun observePendingAnswer(chatRoomId: String, proposalId: HexKey): Flow<FrostSigningSession?> =
        database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId).map { sessions ->
            sessions.firstOrNull { local ->
                local.session.stage != FrostSigningStage.COMPLETE &&
                    local.session.stage != FrostSigningStage.FAILED &&
                    local.items.any { item ->
                        Event.fromJsonOrNull(item.unsignedEventJson)?.let { event ->
                            event.kind in ConfederationKinds.ALL &&
                                (event.id == proposalId || event.tags.any { it.size > 1 && it[0] == "e" && it[1] == proposalId })
                        } == true
                    }
            }?.session
        }
}
