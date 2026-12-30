package mobi.giza.compose.database.repository

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mobi.giza.compose.bunker.GroupBunkerPolicy
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.FrostSignerTally
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalFrostSigningSession
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.ConfederationRefusal
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.repository.FrostSigningRepository

class DatabaseFrostSigningRepository(
    private val database: GizaDatabase,
    private val scope: CoroutineScope,
    /**
     * The identity the app runs as, whose key opens a stored proposal's manifest on resume, and
     * whose rows a screen reads: a signing session is one row per profile taking part
     * (docs/two-profiles-in-one-group.md, D3).
     */
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
): FrostSigningRepository {
    private val logger = Logger.withTag(TAG)

    /** [read] as the active profile, again whenever it changes; [none] while nobody is signed in. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> asActive(none: T, read: (HexKey) -> Flow<T>): Flow<T> =
        activeIdentity.map { it?.nostrPublicKey }.distinctUntilChanged().flatMapLatest { me -> me?.let(read) ?: flowOf(none) }

    private val activePublicKey: HexKey? get() = activeIdentity.value?.nostrPublicKey

    override suspend fun proposalNotes(chatRoomId: String, sessionId: String, events: List<Event>): List<String> =
        runCatching {
            ConfederationRefusal.notes(database, chatRoomId, sessionId, activePublicKey ?: return@runCatching emptyList(), events)
        }.getOrDefault(emptyList()) +
            runCatching {
                val user = activePublicKey?.let { database.frostSigningSessionDao().getSessionById(sessionId, it) }?.userPublicKey
                    ?: return@runCatching emptyList()
                mobi.giza.compose.managers.InboxRefusal.notes(database, chatRoomId, user, sessionId, events)
            }.getOrDefault(emptyList()) +
            runCatching { groupDmNotes(sessionId, events) }.getOrDefault(emptyList())

    /**
     * A message from the group, as an admin's device read it from the manifest: its words,
     * who it goes to and what it answers (docs/group-threshold-ecdh.md, D13). A device that
     * could not read it says only what the seals are.
     */
    private suspend fun groupDmNotes(sessionId: String, events: List<Event>): List<String> {
        if (events.none { it.kind == com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent.KIND }) return emptyList()
        val message = database.groupDmDao().getMessageBySigningSession(sessionId) ?: return emptyList()
        val rumor = Event.fromJsonOrNull(message.rumorJson) ?: return emptyList()
        val names = rumor.tags.filter { it.size >= 2 && it[0] == "p" }.map { tag ->
            database.profileDao().getProfileByPublicKey(tag[1])?.let { it.displayName?.takeIf { n -> n.isNotBlank() } ?: it.userName }
                ?: tag[1].take(8)
        }
        val answering = rumor.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
            ?.let { database.groupDmDao().getMessage(message.chatRoomId, it) }
            ?.let { Event.fromJsonOrNull(it.rumorJson)?.content }
        return listOfNotNull(
            "A message from the group: ${rumor.content}",
            "To ${names.joinToString(", ")}",
            answering?.let { "Answering: $it" },
        )
    }

    override fun observeSessionById(sessionId: String): Flow<FrostSigningSession?> =
        asActive(null) { database.frostSigningSessionDao().observeSessionById(sessionId, it) }

    override fun observeSessionsForChatRoom(chatRoomId: String): Flow<List<LocalFrostSigningSession>> =
        asActive(emptyList()) { database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId, it) }

    override fun observeSignerTalliesForChatRoom(
        chatRoomId: String
    ): Flow<List<FrostSignerTally>> =
        asActive(emptyList()) { me ->
        database.frostSigningSessionDao().observeSignerTalliesForChatRoom(
            chatRoomId = chatRoomId,
            userPublicKey = me,
            // The two kinds a proposal's progress is counted in. Asked for by
            // name so the query carries no opinion about which kinds exist.
            kinds = listOf(FrostSigningEvents.NONCE, FrostSigningEvents.PARTIAL_SIGNATURE),
            hostKeyKind = DkgRitualEvents.HOST_KEY,
        )
        }

    override fun observeMessages(sessionId: String): Flow<List<FrostSignerMessage>> =
        asActive(emptyList()) { database.frostSigningSessionDao().observeMessages(sessionId, it) }

    override fun observeShareHolders(dkgSessionId: String, generation: Int?): Flow<Set<HexKey>> =
        if (generation != null && generation > 0) {
            asActive(emptyList()) { database.keyShareDao().observeMembers(dkgSessionId, it, generation) }.map { members ->
                members
                    .filter { it.standing == ShareStanding.LIVE }
                    .map { it.memberPublicKey }
                    .toSet()
            }
        } else {
            asActive(emptyList()) { database.dkgSessionDao().observeMessages(dkgSessionId, it) }.map { messages ->
                messages
                    .filter { it.kind == DkgRitualEvents.HOST_KEY }
                    .map { it.participantPublicKey }
                    .toSet()
            }
        }

    override fun observeItems(sessionId: String): Flow<List<FrostSigningItem>> =
        asActive(emptyList()) { database.frostSigningSessionDao().observeItems(sessionId, it) }

    override suspend fun getItems(sessionId: String): List<FrostSigningItem> =
        activePublicKey?.let { database.frostSigningSessionDao().getItems(sessionId, it) }.orEmpty()

    override suspend fun getSessionById(sessionId: String): FrostSigningSession? =
        activePublicKey?.let { database.frostSigningSessionDao().getSessionById(sessionId, it) }

    override suspend fun signedEventsByKind(chatRoomId: String, kind: Kind): List<Event> =
        database.groupSignedEventDao().getByChatRoomIdAndKind(chatRoomId, kind).map { it.toEvent() }

    override suspend fun canSign(chatRoomId: String): Boolean =
        activePublicKey?.let { FrostSigningManager.canSign(database, chatRoomId, it) } ?: false

    override suspend fun storedKeyLabels(chatRoomId: String): Map<String, String> =
        database.storedSecretDao().getForChatRoom(chatRoomId).associate { it.id to it.label }

    override suspend fun storedKeyIdentities(chatRoomId: String): Map<String, mobi.giza.compose.repository.StoredSigningIdentity> =
        database.storedSecretDao().getForChatRoom(chatRoomId)
            .mapNotNull { secret ->
                secret.npub?.let { npub ->
                    secret.id to mobi.giza.compose.repository.StoredSigningIdentity(label = secret.label, npub = npub)
                }
            }
            .toMap()

    override suspend fun canSignAs(chatRoomId: String, keyId: String): Boolean {
        val secret = database.storedSecretDao().getById(keyId) ?: return false
        if (secret.chatRoomId != chatRoomId || !secret.isHeld || secret.type != mobi.giza.compose.nostr.storedsecret.StoredSecretType.NSEC) return false
        val key = database.dkgSessionDao().getSessionById(keyId, secret.userPublicKey) ?: return false
        return mobi.giza.compose.managers.ShareGenerations.canSign(database, key)
    }

    override suspend fun proposeSigning(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        signAs: String?,
    ): FrostSigningSession? = proposing(localChatRoom) {
        val key = signAs?.let { id ->
            database.dkgSessionDao().getSessionById(id, userPublicKey)
                ?.takeIf { it.origin == mobi.giza.compose.database.model.types.KeyOrigin.DEALT && it.chatRoomId == localChatRoom.chatRoom.id }
                ?: throw IllegalStateException("This group holds no stored key $id")
        }
        FrostSigningManager.proposeSigning(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            kind = kind,
            tags = tags,
            content = content,
            key = key,
        )
    }

    override suspend fun proposeExternalSigning(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long,
        signAs: String?,
    ): FrostSigningSession? {
        if (GroupBunkerPolicy.isBlockedKind(kind)) return null
        val key = if (signAs == null) {
            if (!canSign(localChatRoom.chatRoom.id)) return null
            null
        } else {
            if (!canSignAs(localChatRoom.chatRoom.id, signAs)) return null
            database.dkgSessionDao().getSessionById(signAs, userPublicKey)
                ?.takeIf { it.origin == mobi.giza.compose.database.model.types.KeyOrigin.DEALT && it.chatRoomId == localChatRoom.chatRoom.id }
                ?: return null
        }
        return proposing(localChatRoom) {
            FrostSigningManager.proposeSigning(
                database = database,
                localChatRoom = localChatRoom,
                userPublicKey = userPublicKey,
                kind = kind,
                tags = tags,
                content = content,
                createdAt = createdAt,
                key = key,
                autoApproveCoordinator = false,
            )
        }
    }

    override suspend fun abortExternalSigning(
        localChatRoom: LocalChatRoom,
        sessionId: String,
        reason: String,
    ): Boolean = FrostSigningManager.abortExternal(
        database = database,
        localChatRoom = localChatRoom,
        sessionId = sessionId,
        userPublicKey = activePublicKey ?: return false,
        reason = reason,
    )

    override suspend fun proposeSigningBatch(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        events: List<EventTemplate<*>>
    ): FrostSigningSession? = proposing(localChatRoom) {
        FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            events = events
        )
    }

    override suspend fun proposeSigningBatch(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        lead: EventTemplate<*>,
        dependents: (lead: Event) -> List<EventTemplate<*>>
    ): FrostSigningSession? = proposing(localChatRoom) {
        FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            lead = lead,
            dependents = dependents
        )
    }

    /**
     * Proposing throws when the group has no key, when this device was not in the
     * ceremony, or when a batch is empty or over the cap. All four are states the
     * UI is supposed to have checked for, so they become a null the caller
     * reports rather than a crash.
     */
    private inline fun proposing(
        localChatRoom: LocalChatRoom,
        propose: () -> FrostSigningSession
    ): FrostSigningSession? = try {
        propose()
    } catch (e: Throwable) {
        logger.e("Error proposing a signature in ${localChatRoom.chatRoom.id}", e)
        null
    }

    override suspend fun resend(localChatRoom: LocalChatRoom, sessionId: String): Boolean = try {
        FrostSigningManager.resend(
            database = database,
            localChatRoom = localChatRoom,
            sessionId = sessionId,
            userPublicKey = activePublicKey ?: return false,
        )
    } catch (e: Throwable) {
        // False rather than rethrown, for the reason `approve` swallows: a
        // resend is a repair, and a repair that takes the screen down with it is
        // worse than one that did not happen.
        logger.e("Error resending signing session $sessionId", e)
        false
    }

    override suspend fun resendAll(
        localChatRoom: LocalChatRoom,
        sessionIds: List<String>
    ): Int = try {
        FrostSigningManager.resendAll(
            database = database,
            localChatRoom = localChatRoom,
            sessionIds = sessionIds,
            userPublicKey = activePublicKey ?: return 0,
        )
    } catch (e: Throwable) {
        // Zero rather than rethrown, as a single resend swallows and for the
        // same reason. Whatever went out before the throw is already out; what
        // this loses is the count, and a repair that takes the screen down with
        // it is worse than one that undercounted.
        logger.e("Error asking again about ${sessionIds.size} signing session(s)", e)
        0
    }

    override suspend fun membersOwing(session: FrostSigningSession): Set<HexKey> = try {
        FrostSigningManager.membersOwing(database = database, session = session)
    } catch (e: Throwable) {
        // Empty rather than rethrown: this is read on every emission of the
        // signing screen, and a session whose ceremony cannot be read should
        // offer no knock rather than take the screen down.
        logger.e("Error reading who signing session ${session.id} is waiting on", e)
        emptySet()
    }

    override suspend fun resumeAnswered(localChatRoom: LocalChatRoom) {
        try {
            // The key the inbound path opens a message from the group with, so a stored one is read
            // and asked about rather than held for a key nothing will hand it again.
            val hostKeySeed = activeIdentity.value
                ?.takeIf { it.nostrPublicKey.equals(localChatRoom.chatRoom.userPublicKey, ignoreCase = true) }
                ?.hostKeySeed
            // The room's holder's sessions: one profile holds a room until rooms are memberships
            // (docs/two-profiles-in-one-group.md, slices 2-3).
            FrostSigningManager.resumeAnswered(
                database = database,
                localChatRoom = localChatRoom,
                userPublicKey = localChatRoom.chatRoom.userPublicKey,
                nostrPrivateKey = hostKeySeed,
            )
        } catch (e: Throwable) {
            // Each session already settles its own failure inside `advance`, so
            // anything reaching here is the sweep itself, and a repair that
            // takes the room down with it is worse than one that did not happen.
            logger.e("Error resuming signing sessions in ${localChatRoom.chatRoom.id}", e)
        }
    }

    override suspend fun approve(localChatRoom: LocalChatRoom, sessionId: String) {
        try {
            FrostSigningManager.approve(
                database = database,
                localChatRoom = localChatRoom,
                sessionId = sessionId,
                userPublicKey = activePublicKey ?: return,
            )
        } catch (e: Throwable) {
            // The session fails itself and tells the group; swallowing here keeps a
            // protocol fault from taking the screen down with it.
            logger.e("Error approving signing session $sessionId", e)
        }
    }

    override suspend fun decline(localChatRoom: LocalChatRoom, sessionId: String) {
        try {
            FrostSigningManager.decline(
                database = database,
                localChatRoom = localChatRoom,
                sessionId = sessionId,
                userPublicKey = activePublicKey ?: return,
            )
        } catch (e: Throwable) {
            logger.e("Error declining signing session $sessionId", e)
        }
    }

    override fun unsignedEvents(items: List<FrostSigningItem>): List<Event> =
        items.map { Event.fromJson(it.unsignedEventJson) }

    override fun signedEvents(items: List<FrostSigningItem>): List<Event> =
        FrostSigningManager.signedEvents(items)

    companion object {
        private const val TAG = "DatabaseFrostSigningRepository"
    }
}
