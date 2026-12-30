package mobi.giza.compose.database.repository

import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalFrostSigningSession
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.managers.CeremonyLeadership
import mobi.giza.compose.managers.ChillDkgRitualManager
import mobi.giza.compose.managers.DeviceCeremonyLeadership
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.GroupKeyStateManager
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.repository.DkgRepository
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mobi.giza.compose.identity.Identity

class DatabaseDkgRepository(
    private val database: GizaDatabase,
    private val scope: CoroutineScope,
    /**
     * The identity the app runs as. A ceremony's rows are a profile's (docs/two-profiles-in-one-group.md,
     * D3), so a screen asking about "the ceremony" means its own, and no call site can forget to say so.
     */
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
): DkgRepository {
    private val logger = Logger.withTag(TAG)

    /** [read] as the active profile, again whenever it changes; [none] while nobody is signed in. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> asActive(none: T, read: (HexKey) -> Flow<T>): Flow<T> =
        activeIdentity.map { it?.nostrPublicKey }.distinctUntilChanged().flatMapLatest { me -> me?.let(read) ?: flowOf(none) }

    private val activePublicKey: HexKey? get() = activeIdentity.value?.nostrPublicKey

    override fun observeSessionById(sessionId: String): Flow<DkgSession?> =
        asActive(null) { database.dkgSessionDao().observeSessionById(sessionId, it) }

    override fun observeSessionsForChatRoom(chatRoomId: String): Flow<List<DkgSession>> =
        asActive(emptyList()) { database.dkgSessionDao().observeSessionsForChatRoom(chatRoomId, it) }

    override suspend fun roomAwaitingCreation(session: DkgSession): String? {
        if (session.stage != DkgRitualStage.COMPLETE) return null

        val roomId = session.thresholdPublicKey
            ?.let { runCatching { SharedKeyDerivation.marmotGroupId(it) }.getOrNull() }
            ?: return null

        return roomId.takeIf { database.chatRoomDao().findChatRoomById(it) == null }
    }


    override fun observeMessages(sessionId: String): Flow<List<DkgParticipantMessage>> =
        asActive(emptyList()) { database.dkgSessionDao().observeMessages(sessionId, it) }

    override fun observeOwnSessionsForChatRoom(chatRoomId: String): Flow<List<DkgSession>> =
        asActive(emptyList()) { database.dkgSessionDao().observeOwnSessionsForChatRoom(chatRoomId, it) }
            .map { sessions -> sessions.filter { it.stage != DkgRitualStage.FAILED } }

    override suspend fun getOwnSessionsAmong(memberPublicKeys: Set<HexKey>): List<DkgSession> = try {
        // The id `NostrNip17Dao.createNip17ChatRoom` gives these people's room,
        // derived without making it.
        val me = activePublicKey ?: return emptyList()
        database.dkgSessionDao()
            .getOwnSessionsForChatRoom(ChatRoom.deriveChatRoomId(memberPublicKeys), me)
            .filter { it.stage != DkgRitualStage.FAILED }
    } catch (e: Throwable) {
        logger.e("Error reading the groups ${memberPublicKeys.size} people already share", e)
        emptyList()
    }

    override suspend fun proposeRitual(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        threshold: Int,
        parentChatRoomId: HexKey?,
        participantPublicKeys: Set<HexKey>?,
        subject: String?
    ): DkgSession? = try {
        ChillDkgRitualManager.proposeRitual(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            nostrPrivateKey = nostrPrivateKey,
            threshold = threshold,
            parentChatRoomId = parentChatRoomId,
            participantPublicKeys = participantPublicKeys,
            subject = subject
        )
    } catch (e: Throwable) {
        logger.e("Error proposing DKG ritual for ${localChatRoom.chatRoom.id}", e)
        null
    }

    override suspend fun pendingApproval(session: DkgSession): DkgApprovalStep? =
        ChillDkgRitualManager.pendingApproval(database, session)

    override suspend fun ceremonyLeadership(
        userPublicKey: HexKey,
        dkgSessionId: String?,
    ): CeremonyLeadership = DeviceCeremonyLeadership.resolveForDkg(database, userPublicKey, dkgSessionId)

    override suspend fun canAbandonCeremony(
        userPublicKey: HexKey,
        dkgSessionId: String,
    ): Boolean = DeviceCeremonyLeadership.canAbandonDkg(database, userPublicKey, dkgSessionId)

    override suspend fun proposeGroupKeyState(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        session: DkgSession
    ): FrostSigningSession? = try {
        GroupKeyStateManager.propose(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            key = session
        )
    } catch (e: Throwable) {
        // A room with no standing to propose is a bug rather than a condition,
        // and a ceremony with no key yet is a caller that got ahead of itself.
        // Neither is worth failing the room over: the group still has a working
        // chat, and the screen reports a proposal that did not open by leaving
        // the group with nothing signed and the button still there.
        logger.e("Error proposing the key state from ${localChatRoom.chatRoom.id}", e)
        null
    }

    override fun observeSigningSessions(
        chatRoomId: String
    ): Flow<List<LocalFrostSigningSession>> =
        asActive(emptyList()) { database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId, it) }

    override fun observeSigningMessages(sessionId: String): Flow<List<FrostSignerMessage>> =
        asActive(emptyList()) { database.frostSigningSessionDao().observeMessages(sessionId, it) }

    override suspend fun signingMembersOwing(session: FrostSigningSession): Set<HexKey> = try {
        FrostSigningManager.membersOwing(database = database, session = session)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        logger.e("Error reading who signing session ${session.id} is waiting on", e)
        emptySet()
    }

    override fun observeSignedGroupKeyState(dkgSessionId: String): Flow<GroupKeyState?> =
        database.groupSignedEventDao()
            .observeByKind(GroupKeyStateEvent.KIND)
            .map { signedEvents ->
                // The room this ceremony's key derives, resolved per emission
                // rather than once: the ceremony has no key until it finishes,
                // and this flow is running before it does.
                //
                // By session id, not by room. A ceremony room holds more than one
                // ceremony the moment a subgroup's admins are the whole group, and
                // a lookup by room answered about whichever the room's rule picked
                // -- for a room holding only a subgroup's ceremony, asking for the
                // room's *own* found nothing at all, and a finished subgroup with
                // a signed key state could never be created.
                // The key is public and the same on every profile's row: no owner needed.
                val subjectRoomId = database.dkgSessionDao()
                    .getCeremonyThresholdPublicKey(dkgSessionId)
                    ?.let { runCatching { SharedKeyDerivation.marmotGroupId(it) }.getOrNull() }

                subjectRoomId?.let { GroupKeyStateManager.stateAmong(signedEvents, it)?.keyState }
            }

    override suspend fun adoptGroupKeyState(chatRoomId: String): GroupKeyState? = try {
        GroupKeyStateManager.adopt(database = database, chatRoomId = chatRoomId)?.keyState
    } catch (e: Throwable) {
        // The room is made and usable either way; what it loses is the shortcut
        // from room to ceremony, and `FrostSigningManager.completedKey` still
        // rederives its way to the same key.
        logger.e("Error adopting the signed key state for $chatRoomId", e)
        null
    }

    override suspend fun proposeBirthCertificate(
        parentChatRoomId: String,
        userPublicKey: HexKey,
        session: DkgSession,
        adminPublicKeys: List<HexKey>,
        name: String,
    ): FrostSigningSession? = try {
        val parentRoom = database.chatRoomDao().findChatRoomById(parentChatRoomId)
            ?: throw IllegalStateException("No parent room $parentChatRoomId to certify from")

        SubgroupManager.proposeBirthCertificate(
            database = database,
            parentRoom = parentRoom,
            userPublicKey = userPublicKey,
            key = session,
            adminPublicKeys = adminPublicKeys,
            name = name,
        )
    } catch (e: Throwable) {
        // A device with no share of the parent's key cannot open this session,
        // and a ceremony with no key yet is a caller that got ahead of itself.
        // Neither is worth failing anything over: nothing was published, and the
        // screen reports it by leaving the rung unfinished with the button there.
        logger.e("Error proposing a birth certificate in $parentChatRoomId", e)
        null
    }

    override fun observeBirthCertificate(
        dkgSessionId: String,
        parentChatRoomId: String,
    ): Flow<GroupSignedEvent?> =
        database.groupSignedEventDao()
            .observeByKind(SubgroupBirthCertificateEvent.KIND)
            .map { signedEvents ->
                // The room the ceremony's key derives, resolved per emission
                // rather than once: the ceremony has no key until it finishes,
                // and this flow is running before it does.
                val subgroupChatRoomId = database.dkgSessionDao()
                    .getCeremonyThresholdPublicKey(dkgSessionId)
                    ?.let { runCatching { SharedKeyDerivation.marmotGroupId(it) }.getOrNull() }
                    ?: return@map null

                signedEvents
                    .filter {
                        SubgroupBirthCertificateEvent.certifies(
                            event = it.toEvent(),
                            subgroupChatRoomId = subgroupChatRoomId,
                            parentChatRoomId = parentChatRoomId,
                        )
                    }
                    .maxByOrNull { it.createdAt }
            }

    override suspend fun proposeSubgroupKeyState(
        ceremonyRoom: LocalChatRoom,
        userPublicKey: HexKey,
        session: DkgSession,
        parentChatRoomId: HexKey,
    ): FrostSigningSession? = try {
        SubgroupManager.proposeSubgroupKeyState(
            database = database,
            ceremonyRoom = ceremonyRoom,
            userPublicKey = userPublicKey,
            key = session,
            parentChatRoomId = parentChatRoomId,
        )
    } catch (e: Throwable) {
        logger.e("Error proposing the subgroup key state from ${ceremonyRoom.chatRoom.id}", e)
        null
    }

    override suspend fun abandon(localChatRoom: LocalChatRoom, sessionId: String): Boolean = try {
        ChillDkgRitualManager.abandon(
            database = database,
            localChatRoom = localChatRoom,
            sessionId = sessionId,
            userPublicKey = activePublicKey ?: return false,
        )
    } catch (e: Throwable) {
        logger.e("Error abandoning DKG ritual $sessionId", e)
        false
    }

    override suspend fun approve(
        localChatRoom: LocalChatRoom,
        sessionId: String,
        step: DkgApprovalStep,
        nostrPrivateKey: ByteArray
    ) {
        try {
            ChillDkgRitualManager.approve(
                database = database,
                localChatRoom = localChatRoom,
                sessionId = sessionId,
                // The active profile's row. Not the key the seed derives: a remote signer's host seed is
                // device-local, and a local identity that was once remote keeps that seed, so neither
                // derives the profile's key (Identity.hostKeySeed).
                userPublicKey = activePublicKey ?: localChatRoom.chatRoom.userPublicKey,
                step = step,
                nostrPrivateKey = nostrPrivateKey
            )
        } catch (e: Throwable) {
            // The ritual fails itself and tells the group; swallowing here keeps a
            // protocol fault from taking the screen down with it.
            logger.e("Error approving $step for DKG ritual $sessionId", e)
        }
    }

    companion object {
        private const val TAG = "DatabaseDkgRepository"
    }
}
