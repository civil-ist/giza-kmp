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
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationProfileStatements
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.managers.ConfederationProfileRefusal
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.InboxReplies
import mobi.giza.compose.repository.ProfileChangeProblem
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

    override fun ceremonyPlan(ceremony: ConfederationCeremony): ConfederationRosterBuilder.Plan? =
        ConfederationRitualManager.planOf(ceremony)

    override suspend fun joinCeremony(proposalId: HexKey): ConfederationCeremony {
        val secret = activeIdentity.value?.nostrPrivateKey ?: throw IllegalStateException("This identity cannot take part")
        return ConfederationRitualManager.join(database, proposalId, secret.publicKey().xOnly().value.toHex(), secret.value.toByteArray())
    }

    override suspend fun joinablePlan(proposalId: HexKey): ConfederationRosterBuilder.Plan? {
        val secret = activeIdentity.value?.nostrPrivateKey ?: return null
        val joinable = ConfederationRitualManager.joinable(database, proposalId, secret.publicKey().xOnly().value.toHex())
        return (joinable as? Either.Right)?.value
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

    override suspend fun declineSigning(attemptId: String) {
        // Signed like every signing message (docs/confederation-room-removal.md, D3).
        val secret = activeIdentity.value?.nostrPrivateKey ?: return
        ConfederationSigningManager.decline(database, attemptId, secret.value.toByteArray())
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

    override fun observeProfileChanges(confederationId: HexKey): Flow<List<ConfederationProfileChangeStatus>> =
        database.confederationDao().observeEventsForConfederation(confederationId).map { rows ->
            ConfederationProfileManager.statusesFrom(rows, ConfederationProfileManager.profiles(database, confederationId), Clock.System.now().epochSeconds)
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

    override suspend fun holdsSeat(confederationId: HexKey, userPublicKey: HexKey): Boolean =
        ConfederationSigningManager.canSign(database, confederationId, userPublicKey)

    override fun observeSigningAttempts(confederationId: HexKey, userPublicKey: HexKey): Flow<List<ConfederationSigningAttempt>> =
        database.confederationCeremonyDao().observeAttempts(confederationId).map { attempts -> attempts.filter { it.userPublicKey == userPublicKey } }

    override fun observeCharterSigned(confederationId: HexKey): Flow<Boolean> =
        database.confederationDao().observeChartersOf(confederationId).map { rows -> rows.any { GroupKeyStateEvent.isSignedByRoom(it.toEvent(), confederationId) } }

    override suspend fun proposeCharter(confederationId: HexKey): String {
        val identity = activeIdentity.value ?: throw IllegalStateException("No identity is signed in")
        val secret = identity.nostrPrivateKey ?: throw IllegalStateException("This identity cannot sign")
        val (kind, tags, content) = ConfederationSigningManager.charterTemplate(database, confederationId)
            ?: throw IllegalStateException("This device holds no record of the confederation")
        return ConfederationSigningManager.propose(database, confederationId, identity.nostrPublicKey, kind, tags, content, secret.value.toByteArray()).id
    }

    override suspend fun profileChangeProblem(chatRoomId: String, userPublicKey: HexKey, confederationId: HexKey): ProfileChangeProblem? {
        val membership = ConfederationProfileManager.membership(database, confederationId) ?: return ProfileChangeProblem.NoRecord
        if (!membership.includes(chatRoomId)) return ProfileChangeProblem.NotMember
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return ProfileChangeProblem.NotMember
        if (room.chatRoom.mlsGroupState == null || room.chatRoom.leftGroupAt != null) return ProfileChangeProblem.CannotSign
        if (!FrostSigningManager.canSign(database, chatRoomId)) return ProfileChangeProblem.CannotSign
        if (RoomAdmins.of(database, chatRoomId)?.admins?.contains(userPublicKey) != true) return ProfileChangeProblem.NotAdmin
        if (ConfederationManager.announcedInboxKey(database, chatRoomId, userPublicKey) == null) return ProfileChangeProblem.NoInbox
        membership.othersThan(chatRoomId).firstOrNull { !InboxReplies.hasAnnouncedKey(database, it) }?.let {
            return ProfileChangeProblem.GroupWithoutInbox(ConfederationManager.nameOf(database, it))
        }
        return null
    }

    override suspend fun proposingGroupsFor(userPublicKey: HexKey, confederationId: HexKey): List<HexKey> {
        val membership = ConfederationProfileManager.membership(database, confederationId) ?: return emptyList()
        return membership.groups.filter { profileChangeProblem(it, userPublicKey, confederationId) == null }
    }

    override suspend fun profileBaseOf(changeId: HexKey): UserMetadata? {
        val change = ConfederationProfileManager.change(database, changeId) ?: return null
        val profiles = ConfederationProfileManager.profiles(database, change.confederation)
        val base = change.base?.let { id ->
            database.confederationDao().getEvent(id)?.toEvent()
                ?: database.groupSignedEventDao().getById(id)?.toEvent()
        }
        return base?.let(ConfederationProfileRefusal::metadataOf) ?: profiles.newestProfile?.metadata?.takeIf { change.base != null }
    }

    override suspend fun proposeProfileChange(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        confederationId: HexKey,
        tags: Array<Array<String>>,
        content: String,
    ): FrostSigningSession = ConfederationProfileManager.proposeChange(database, localChatRoom, userPublicKey, confederationId, tags, content)

    override suspend fun proposeProfileEndorsement(localChatRoom: LocalChatRoom, userPublicKey: HexKey, changeId: HexKey): FrostSigningSession =
        ConfederationProfileManager.proposeEndorsement(database, localChatRoom, userPublicKey, changeId)

    override suspend fun proposeProfileObjection(localChatRoom: LocalChatRoom, userPublicKey: HexKey, changeId: HexKey, reason: String): FrostSigningSession =
        ConfederationProfileManager.proposeObjection(database, localChatRoom, userPublicKey, changeId, reason)

    override fun observePendingProfileAnswer(chatRoomId: String, changeId: HexKey): Flow<FrostSigningSession?> =
        pendingProfileSession(chatRoomId) { rumor -> rumor.kind != ConfederationKinds.PROFILE_CHANGE && ConfederationProfileStatements.changeIdOf(rumor) == changeId }

    override fun observePendingProfileChange(chatRoomId: String, confederationId: HexKey): Flow<FrostSigningSession?> =
        pendingProfileSession(chatRoomId) { rumor -> rumor.kind == ConfederationKinds.PROFILE_CHANGE && ConfederationProfileStatements.confederationOf(rumor) == confederationId }

    private fun pendingProfileSession(chatRoomId: String, matches: (Event) -> Boolean): Flow<FrostSigningSession?> =
        database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId).map { sessions ->
            sessions.firstOrNull { local ->
                local.session.stage != FrostSigningStage.COMPLETE &&
                    local.session.stage != FrostSigningStage.FAILED &&
                    ConfederationRefusal.Carried.from(database.confederationDao().getSigning(local.session.id)).rumor
                        ?.takeIf { it.kind in ConfederationKinds.PROFILE_CHANGE_KINDS }?.let(matches) == true
            }?.session
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeProfileChange(changeId: HexKey): Flow<ConfederationProfileChangeStatus?> =
        database.confederationDao().observeEventsForProposal(changeId).map { rows ->
            val change = rows.firstOrNull { it.id == changeId && it.kind == ConfederationKinds.PROFILE_CHANGE } ?: return@map null
            change.confederationId
        }.distinctUntilChanged().flatMapLatest { confederationId ->
            if (confederationId == null) flowOf(null) else observeProfileChanges(confederationId).map { list -> list.firstOrNull { it.change.id == changeId } }
        }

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
        database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId).map { sessions ->
            sessions.firstOrNull { local ->
                local.session.stage != FrostSigningStage.COMPLETE &&
                    local.session.stage != FrostSigningStage.FAILED &&
                    ConfederationRefusal.Carried.from(database.confederationDao().getSigning(local.session.id)).rumor
                        ?.let { ConfederationStatements.proposalIdOf(it) } == proposalId
            }?.session
        }
}
