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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import mobi.giza.compose.managers.ConfederationProfileManager
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.managers.ConfederationChangeRefusal
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.InboxReplies
import mobi.giza.compose.repository.ChangeProblem
import com.vitorpamplona.quartz.nip01Core.metadata.UserMetadata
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
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.managers.ConfederationRefusal
import mobi.giza.compose.extensions.toHex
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

    override fun observeWaitingToCross(proposalId: HexKey): Flow<List<Pair<HexKey, Int>>> =
        database.confederationCeremonyDao().observeCeremonyCarriesWaiting(proposalId).map { rows ->
            rows.mapNotNull { row -> com.vitorpamplona.quartz.nip01Core.core.Event.fromJsonOrNull(row.eventJson)?.let { row.groupRoomId to it.kind } }
        }

    override fun ceremonyPlan(ceremony: ConfederationCeremony): ConfederationRosterBuilder.Plan? =
        ConfederationRitualManager.planOf(ceremony)

    private fun confederationActorOrNull(): mobi.giza.compose.managers.ConfederationActor? {
        val identity = activeIdentity.value ?: return null
        val seed = identity.hostKeySeed ?: return null
        val signer = identity.signer ?: return null
        return mobi.giza.compose.managers.ConfederationActor(seed, signer)
    }

    override suspend fun joinCeremony(proposalId: HexKey): ConfederationCeremony {
        val actor = confederationActorOrNull() ?: throw IllegalStateException("This identity cannot take part")
        return ConfederationRitualManager.join(database, proposalId, actor.userPublicKey, actor)
    }

    override suspend fun joinablePlan(proposalId: HexKey): ConfederationRosterBuilder.Plan? {
        val publicKey = activeIdentity.value?.takeIf { it.canSign }?.nostrPublicKey ?: return null
        val joinable = ConfederationRitualManager.joinable(database, proposalId, publicKey)
        return (joinable as? Either.Right)?.value
    }

    override suspend fun abandonCeremony(sessionId: String) {
        val actor = confederationActorOrNull() ?: throw IllegalStateException("This identity cannot take part")
        ConfederationRitualManager.abandon(database, sessionId, actor)
    }

    override fun observeConfederationsOf(groupPublicKey: HexKey): Flow<List<Confederation>> =
        database.confederationCeremonyDao().observeConfederationsOf(groupPublicKey)

    override suspend fun outcome(proposalId: HexKey): ConfederationManager.Outcome? =
        ConfederationManager.outcome(database, proposalId)

    override suspend fun record(event: Event): Boolean = ConfederationManager.record(database, event)

    override fun observeUnpublished(): Flow<List<ConfederationEvent>> =
        database.confederationDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.confederationDao().markPublished(eventId, at)

    override fun observeStatusesNaming(groupPublicKey: HexKey): Flow<List<ConfederationStatus>> =
        database.confederationDao().observeEventsNaming(groupPublicKey).map { rows ->
            val now = Clock.System.now().epochSeconds
            rows.groupBy { it.proposalId }.values.mapNotNull { events ->
                val proposal = events.firstOrNull { it.kind == ConfederationKinds.PROPOSAL && it.id == it.proposalId }
                    ?.let { ConfederationStatements.parseProposal(it.toEvent()) } ?: return@mapNotNull null
                ConfederationManager.statusOf(proposal, events, now)
            }.sortedWith(compareByDescending<ConfederationStatus> { it.proposal.createdAt }.thenBy { it.proposal.id })
        }

    override fun observeStatus(proposalId: HexKey): Flow<ConfederationStatus?> =
        database.confederationDao().observeEventsForProposal(proposalId).map { rows ->
            val proposal = rows.firstOrNull { it.kind == ConfederationKinds.PROPOSAL && it.id == proposalId }
                ?.let { ConfederationStatements.parseProposal(it.toEvent()) } ?: return@map null
            ConfederationManager.statusOf(proposal, rows)
        }

    override fun observeChanges(confederationId: HexKey): Flow<List<ConfederationChangeStatus>> =
        combine(
            database.confederationDao().observeEventsForConfederation(confederationId),
            // A charter is filed under its author, not the confederation's column: watched beside it.
            database.confederationDao().observeChartersOf(confederationId),
        ) { rows, charters ->
            val signed = ConfederationProfileManager.signedFrom(confederationId, rows, charters, ConfederationProfileManager.profiles(database, confederationId))
            ConfederationProfileManager.statusesFrom(rows, signed, Clock.System.now().epochSeconds)
        }

    override fun observeKnownConfederations(): Flow<List<HexKey>> =
        combine(
            database.confederationCeremonyDao().observeConfederations(),
            database.confederationDao().observeCharterAuthors(),
        ) { recorded, chartered -> (recorded.map { it.id } + chartered).distinct().sorted() }.distinctUntilChanged()

    override suspend fun extraRelaysFor(event: ConfederationEvent): List<String> =
        if (event.kind == MetadataEvent.KIND) ConfederationProfileManager.publishRelaysFor(database, event.pubKey) else emptyList()

    override suspend fun membership(confederationId: HexKey): ConfederationProfileManager.Membership? =
        ConfederationProfileManager.membership(database, confederationId)

    override fun observeProfile(confederationId: HexKey): Flow<GroupNostrProfile?> =
        database.confederationDao().observeEventsForConfederation(confederationId)
            .map { ConfederationProfileManager.profiles(database, confederationId).newestProfile }

    override fun observePosts(confederationId: HexKey): Flow<List<GroupPost>> =
        database.confederationDao().observePosts(confederationId).map { rows ->
            GroupPost.newestFirstAmong(
                rows.map { GroupSignedEvent.fromEvent(it.toEvent(), chatRoomId = confederationId) }.filter { it.publicKey == confederationId },
                confederationId,
            )
        }

    override suspend fun roleHolders(confederationId: HexKey): Map<HexKey, List<HexKey>> =
        ConfederationSigningManager.held(database, confederationId)?.plan?.let { plan ->
            plan.groups.associateWith { group -> plan.seats.filter { it.group == group }.map { it.admin } }
        } ?: emptyMap()

    override suspend fun formingProposalOf(confederationId: HexKey): HexKey? =
        database.confederationCeremonyDao().getConfederation(confederationId)?.proposalId

    override fun observeCharterSigned(confederationId: HexKey): Flow<Boolean> =
        database.confederationDao().observeChartersOf(confederationId).map { rows -> rows.any { GroupKeyStateEvent.isSignedByRoom(it.toEvent(), confederationId) } }

    override suspend fun proposeCharter(localChatRoom: LocalChatRoom, userPublicKey: HexKey, confederationId: HexKey): FrostSigningSession =
        ConfederationProfileManager.proposeCharter(database, localChatRoom, userPublicKey, confederationId)

    override suspend fun changeProblem(chatRoomId: String, userPublicKey: HexKey, confederationId: HexKey): ChangeProblem? =
        ConfederationProfileManager.changeProblem(database, chatRoomId, userPublicKey, confederationId)

    override suspend fun proposingGroupsFor(userPublicKey: HexKey, confederationId: HexKey): List<HexKey> {
        val membership = ConfederationProfileManager.membership(database, confederationId) ?: return emptyList()
        return membership.groups.filter { changeProblem(it, userPublicKey, confederationId) == null }
    }

    override suspend fun profileBaseOf(changeId: HexKey): UserMetadata? {
        val change = ConfederationProfileManager.change(database, changeId) ?: return null
        val profiles = ConfederationProfileManager.profiles(database, change.confederation)
        val base = change.base?.let { id ->
            database.confederationDao().getEvent(id)?.toEvent()
                ?: database.groupSignedEventDao().getById(id)?.toEvent()
        }
        return base?.let(ConfederationChangeRefusal::metadataOf) ?: profiles.newestProfile?.metadata?.takeIf { change.base != null }
    }

    override suspend fun proposeProfileChange(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        confederationId: HexKey,
        tags: Array<Array<String>>,
        content: String,
    ): FrostSigningSession = ConfederationProfileManager.proposeChange(database, localChatRoom, userPublicKey, confederationId, tags, content)

    override suspend fun proposeEndorsement(localChatRoom: LocalChatRoom, userPublicKey: HexKey, changeId: HexKey): FrostSigningSession =
        ConfederationProfileManager.proposeEndorsement(database, localChatRoom, userPublicKey, changeId)

    override suspend fun proposeObjection(localChatRoom: LocalChatRoom, userPublicKey: HexKey, changeId: HexKey, reason: String): FrostSigningSession =
        ConfederationProfileManager.proposeObjection(database, localChatRoom, userPublicKey, changeId, reason)

    override fun observePendingChangeAnswer(chatRoomId: String, changeId: HexKey): Flow<FrostSigningSession?> =
        pendingProfileSession(chatRoomId) { rumor -> rumor.kind != ConfederationKinds.CHANGE && ConfederationChangeStatements.changeIdOf(rumor) == changeId }

    override fun observePendingChange(chatRoomId: String, confederationId: HexKey): Flow<FrostSigningSession?> =
        pendingProfileSession(chatRoomId) { rumor -> rumor.kind == ConfederationKinds.CHANGE && ConfederationChangeStatements.confederationOf(rumor) == confederationId }

    /** The active profile's signing sessions in [chatRoomId] (docs/two-profiles-in-one-group.md, D3). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun activeSessionsForChatRoom(chatRoomId: String) =
        activeIdentity.map { it?.nostrPublicKey }.distinctUntilChanged().flatMapLatest { me ->
            me?.let { database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId, it) } ?: flowOf(emptyList())
        }

    private fun pendingProfileSession(chatRoomId: String, matches: (Event) -> Boolean): Flow<FrostSigningSession?> =
        activeSessionsForChatRoom(chatRoomId).map { sessions ->
            sessions.firstOrNull { local ->
                local.session.stage != FrostSigningStage.COMPLETE &&
                    local.session.stage != FrostSigningStage.FAILED &&
                    ConfederationRefusal.Carried.from(database.confederationDao().getSigning(local.session.id, local.session.userPublicKey)).rumor
                        ?.takeIf { it.kind in ConfederationKinds.CHANGE_KINDS }?.let(matches) == true
            }?.session
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeChange(changeId: HexKey): Flow<ConfederationChangeStatus?> =
        database.confederationDao().observeEventsForProposal(changeId).map { rows ->
            val change = rows.firstOrNull { it.id == changeId && it.kind == ConfederationKinds.CHANGE } ?: return@map null
            change.confederationId
        }.distinctUntilChanged().flatMapLatest { confederationId ->
            if (confederationId == null) flowOf(null) else observeChanges(confederationId).map { list -> list.firstOrNull { it.change.id == changeId } }
        }

    override suspend fun proposalIdOf(id: String): HexKey = ConfederationProfileManager.proposalOfAttempt(database, id) ?: id

    override suspend fun isAdmin(chatRoomId: String, userPublicKey: HexKey): Boolean =
        RoomAdmins.of(database, chatRoomId)?.admins?.contains(userPublicKey) == true

    override suspend fun hasInbox(groupPublicKey: HexKey): Boolean =
        mobi.giza.compose.managers.InboxReplies.hasAnnouncedKey(database, groupPublicKey)

    override suspend fun holdsAnnouncedInbox(chatRoomId: String, userPublicKey: HexKey): Boolean =
        ConfederationManager.announcedInboxKey(database, chatRoomId, userPublicKey) != null

    override suspend fun disclosure(chatRoomId: String): ConfederationManager.Disclosure? =
        ConfederationManager.disclosureFor(database, chatRoomId)

    override suspend fun nameOf(groupPublicKey: HexKey, inRoom: String?): String =
        ConfederationManager.nameOf(database, groupPublicKey, inRoom)

    override suspend fun proposeConfederation(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        invitees: List<HexKey>,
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

    /** A session still signing a statement about [proposalId] in [chatRoomId]: its statement rides beside it. */
    override fun observePendingAnswer(chatRoomId: String, proposalId: HexKey): Flow<FrostSigningSession?> =
        activeSessionsForChatRoom(chatRoomId).map { sessions ->
            sessions.firstOrNull { local ->
                local.session.stage != FrostSigningStage.COMPLETE &&
                    local.session.stage != FrostSigningStage.FAILED &&
                    ConfederationRefusal.Carried.from(database.confederationDao().getSigning(local.session.id, local.session.userPublicKey)).rumor
                        ?.let { ConfederationStatements.proposalIdOf(it) } == proposalId
            }?.session
        }
}
