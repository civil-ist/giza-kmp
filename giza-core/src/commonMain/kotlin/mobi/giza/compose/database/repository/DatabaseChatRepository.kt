package mobi.giza.compose.database.repository

import androidx.room3.withWriteTransaction
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import mobi.giza.compose.repository.GroupMadeHere
import mobi.giza.compose.repository.AdminRoom
import mobi.giza.compose.nostr.NotesToSelf
import mobi.giza.compose.managers.NotesToSelfDeletion
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.GroupNostrProfile
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.PromotionEvents
import com.vitorpamplona.quartz.nip01Core.core.Event
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import mobi.giza.compose.nostr.DeliveryReceipt
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import mobi.giza.compose.managers.matchesSigningRequest
import mobi.giza.compose.managers.AccountDevicesActivationResult
import mobi.giza.compose.managers.AdminGovernance
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.PromotionManager
import mobi.giza.compose.managers.GovernanceFollowThrough
import mobi.giza.compose.managers.MemberActionContext
import mobi.giza.compose.managers.MemberActionPolicy
import mobi.giza.compose.managers.MemberActionRoom
import mobi.giza.compose.managers.MarmotInboundManager
import mobi.giza.compose.managers.AdminFlags
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.managers.CeremonyFollowThrough
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatReaction
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalGroupKeyState
import mobi.giza.compose.database.model.types.MarmotReindexReport
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toKeyPair
import mobi.giza.compose.managers.CeremonyLeadership
import mobi.giza.compose.managers.DeviceCeremonyLeadership
import mobi.giza.compose.managers.ShareRefreshManager
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.repository.model.MemberActionOption
import mobi.giza.compose.managers.RotationHold
import mobi.giza.compose.managers.RoomAdmins
import mobi.giza.compose.repository.model.MemberActionBlocker
import mobi.giza.compose.repository.model.SharesSummary
import mobi.giza.compose.repository.model.RotationPreview
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareRefreshStage
import mobi.giza.compose.database.model.types.ShareRefreshApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.managers.ShareGenerations
import mobi.giza.compose.managers.ShareRepairManager
import mobi.giza.compose.managers.ChronicleManager
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.ConfederationRitualManager
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.managers.ConfederationFormation
import mobi.giza.compose.managers.GroupEcdhManager
import mobi.giza.compose.managers.GroupKeyStateManager
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.nostr.MarmotProfile
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent

/** How often the group's direct-message rounds are swept while the app runs (docs/group-threshold-ecdh.md, Phase 5). */
private val GROUP_DM_SWEEP_INTERVAL = kotlin.time.Duration.parse("20s")

/** A recipient's completely signed output, ready for the all-recipients persistence transaction. */
private data class PreparedGiftWrap(
    val seal: SealEvent,
    val wrap: GiftWrapEvent,
    val receiver: PTag,
)

/**
 * @param activeIdentity the identity the app runs as. Read by the one write here that
 *   has to sign as it -- creating a direct-message room on the current profile puts
 *   an account identity proof in the creator's leaf -- and by nothing else; a caller
 *   that has only the public key still gets a legacy room without it.
 */
class DatabaseChatRepository(
    private val database: GizaDatabase,
    private val scope: CoroutineScope,
    private val activeIdentity: StateFlow<Identity?> = MutableStateFlow(null),
    /**
     * Takes the files of a room deleted by hand with it: their torrents, files and Blossom copies
     * (docs/p2p-media-webtorrent.md, D9). Returns how many it kept, to be tried again by the
     * sweeper. Called in [scope], so leaving the screen does not cut it short. Keeps everything
     * by default, where no runtime runs.
     */
    private val onAttachmentsDeleted: suspend (List<mobi.giza.compose.database.model.ChatAttachment>) -> Int = { it.size },
): mobi.giza.compose.repository.ChatRepository {
    val logger = Logger.withTag(TAG)

    /**
     * Whose ceremony and signing rows a screen reads: the active profile's. Each is one row per
     * profile taking part (docs/two-profiles-in-one-group.md, D3).
     */
    private val activePublicKey: HexKey? get() = activeIdentity.value?.nostrPublicKey

    /** The active profile, or with none [chatRoomId]'s holder, who is the profile while a room has one. */
    private suspend fun readerOf(chatRoomId: String): HexKey? =
        activePublicKey ?: database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom?.userPublicKey

    @kotlin.concurrent.Volatile
    internal var beforeLinkPreviewEnqueueWriteForTest: (suspend () -> Unit)? = null
    internal var sendClockEpochSecondsForTest: (() -> Long)? = null

    @kotlin.concurrent.Volatile
    internal var beforePersistSealedGiftWrapForTest: (suspend () -> Unit)? = null

    override suspend fun createMarmotGroup(
        ceremony: DkgSession,
        ceremonyRoom: LocalChatRoom,
        keyPair: KeyPair,
    ): MarmotGroupCreation.Outcome = MarmotGroupCreation.createFor(
        database = database,
        chatRepository = this,
        ceremony = ceremony,
        ceremonyRoom = ceremonyRoom,
        keyPair = keyPair,
        signer = activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(keyPair.pubKey.toHex(), ignoreCase = true) }
            ?.signer,
    )

    override suspend fun finishFoundingInvite(
        ceremony: DkgSession,
        ceremonyRoom: LocalChatRoom,
    ): MarmotGroupCreation.FoundingInvite = MarmotGroupCreation.finishFoundingInvite(
        database = database,
        chatRepository = this,
        ceremony = ceremony,
        ceremonyRoom = ceremonyRoom,
    )

    override suspend fun finishFoundingInvite(chatRoomId: String): MarmotGroupCreation.FoundingInvite {
        val (ceremony, ceremonyRoom) = MarmotGroupCreation.ceremonyOf(database, chatRoomId, checkNotNull(activePublicKey) { "No identity is signed in" })
            ?: return MarmotGroupCreation.FoundingInvite.NothingToDo
        return finishFoundingInvite(ceremony, ceremonyRoom)
    }

    override suspend fun uninvitedFounders(localChatRoom: LocalChatRoom): Set<HexKey> = try {
        MarmotGroupCreation.ceremonyOf(database, localChatRoom.chatRoom.id, activePublicKey ?: return emptySet())
            ?.let { (ceremony, ceremonyRoom) ->
                MarmotGroupCreation.uninvitedFounders(database, localChatRoom, ceremony, ceremonyRoom)
            }
            .orEmpty()
    } catch (e: Throwable) {
        logger.e("Error reading who ${localChatRoom.chatRoom.id}'s founding invite missed", e)
        emptySet()
    }

    override suspend fun adminRoomsOf(chatRoomId: String): List<AdminRoom> = try {
        // The room's own ceremonies, not a subgroup's it hosted: a subgroup's key
        // makes the subgroup's room, which is not one of this room's groups. Every
        // one that finished, since the same people may have made several groups here.
        database.dkgSessionDao().getOwnSessionsForChatRoom(chatRoomId, readerOf(chatRoomId) ?: return emptyList())
            .filter { it.stage == DkgRitualStage.COMPLETE }
            .mapNotNull { ceremony ->
                val roomId = ceremony.thresholdPublicKey
                    ?.let { SharedKeyDerivation.marmotGroupId(it) }
                    ?.takeIf { it != chatRoomId }
                    ?: return@mapNotNull null
                val room = database.chatRoomDao().findChatRoomById(roomId) ?: return@mapNotNull null
                AdminRoom(name = room.chatRoom.subject ?: ceremony.subject, chatRoomId = roomId)
            }
            .distinctBy { it.chatRoomId }
    } catch (e: Throwable) {
        logger.e("Error finding the admin rooms of $chatRoomId", e)
        emptyList()
    }

    override suspend fun groupsMadeIn(chatRoomId: String): List<GroupMadeHere> = try {
        val roomSubject = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom?.subject
        database.dkgSessionDao().getOwnSessionsForChatRoom(chatRoomId, readerOf(chatRoomId) ?: return emptyList())
            .filter { it.stage != DkgRitualStage.FAILED }
            .map { ceremony ->
                val roomId = ceremony.thresholdPublicKey
                    ?.takeIf { ceremony.stage == DkgRitualStage.COMPLETE }
                    ?.let { SharedKeyDerivation.marmotGroupId(it) }
                GroupMadeHere(
                    dkgSessionId = ceremony.id,
                    name = ceremony.subject ?: roomSubject,
                    status = when {
                        roomId == null -> GroupMadeHere.Status.KeyCeremonyRunning
                        database.chatRoomDao().findChatRoomById(roomId) == null -> GroupMadeHere.Status.WaitingForRoom
                        else -> GroupMadeHere.Status.Ready(roomId)
                    },
                )
            }
    } catch (e: Throwable) {
        logger.e("Error listing the groups made in $chatRoomId", e)
        emptyList()
    }

    override suspend fun reconcileAdminFlags(): Int = AdminFlags.reconcileAll(database)

    override suspend fun followThroughCeremonies(keyPair: KeyPair) = kotlinx.coroutines.coroutineScope {
        val matchingIdentity = activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(keyPair.pubKey.toHex(), ignoreCase = true) }
        val hostSeed = matchingIdentity?.hostKeySeed ?: keyPair.privKey
        val signer = matchingIdentity?.signer ?: keyPair.privKey?.let { NostrSignerInternal(KeyPair(privKey = it)) }
        val confederationActor = if (hostSeed != null && signer != null) {
            mobi.giza.compose.managers.ConfederationActor(hostSeed, signer)
        } else null
        launch { CeremonyFollowThrough.observe(database = database, chatRepository = this@DatabaseChatRepository, keyPair = keyPair) }
        // What a governed room's signed changes need after they land: a rotation
        // without a demoted member, a promotion's next steps.
        // docs/member-admin-promotion.md, Phases 8 and 9.
        launch { GovernanceFollowThrough.observe(database = database, keyPair = keyPair, hostKeySeed = hostSeed) }
        // A confederation's key ceremony this device joined, moved as far as its stored
        // messages allow, as ChillDKG's are on resume. docs/confederation.md, Phase 11.
        // A change to a formed confederation's profile its groups endorsed, signed by the
        // confederation with nobody asked. docs/confederation-profile.md, D6.
        launch { mobi.giza.compose.managers.ConfederationChangeFollowThrough.observe(database = database, keyPair = keyPair, actor = confederationActor) }
        // Each group's admins carrying the confederation's signing between the group's room and
        // the other groups' inboxes. docs/confederation-room-removal.md, D4.
        launch { mobi.giza.compose.managers.ConfederationBridge.observe(database = database, keyPair = keyPair, signer = signer) }
        confederationActor?.let { actor ->
            val me = keyPair.pubKey.toHex()
            // The key ceremony of a proposal every group accepted, joined with nobody asked:
            // each group's signed acceptance already named its admins.
            // docs/confederation-auto-join.md.
            launch { ConfederationRitualManager.observeAndJoin(database, me, actor) }
            launch {
                runCatching { ConfederationRitualManager.resumeRunning(database, me, actor) }
                    .onFailure { logger.e("Could not resume confederation ceremonies", it) }
                // An attempt this device was signing in cannot survive a restart: ended out loud.
                runCatching { ConfederationSigningManager.resumeRunning(database, me, actor) }
                    .onFailure { logger.e("Could not resume confederation signing", it) }
                // Also open any signing proposals or messages heard before this identity activated.
                runCatching { ConfederationSigningManager.drainHeard(database, me, actor) }
                    .onFailure { logger.e("Could not drain heard confederation signing", it) }
            }
        }
        // The rounds that open and write a group's direct messages: restarted where a
        // refresh overtook them, owed partials sent, ready ones combined. Messages move
        // them as they arrive; this catches what a dead app or a missed message left.
        // docs/group-threshold-ecdh.md, Phase 5.
        hostSeed?.let { secret ->
            launch {
                while (true) {
                    runCatching { GroupEcdhManager.sweep(database, keyPair.pubKey.toHex(), secret) }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            logger.e("Could not sweep the group's direct messages", it)
                        }
                    kotlinx.coroutines.delay(GROUP_DM_SWEEP_INTERVAL)
                }
            }
        }
        Unit
    }

    override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> {
        return database.chatRoomDao().observeChatRoomListByUserPublicKey(publicKey)
    }

    override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> =
        database.chatRoomDao().observeChatRoomSummaryListByUserPublicKey(publicKey)

    override suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> =
        database.chatRoomDao().getChatRoomSummaryListByUserPublicKey(publicKey)

    override suspend fun markChatRoomRead(chatRoomId: String) {
        database.notificationDao().markAllRead(chatRoomId)
    }

    override fun observeUnreadCounts(publicKey: String): Flow<Map<String, mobi.giza.compose.database.dao.RoomUnread>> =
        database.notificationDao().observeUnreadCounts(publicKey)
            .map { counts -> counts.associateBy { it.chatRoomId } }

    override suspend fun setChatRoomNotifications(chatRoomId: String, notifications: String) {
        database.notificationDao().setNotifications(chatRoomId, notifications)
    }

    override fun observeChatAttachments(chatRoomId: String) = database.chatAttachmentDao().observeByChatRoomId(chatRoomId)

    override suspend fun setChatRoomBlossomServer(chatRoomId: String, serverUrl: String?) {
        database.chatRoomDao().setBlossomServerUrl(chatRoomId, serverUrl)
    }

    override fun observeBlossomServersOf(publicKey: HexKey) =
        database.nostrEventDao()
            .observeNostrEventsByPublicKeyAndKind(publicKey.lowercase(), mobi.giza.compose.nostr.media.BlossomServerListSync.KIND)
            .map { mobi.giza.compose.nostr.media.BlossomServerListSync.serversOf(it, publicKey) }
            .distinctUntilChanged()

    override suspend fun requestBlossomServerList(publicKey: HexKey) {
        val relayList = database.nostrEventDao()
            .getNostrEventsByPublicKeyAndKind(publicKey.lowercase(), com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent.KIND)
            .maxByOrNull { it.createdAt }
        database.synchronizeNostrEventRequestDao().insert(
            mobi.giza.compose.nostr.media.BlossomServerListSync.requests(publicKey, relayList)
        )
    }

    override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> {
        return database.chatRoomDao().getChatRoomListByUserPublicKey(publicKey)
    }

    override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? {
        return database.chatRoomDao().findChatRoomById(id)
    }

    override suspend fun requestGroupHistoryIfMissing(
        chatRoomId: String,
        userPublicKey: HexKey
    ): Boolean = ChronicleManager.requestIfEmpty(
        database = database,
        chatRoomId = chatRoomId,
        userPublicKey = userPublicKey,
    )

    override suspend fun groupKeyState(chatRoomId: String): LocalGroupKeyState? =
        database.groupKeyStateDao().getLocalByChatRoomId(chatRoomId)

    override suspend fun signedGroupKeyStateEvent(chatRoomId: String): GroupSignedEvent? = try {
        GroupKeyStateManager.signedEventFor(database, chatRoomId)
    } catch (e: Throwable) {
        // Reading it walks every key state this device holds through the same
        // checks that let one be believed in the first place, and one that will
        // not derive throws rather than answering. The screen wants to draw
        // either way -- what it loses is the copyable event, not the room.
        logger.e("Error reading the signed key state event for $chatRoomId", e)
        null
    }

    override suspend fun groupNostrProfile(chatRoomId: String): GroupNostrProfile? = try {
        GroupNostrProfile.newestAmong(
            signedEvents = database.groupSignedEventDao()
                .getByChatRoomIdAndKind(chatRoomId, MetadataEvent.KIND),
            chatRoomId = chatRoomId,
        )
    } catch (e: Throwable) {
        // Reading one parses content off the wire and checks a signature, and a
        // room that shows no profile is wrong and survivable where one that will
        // not open is neither -- the same trade the readings above make.
        logger.e("Error reading the nostr profile of $chatRoomId", e)
        null
    }

    override suspend fun groupPosts(chatRoomId: String): List<GroupPost> = try {
        GroupPost.newestFirstAmong(
            signedEvents = database.groupSignedEventDao()
                .getByChatRoomIdAndKind(chatRoomId, TextNoteEvent.KIND),
            chatRoomId = chatRoomId,
        )
    } catch (e: Throwable) {
        logger.e("Error reading the posts of $chatRoomId", e)
        emptyList()
    }

    override suspend fun groupRelayLists(chatRoomId: String): List<GroupRelayList> =
        // One query per set rather than one for the room: the four kinds are
        // indexed, and a room's whole signed history is every statement it has
        // ever agreed. Not caught, unlike the readings above: four unsigned sets
        // would lose the Blocked list, and broadcast routes by it.
        GroupRelaySet.entries.map { set ->
            GroupRelayList.newestAmong(
                signedEvents = database.groupSignedEventDao().getByChatRoomIdAndKind(chatRoomId, set.kind),
                chatRoomId = chatRoomId,
                set = set,
            )
        }

    override suspend fun groupSignedEvents(chatRoomId: String, kind: Kind): List<GroupSignedEvent> =
        database.groupSignedEventDao().getByChatRoomIdAndKind(chatRoomId, kind)

    override suspend fun groupSignedEvent(chatRoomId: String, id: HexKey): GroupSignedEvent? = try {
        database.groupSignedEventDao().getById(id)?.takeIf { it.chatRoomId == chatRoomId }
    } catch (e: Throwable) {
        logger.e("Error reading the signed event $id of $chatRoomId", e)
        null
    }


    override suspend fun subgroupsOf(chatRoomId: String): List<SubgroupManager.Subgroup> = try {
        SubgroupManager.subgroupsOf(database, chatRoomId)
    } catch (e: Throwable) {
        // A room that shows no subgroups is wrong and survivable; one that will
        // not open because reading them threw is neither.
        logger.e("Error reading the subgroups of $chatRoomId", e)
        emptyList()
    }

    override suspend fun parentsOf(chatRoomId: String): List<HexKey> = try {
        SubgroupManager.parentsOf(database, chatRoomId)
    } catch (e: Throwable) {
        logger.e("Error reading the parents of $chatRoomId", e)
        emptyList()
    }

    override suspend fun groupDmRow(chatRoomId: String, userPublicKey: HexKey): mobi.giza.compose.repository.model.GroupDmRow? {
        val key = FrostSigningManager.completedKey(database, chatRoomId, userPublicKey) ?: return null
        val receives = mobi.giza.compose.managers.GroupDmRelays.relaysOf(database, chatRoomId) != null
        val admin = RoomAdmins.of(database, chatRoomId)?.admins?.contains(userPublicKey) == true &&
            ShareGenerations.active(database, key).signerIds.containsKey(userPublicKey)
        return when {
            admin && receives -> mobi.giza.compose.repository.model.GroupDmRow.Messages(
                unread = database.groupDmDao().countUnread(chatRoomId)
            )
            admin -> mobi.giza.compose.repository.model.GroupDmRow.OpenMessages
            receives -> mobi.giza.compose.repository.model.GroupDmRow.ReceivesMessages
            else -> null
        }
    }

    override suspend fun inboxSummary(localChatRoom: LocalChatRoom): mobi.giza.compose.repository.model.InboxRowSummary? {
        if (localChatRoom.chatRoom.mlsGroupState == null) return null
        val roomId = localChatRoom.chatRoom.id
        val user = localChatRoom.chatRoom.userPublicKey
        val holds = database.inboxKeyDao().getKeys(roomId, user).any { it.secretKey != null }
        val running = database.inboxKeyDao().getRunningCeremoniesIn(roomId, user).any { it.isParticipant() }
        val canSetUp = !holds && !running &&
            mobi.giza.compose.managers.InboxKeyRitualManager.refusal(database, localChatRoom, user) == null
        if (!holds && !running && !canSetUp) return null
        val unread = if (holds) database.groupInboxDao().getMessages(roomId).count { !it.outgoing && it.readAt == null } else 0
        return mobi.giza.compose.repository.model.InboxRowSummary(holdsKey = holds, unread = unread, ceremonyRunning = running, canSetUp = canSetUp)
    }

    override suspend fun confederationProposalCount(chatRoomId: String): Int =
        database.confederationDao().getProposalsNaming(chatRoomId).size

    override suspend fun memberConfederations(chatRoomId: String): List<Pair<String, String>> = try {
        mobi.giza.compose.managers.ConfederationProfileManager.confederationsOf(database, chatRoomId).mapNotNull { id ->
            mobi.giza.compose.managers.ConfederationProfileManager.membership(database, id)?.let { id to it.name }
        }
    } catch (e: Throwable) {
        logger.e("Error reading the confederations of $chatRoomId", e)
        emptyList()
    }

    override suspend fun canSignAsConfederation(chatRoomId: String, confederationId: HexKey): Boolean {
        val me = activeIdentity.value?.takeIf { it.canSign }?.nostrPublicKey ?: return false
        return mobi.giza.compose.managers.ConfederationProfileManager.changeProblem(database, chatRoomId, me, confederationId) == null
    }

    override suspend fun proposeAsConfederation(
        localChatRoom: LocalChatRoom,
        confederationId: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
    ): String {
        val identity = activeIdentity.value ?: throw IllegalStateException("No identity is signed in")
        return mobi.giza.compose.managers.ConfederationProfileManager.proposeChange(
            database, localChatRoom, identity.nostrPublicKey, confederationId, tags, content, kind = kind,
        ).id
    }

    override suspend fun confederationByline(confederationId: HexKey): Pair<mobi.giza.compose.nostr.GroupNostrProfile?, String>? {
        val membership = mobi.giza.compose.managers.ConfederationProfileManager.membership(database, confederationId) ?: return null
        return mobi.giza.compose.managers.ConfederationProfileManager.profiles(database, confederationId).newestProfile to membership.name
    }

    override suspend fun canSign(chatRoomId: String): Boolean = try {
        FrostSigningManager.canSign(database, chatRoomId, activePublicKey ?: return false)
    } catch (e: Throwable) {
        logger.e("Error reading whether $chatRoomId can sign", e)
        false
    }

    override suspend fun refuseSubgroup(
        parentChatRoomId: String,
        adminPublicKeys: Set<HexKey>,
        coordinatorPublicKey: HexKey,
    ): String? = try {
        val parentRoom = database.chatRoomDao().findChatRoomById(parentChatRoomId)
            ?: return "Couldn't load this group."

        SubgroupManager.refuseSubgroup(
            database = database,
            parentRoom = parentRoom,
            adminPublicKeys = adminPublicKeys,
            coordinatorPublicKey = coordinatorPublicKey,
        )
    } catch (e: Throwable) {
        // A refusal that cannot be computed has to refuse. The alternative is
        // opening a ceremony whose guards never ran.
        logger.e("Error checking whether $parentChatRoomId can take a subgroup", e)
        "Couldn't check this subgroup. Please try again."
    }
    override suspend fun getAllParticipantsWithPubKey(publicKey: HexKey): List<Participant> {
        return database.participantDao().findParticipantByPublicKey(publicKey)
    }

    override suspend fun findDirectMessageRoom(userPublicKey: HexKey, peerPublicKey: HexKey): LocalChatRoom? {
        val theTwoOfUs = setOf(userPublicKey, peerPublicKey)
        var fallbackNip17Room: LocalChatRoom? = null

        for (participant in database.participantDao().findParticipantByPublicKey(peerPublicKey)) {
            val localChatRoom = database.chatRoomDao().findChatRoomById(participant.chatRoomId) ?: continue
            val members = localChatRoom.localParticipants.map { it.participant.participantPublicKey }.toSet()
            if (members != theTwoOfUs) continue

            // Ignore named group/ceremony rooms, NIP-17 rooms hosting a DKG ceremony,
            // and keyed/governed groups so a 2-person group is never mistaken for a DM.
            if (!localChatRoom.chatRoom.subject.isNullOrBlank()) continue
            if (database.dkgSessionDao().getOwnSessionsForChatRoom(localChatRoom.chatRoom.id, userPublicKey).isNotEmpty()) continue

            if (localChatRoom.chatRoom.mlsGroupState != null) {
                val mlsGroup = runCatching { localChatRoom.chatRoom.toMlsGroup() }.getOrNull() ?: continue
                if (AdminGovernance.isKeyedRoom(mlsGroup)) continue
                return localChatRoom
            }
            if (fallbackNip17Room == null) {
                fallbackNip17Room = localChatRoom
            }
        }

        return fallbackNip17Room
    }
    override suspend fun getChatMessageListByChatRoomId(chatRoomId: String): List<LocalChatMessage> {
        return database.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId)
    }

    override suspend fun findQuotedMessage(chatRoomId: String, rowId: Long?, eventIds: List<HexKey>): LocalChatMessage? {
        rowId?.let { id -> database.chatMessageDao().getLocalChatMessageInRoom(chatRoomId, id)?.let { return it } }
        if (eventIds.isEmpty()) return null
        return database.chatMessageDao().getLocalChatMessageInRoomByEventIds(chatRoomId, eventIds.map { it.lowercase() })
    }

    override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>> {
        return database.chatMessageDao().observeChatMessagesByChatRoomId(
            chatRoomId,
            mobi.giza.compose.nostr.ChatThreads.ATTACHABLE_TYPES.toList(),
            limit,
        )
    }

    override fun observeThreadSummaries(chatRoomId: String): Flow<Map<HexKey, mobi.giza.compose.nostr.ChatThreads.ThreadSummary>> =
        database.chatMessageDao()
            .observeThreadSummaries(
                chatRoomId,
                mobi.giza.compose.nostr.ChatThreads.ATTACHABLE_TYPES.toList(),
                mobi.giza.compose.nostr.ChatThreads.NON_REPLY_TYPES.toList(),
            )
            .map { rows ->
                rows.mapNotNull { row ->
                    val rootId = mobi.giza.compose.nostr.ChatThreads.normalizeEventIdOrNull(row.rootId) ?: return@mapNotNull null
                    rootId to mobi.giza.compose.nostr.ChatThreads.ThreadSummary(
                        replyCount = row.replyCount,
                        noticeCount = row.total - row.replyCount,
                        lastReplyAt = row.lastReplyAt,
                    )
                }.toMap()
            }
            .distinctUntilChanged()

    override fun observeThread(chatRoomId: String, rootId: HexKey): Flow<List<LocalChatMessage>> =
        database.chatMessageDao().observeThread(
            chatRoomId,
            rootId.lowercase(),
            mobi.giza.compose.nostr.ChatThreads.ATTACHABLE_TYPES.toList(),
        )

    override fun observeApprovalLines(chatRoomId: String): Flow<List<LocalChatMessage>> =
        database.chatMessageDao().observeApprovalLines(
            chatRoomId,
            mobi.giza.compose.database.model.ChatMessage.AGENT_APPROVAL_TYPES.toList(),
        )

    override fun observeChatPreferences(userPublicKey: HexKey): Flow<mobi.giza.compose.database.model.ChatPreferences> =
        LinkPreviewSettingsStore(database).observe(userPublicKey)

    override suspend fun answerLinkPreviewNotice(userPublicKey: HexKey, turnOff: Boolean) =
        LinkPreviewSettingsStore(database).answerNotice(userPublicKey, turnOff)

    override fun observeNip17RumorAliasesByChatRoomId(chatRoomId: String): Flow<Map<HexKey, HexKey>> =
        database.giftWrapPayloadDao()
            .observeFiledByChatRoomAndKind(chatRoomId, ChatMessageEvent.KIND)
            .map { it.toRumorAliasMap() }

    override fun observeChatReactionsByChatRoomId(chatRoomId: String): Flow<List<ChatReaction>> =
        combine(
            database.chatReactionDao().observeByChatRoomId(chatRoomId),
            database.giftWrapPayloadDao().observeFiledByChatRoomAndKind(chatRoomId, ChatMessageEvent.KIND),
        ) { reactions, nip17MessagePayloads ->
            // Inbound NIP-17 messages store `ChatMessage.giftWrapPayloadId = seal.id`, while
            // NIP-25 reactions reference the canonical NIP-59 rumor hash. Map rumor -> local row id
            // for UI attachment without mutating stored protocol IDs.
            val payloadIdByRumorId = nip17MessagePayloads.toRumorAliasMap()
            if (payloadIdByRumorId.isEmpty()) {
                reactions
            } else {
                reactions.map { reaction ->
                    val mappedTarget = payloadIdByRumorId[reaction.targetEventId.lowercase()]
                    if (mappedTarget != null) reaction.copy(targetEventId = mappedTarget) else reaction
                }
            }
        }

    private fun List<GiftWrapPayload>.toRumorAliasMap(): Map<HexKey, HexKey> = buildMap {
        for (payload in this@toRumorAliasMap) {
            val localId = payload.id.lowercase()
            val rumorId = payload.rumorEventId()
            if (rumorId != localId) {
                put(rumorId, localId)
            }
        }
    }

    override suspend fun toggleReaction(
        localChatRoom: LocalChatRoom,
        targetMessage: ChatMessage,
        emoji: String,
    ): Boolean {
        require(localChatRoom.chatRoom.leftGroupAt == null) {
            "Cannot react in a room this identity has left"
        }
        val normalizedEmoji = requireNotNull(ChatReactions.normalizeContentOrNull(emoji)) {
            "Invalid reaction emoji"
        }
        val fallbackTargetId = ChatReactions.targetEventIdFor(targetMessage)
        val roomId = localChatRoom.chatRoom.id
        val userPublicKey = localChatRoom.chatRoom.userPublicKey
        val userLower = userPublicKey.lowercase()
        val targetEmojiKey = ChatReactions.emojiKey(normalizedEmoji)
        val isMlsGroup = localChatRoom.chatRoom.mlsGroupState != null
        if (isMlsGroup) {
            requireNotNull(fallbackTargetId) {
                "Message ${targetMessage.id} does not support reactions"
            }
        }

        return database.withWriteTransaction {
            val targetEventId = requireNotNull(
                if (!isMlsGroup) {
                    targetMessage.giftWrapPayloadId
                        ?.let { database.giftWrapPayloadDao().getById(it)?.rumorEventId() }
                        ?: fallbackTargetId
                } else {
                    fallbackTargetId
                }
            ) {
                "Message ${targetMessage.id} does not support reactions"
            }
            val existing = database.chatReactionDao()
                .getByTargetAndReactor(roomId, targetEventId, userLower)
                .filter { ChatReactions.emojiKey(it.emoji) == targetEmojiKey }

            if (existing.isNotEmpty()) {
                val deletionIds = existing.map { it.eventId }
                existing.forEach { database.chatReactionDao().deleteByEventId(it.eventId) }

                if (isMlsGroup) {
                    val tags = ChatReactions.assembleMarmotDeletionTags(deletionIds)
                    val (createdAt, eventId) = nextUniqueMarmotEvent(
                        pubKey = userPublicKey,
                        kind = DeletionRequestEvent.KIND,
                        tags = tags,
                        content = "",
                    )
                    database.marmotInnerEventDao().upsert(
                        MarmotInnerEvent(
                            id = eventId,
                            publicKey = userPublicKey,
                            createdAt = Instant.fromEpochSeconds(createdAt),
                            tags = tags,
                            content = "",
                            chatRoomId = roomId,
                            kind = DeletionRequestEvent.KIND,
                            directMessageRecipientPublicKey = null,
                        )
                    )
                } else {
                    val receiverTags = nip17ReceiverTags(localChatRoom)
                    val baseTags = ChatReactions.assembleNip17DeletionTags(receiverTags, deletionIds)
                    val (createdAt, stampedTags, payloadId) = nextUniqueNip17Event(
                        chatRoomId = roomId,
                        pubKey = userPublicKey,
                        kind = DeletionRequestEvent.KIND,
                        baseTags = baseTags,
                        content = "",
                    )
                    database.giftWrapPayloadDao().upsert(
                        GiftWrapPayload(
                            id = payloadId,
                            kind = DeletionRequestEvent.KIND,
                            tags = stampedTags,
                            createdAt = Instant.fromEpochSeconds(createdAt),
                            content = "",
                            chatRoomId = roomId,
                            publicKey = userPublicKey,
                        )
                    )
                }
                false
            } else {
                if (isMlsGroup) {
                    val tags = ChatReactions.assembleMarmotReactionTags(
                        targetEventId = targetEventId,
                        targetAuthorPubKey = targetMessage.senderPublicKey,
                        targetKind = ChatEvent.KIND,
                    )
                    val (createdAt, eventId) = nextUniqueMarmotEvent(
                        pubKey = userPublicKey,
                        kind = ReactionEvent.KIND,
                        tags = tags,
                        content = normalizedEmoji,
                    )
                    val createdInstant = Instant.fromEpochSeconds(createdAt)
                    database.marmotInnerEventDao().upsert(
                        MarmotInnerEvent(
                            id = eventId,
                            publicKey = userPublicKey,
                            createdAt = createdInstant,
                            tags = tags,
                            content = normalizedEmoji,
                            chatRoomId = roomId,
                            kind = ReactionEvent.KIND,
                            directMessageRecipientPublicKey = null,
                        )
                    )
                    database.chatReactionDao().upsert(
                        ChatReaction(
                            eventId = eventId.lowercase(),
                            chatRoomId = roomId,
                            targetEventId = targetEventId,
                            reactorPublicKey = userLower,
                            emoji = normalizedEmoji,
                            createdAt = createdInstant,
                            expiresAt = null,
                        )
                    )
                } else {
                    val receiverTags = nip17ReceiverTags(localChatRoom)
                    val baseTags = ChatReactions.assembleNip17ReactionTags(
                        receiverTags = receiverTags,
                        targetEventId = targetEventId,
                        targetKind = ChatMessageEvent.KIND,
                    )
                    val (createdAt, stampedTags, payloadId) = nextUniqueNip17Event(
                        chatRoomId = roomId,
                        pubKey = userPublicKey,
                        kind = ReactionEvent.KIND,
                        baseTags = baseTags,
                        content = normalizedEmoji,
                    )
                    val createdInstant = Instant.fromEpochSeconds(createdAt)
                    val payload = GiftWrapPayload(
                        id = payloadId,
                        kind = ReactionEvent.KIND,
                        tags = stampedTags,
                        createdAt = createdInstant,
                        content = normalizedEmoji,
                        chatRoomId = roomId,
                        publicKey = userPublicKey,
                    )
                    database.giftWrapPayloadDao().upsert(payload)
                    database.chatReactionDao().upsert(
                        ChatReaction(
                            eventId = payloadId.lowercase(),
                            chatRoomId = roomId,
                            targetEventId = targetEventId,
                            reactorPublicKey = userLower,
                            emoji = normalizedEmoji,
                            createdAt = createdInstant,
                            expiresAt = payload.expiresAt,
                        )
                    )
                }
                true
            }
        }
    }

    /**
     * The `p` tags of a NIP-17 rumor in [localChatRoom]: everyone but the sender, or the sender
     * alone in a note to self (docs/notes-to-self.md, D2).
     */
    private fun nip17ReceiverTags(localChatRoom: LocalChatRoom): List<Array<String>> {
        val participants = localChatRoom.localParticipants.map { it.participant }
        return NotesToSelf.receiverKeys(
            memberPublicKeys = participants.map { it.participantPublicKey },
            userPublicKey = localChatRoom.chatRoom.userPublicKey,
        ).map { publicKey ->
            PTag.assemble(
                publicKey,
                participants
                    .firstOrNull { it.participantPublicKey.equals(publicKey, ignoreCase = true) }
                    ?.relayHint
                    ?.let { NormalizedRelayUrl(it) },
            )
        }
    }

    private suspend fun nextUniqueMarmotEvent(
        pubKey: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
    ): Pair<Long, HexKey> {
        var createdAt = Clock.System.now().epochSeconds
        repeat(16) {
            val id = EventHasher.hashId(
                pubKey = pubKey,
                createdAt = createdAt,
                tags = tags,
                content = content,
                kind = kind,
            )
            if (database.marmotInnerEventDao().getById(id) == null &&
                !database.chatReactionDao().existsByEventId(id.lowercase())
            ) {
                return createdAt to id
            }
            createdAt += 1L
        }
        error("Could not allocate a unique Marmot reaction event id")
    }

    private suspend fun nextUniqueNip17Event(
        chatRoomId: String,
        pubKey: HexKey,
        kind: Kind,
        baseTags: Array<Array<String>>,
        content: String,
    ): Triple<Long, Array<Array<String>>, HexKey> {
        val disappearing = DisappearingSettingsStore(database)
        var createdAt = Clock.System.now().epochSeconds
        repeat(16) {
            val stampedTags = disappearing.stamp(
                chatRoomId = chatRoomId,
                userPublicKey = pubKey,
                kind = kind,
                createdAt = createdAt,
                tags = baseTags,
            )
            val id = EventHasher.hashId(
                pubKey = pubKey,
                createdAt = createdAt,
                tags = stampedTags,
                content = content,
                kind = kind,
            )
            if (database.giftWrapPayloadDao().getById(id) == null &&
                !database.chatReactionDao().existsByEventId(id.lowercase())
            ) {
                return Triple(createdAt, stampedTags, id)
            }
            createdAt += 1L
        }
        error("Could not allocate a unique NIP-17 reaction event id")
    }


    override suspend fun getOrCreateChatRoom(
        chatRoomId: String,
        activeUserPublicKey: HexKey,
        relayHint: String?,
        defaultSubject: String?,
        description: String?,
        mlsGroupState: String?
    ): LocalChatRoom? = try {
        return database.nostrNip17Dao().getOrCreateChatRoom(
            chatRoomId = chatRoomId,
            activeUserPublicKey = activeUserPublicKey,
            relayHint = relayHint,
            defaultSubject = defaultSubject,
            description = description,
            mlsGroupState = mlsGroupState
        )
    } catch (e: Throwable) {
        logger.e("Error getting or creating chat", e)
        return null
    }

    override fun observeChatMessageRelayListAuthors(publicKeys: List<HexKey>): kotlinx.coroutines.flow.Flow<Set<HexKey>> {
        if (publicKeys.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptySet())
        // Asked in lower case, as keys are stored and as [getChatMessageRelayForPublicKey] asks, and
        // answered in the caller's spelling, which is what it checks the answer against.
        val asked = publicKeys.groupBy { it.lowercase() }
        return database.nostrEventDao()
            .observeAuthorsWithKind(DmRelayListEvent.KIND, asked.keys.toList())
            .map { found -> found.flatMapTo(HashSet()) { asked[it.lowercase()].orEmpty() } }
    }

    override suspend fun getChatMessageRelayForPublicKey(publicKey: HexKey): DmRelayListEvent? {
        val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
            publicKey = publicKey.lowercase(),
            kind = DmRelayListEvent.KIND,
        )
        return DmRelayRouting.extractVerifiedEvent(candidates, publicKey)?.let { nostrEvent ->
            DmRelayListEvent(
                id = nostrEvent.id,
                tags = nostrEvent.tags,
                pubKey = nostrEvent.pubKey,
                content = nostrEvent.content,
                createdAt = nostrEvent.createdAt.epochSeconds,
                sig = nostrEvent.sig,
            )
        }
    }

    override fun observeDmRelaysForPublicKey(publicKey: HexKey): Flow<List<NormalizedRelayUrl>> =
        database.nostrEventDao()
            .observeNostrEventsByPublicKeyAndKind(
                publicKey = publicKey.lowercase(),
                kind = DmRelayListEvent.KIND,
            )
            .distinctUntilChanged()
            .map { candidates ->
                DmRelayRouting.unionWithDefaults(
                    DmRelayRouting.extractVerifiedAnnouncedRelays(candidates, publicKey)
                )
            }
            .distinctUntilChanged()

    override suspend fun getDmRelaysForPublicKey(publicKey: HexKey): List<NormalizedRelayUrl> {
        val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
            publicKey = publicKey.lowercase(),
            kind = DmRelayListEvent.KIND,
        )
        return DmRelayRouting.unionWithDefaults(
            DmRelayRouting.extractVerifiedAnnouncedRelays(candidates, publicKey)
        )
    }

    /** Without a suite: the room is one of this app's, and every room it can add a member to runs `0x0001` until it founds on others. */
    override suspend fun getMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile): MarmotKeyPackage? =
        getMarmotKeyPackageForPublicKey(publicKey, roomProfile, MlsCiphersuite.DEFAULT.id)

    override suspend fun observeMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile): Flow<MarmotKeyPackage?> =
        observeMarmotKeyPackageForPublicKey(publicKey, roomProfile, MlsCiphersuite.DEFAULT.id)

    override suspend fun getMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile, ciphersuite: Int): MarmotKeyPackage? =
        when (roomProfile) {
            MarmotProfile.LEGACY -> database.marmotKeyPackageDao().getRecentMarmotKeyPackagesForPublicKey(publicKey, KEY_PACKAGE_CANDIDATES)
            MarmotProfile.CURRENT -> database.marmotKeyPackageDao()
                .getRecentMarmotKeyPackagesForPublicKeyAndProfile(publicKey, MarmotProfile.CURRENT.wireName, KEY_PACKAGE_CANDIDATES)
        }.newestOfSuite(ciphersuite)

    override suspend fun observeMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile, ciphersuite: Int): Flow<MarmotKeyPackage?> =
        when (roomProfile) {
            MarmotProfile.LEGACY -> database.marmotKeyPackageDao().observeRecentMarmotKeyPackagesForPublicKey(publicKey, KEY_PACKAGE_CANDIDATES)
            MarmotProfile.CURRENT -> database.marmotKeyPackageDao()
                .observeRecentMarmotKeyPackagesForPublicKeyAndProfile(publicKey, MarmotProfile.CURRENT.wireName, KEY_PACKAGE_CANDIDATES)
        }.map { it.newestOfSuite(ciphersuite) }.distinctUntilChanged()

    /** The rows come newest first; a row from before the suite column is decoded to learn its suite. */
    private fun List<MarmotKeyPackage>.newestOfSuite(ciphersuite: Int): MarmotKeyPackage? =
        firstOrNull { it.ciphersuiteOrDecoded() == ciphersuite }

    override suspend fun observeMarmotKeyPackageById(
        keyPackageEventId: HexKey,
        publicKey: HexKey,
        roomProfile: MarmotProfile,
    ): Flow<MarmotKeyPackage?> {
        val normalizedId = keyPackageEventId.lowercase()
        val normalizedPublicKey = publicKey.lowercase()
        return when (roomProfile) {
            MarmotProfile.LEGACY -> database.marmotKeyPackageDao().observeMarmotKeyPackageById(normalizedId, normalizedPublicKey)
            MarmotProfile.CURRENT -> database.marmotKeyPackageDao().observeMarmotKeyPackageByIdAndProfile(
                id = normalizedId,
                publicKey = normalizedPublicKey,
                profile = MarmotProfile.CURRENT.wireName,
            )
        }
    }

    override suspend fun scheduleKeyPackageFetchById(
        keyPackageEventId: HexKey,
        authorPublicKey: HexKey,
        ownerPublicKey: HexKey?,
    ) {
        mobi.giza.compose.nostr.KeyPackageByIdSync.enqueueFetchById(
            database = database,
            keyPackageEventId = keyPackageEventId,
            authorPublicKey = authorPublicKey,
            ownerPublicKey = ownerPublicKey,
        )
    }

    override suspend fun getPublicKeysWithMarmotKeyPackage(roomProfile: MarmotProfile): Set<HexKey> =
        when (roomProfile) {
            MarmotProfile.LEGACY -> database.marmotKeyPackageDao().getPublicKeysWithKeyPackage()
            MarmotProfile.CURRENT -> database.marmotKeyPackageDao()
                .getPublicKeysWithKeyPackageForProfile(MarmotProfile.CURRENT.wireName)
        }.map { it.lowercase() }.toSet()

    override suspend fun createNip17ChatRoom(
        userPublicKey: HexKey,
        participantPublicKeys: List<HexKey>,
        subject: String?,
        description: String?
    ): LocalChatRoom? = try {
        database.nostrNip17Dao().createNip17ChatRoom(
            userPublicKey = userPublicKey,
            participantPublicKeys = participantPublicKeys,
            subject = subject,
            description = description
        )
    } catch (e: Throwable) {
        logger.e("Error creating nip-17 chat room", e)
        null
    }

    override suspend fun createMlsDirectMessage(
        name: String?,
        description: String?,
        userPublicKey: HexKey,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage
    ): String {
        // The active identity's key pair when it is the creator; otherwise a read-only
        // pair, which is enough for a legacy room and refused by the factory for a
        // current-profile one.
        val matchingIdentity = activeIdentity.value
            ?.takeIf { it.nostrPublicKey.equals(userPublicKey, ignoreCase = true) }
        val creator = matchingIdentity?.toKeyPair()
            ?: KeyPair(privKey = null, pubKey = userPublicKey.hexToByteArray())

        return database.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = name,
            description = description,
            creator = creator,
            peerPublicKey = peerPublicKey,
            peerKeyPackage = peerKeyPackage,
            signer = matchingIdentity?.signer,
        )
    }

    override suspend fun recordMarmotRouting(chatRoomId: HexKey, routingId: HexKey) {
        database.marmotRoutingDao().upsert(MarmotRouting(routingId = routingId, chatRoomId = chatRoomId))
    }

    override suspend fun inviteMember(
        localChatRoom: LocalChatRoom,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage
    ) {
        try {
            database.marmotOutboundDao().inviteMemberToChatRoom(
                localChatRoom = localChatRoom,
                peerPublicKey = peerPublicKey,
                peerKeyPackage = peerKeyPackage
            )
        } catch (e: Throwable) {
            // Outside the transaction that just went down, which is the point: the
            // invite line `inviteMember` writes went with it, so an invite refused
            // for want of MLS state or over a mismatched credential left the room
            // with nothing at all to show. The caller still gets the throw and
            // still puts its own message on the invite screen -- this is the copy
            // that is still there tomorrow.
            logger.e("Failed to invite $peerPublicKey to ${localChatRoom.chatRoom.id}", e)
            runCatching {
                database.marmotOutboundDao().announceInviteFailed(
                    chatRoomId = localChatRoom.chatRoom.id,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                    peerPublicKey = peerPublicKey,
                    reason = e.message,
                )
            }.onFailure { logger.e("Failed to record the refused invite:", it) }
            throw e
        }
    }
    override suspend fun addMembers(
        localChatRoom: LocalChatRoom,
        peers: List<Pair<HexKey, MarmotKeyPackage>>
    ): List<HexKey> = database.marmotOutboundDao().addMembersToChatRoom(
        localChatRoom = localChatRoom,
        peers = peers
    )

    override suspend fun sendAgentApprovalReply(
        localChatRoom: LocalChatRoom,
        request: mobi.giza.compose.nostr.AgentApprovals.ApprovalRequest,
        promptEventId: HexKey?,
        targetAgentPubkey: HexKey,
        choice: mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice,
        threadRootEventId: HexKey?,
    ) {
        require(choice in request.allowedChoices) {
            "Choice ${choice.wireName} is not allowed for approval ${request.requestId}"
        }
        val normalizedTarget = mobi.giza.compose.nostr.ChatThreads.normalizeEventIdOrNull(targetAgentPubkey)
            ?: throw IllegalArgumentException("Invalid targetAgentPubkey: $targetAgentPubkey")
        val mlsGroup = localChatRoom.chatRoom.toMlsGroup()
        if (mlsGroup == null) {
            val dmText = when (choice) {
                mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice.ONCE -> "/approve ${request.requestId}"
                mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice.SESSION -> "/approve ${request.requestId} session"
                mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice.ALWAYS -> "/approve ${request.requestId} always"
                mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice.DENY -> "/deny ${request.requestId}"
            }
            sendChatMessage(text = dmText, localChatRoom = localChatRoom)
            return
        }

        val targetParticipant = localChatRoom.localParticipants
            .map { it.participant }
            .firstOrNull { it.participantPublicKey.equals(normalizedTarget, ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "Cannot answer approval for $normalizedTarget: not a member of ${localChatRoom.chatRoom.id}"
            )

        val normalizedRoot = mobi.giza.compose.nostr.ChatThreads.normalizeEventIdOrNull(threadRootEventId)
        val normalizedPrompt = mobi.giza.compose.nostr.ChatThreads.normalizeEventIdOrNull(promptEventId)
        val createdAt = Clock.System.now().epochSeconds
        val fallbackText = mobi.giza.compose.nostr.AgentApprovals.formatFallbackReplyText(choice, request.requestId)
        val tags = mobi.giza.compose.nostr.AgentApprovals.assembleApprovalReplyTags(
            requestId = request.requestId,
            choice = choice,
            targetAgentPubkey = normalizedTarget,
            promptEventId = normalizedPrompt,
            threadRootEventId = normalizedRoot,
            targetRelayHint = targetParticipant.relayHint,
        )
        val marmotInnerEventId = EventHasher.hashId(
            pubKey = localChatRoom.chatRoom.userPublicKey,
            createdAt = createdAt,
            tags = tags,
            content = fallbackText,
            kind = ChatEvent.KIND,
        )
        val replyPayload = mobi.giza.compose.nostr.AgentApprovals.ApprovalReply(
            requestId = request.requestId,
            choice = choice.wireName,
            targetAgentPubkey = normalizedTarget,
            promptEventId = normalizedPrompt,
            fallbackText = fallbackText,
        )

        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = marmotInnerEventId,
                publicKey = localChatRoom.chatRoom.userPublicKey,
                createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags,
                content = fallbackText,
                chatRoomId = localChatRoom.chatRoom.id,
                kind = ChatEvent.KIND,
                directMessageRecipientPublicKey = null,
            )
        )
        database.chatMessageDao().upsert(
            ChatMessage(
                content = mobi.giza.compose.nostr.AgentApprovals.encodeReply(replyPayload),
                chatRoomId = localChatRoom.chatRoom.id,
                senderPublicKey = localChatRoom.chatRoom.userPublicKey,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = marmotInnerEventId,
                messageType = ChatMessage.TYPE_AGENT_APPROVAL_REPLY,
                directMessageRecipientPublicKey = null,
                threadRootEventId = normalizedRoot,
                // The inner event's own time, so this device shows what every other one does.
                createdAt = Instant.fromEpochSeconds(createdAt),
            )
        )
    }

    override suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        directMessageRecipientPublicKey: HexKey?,
        threadRootEventId: HexKey?,
    ) = sendChatMessage(
        text = text,
        localChatRoom = localChatRoom,
        messageType = messageType,
        directMessageRecipientPublicKey = directMessageRecipientPublicKey,
        threadRootEventId = threadRootEventId,
        replyToEventId = null,
        replyToMessageId = null,
    )

    override suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        directMessageRecipientPublicKey: HexKey?,
        threadRootEventId: HexKey?,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
    ) = sendChatMessage(
        text = text,
        localChatRoom = localChatRoom,
        messageType = messageType,
        directMessageRecipientPublicKey = directMessageRecipientPublicKey,
        threadRootEventId = threadRootEventId,
        replyToEventId = replyToEventId,
        replyToMessageId = replyToMessageId,
        linkPreview = null,
    )

    override suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        directMessageRecipientPublicKey: HexKey?,
        threadRootEventId: HexKey?,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
        linkPreview: mobi.giza.compose.nostr.LinkPreviews.LinkPreview?,
    ) {
        queueChatMessage(
            text, localChatRoom, messageType, directMessageRecipientPublicKey, threadRootEventId, replyToEventId, replyToMessageId,
            linkPreview = linkPreview,
        )
    }

    /**
     * A message carrying files: `imeta` tags on a kind-9 message in a Marmot room, a kind-15 file
     * message in a NIP-17 room (docs/p2p-media-webtorrent.md, Phase 5). Queued exactly as a
     * written message is, with [extraTags] among its tags before its id is hashed. Returns that
     * id, which the attachments are recorded against.
     */
    override suspend fun sendAttachmentMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        extraTags: Array<Array<String>>,
        attachments: List<mobi.giza.compose.database.model.ChatAttachment>,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
        threadRootEventId: HexKey?,
    ): HexKey = database.useWriterConnection { transactor ->
        transactor.immediateTransaction {
            val id = queueChatMessage(
                text, localChatRoom, messageType,
                directMessageRecipientPublicKey = null,
                threadRootEventId = threadRootEventId,
                replyToEventId = replyToEventId,
                replyToMessageId = replyToMessageId,
                extraTags = extraTags,
            )
            attachments.forEach { database.chatAttachmentDao().upsert(it.copy(messageEventId = id)) }
            id
        }
    }

    private suspend fun queueChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        directMessageRecipientPublicKey: HexKey?,
        threadRootEventId: HexKey?,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
        extraTags: Array<Array<String>> = emptyArray(),
        linkPreview: mobi.giza.compose.nostr.LinkPreviews.LinkPreview? = null,
    ): HexKey {
        logger.d("sendChatMessage: room=${localChatRoom.chatRoom.id.take(8)}… kind=$messageType dm=${directMessageRecipientPublicKey != null}")
        val mlsGroup = localChatRoom.chatRoom.toMlsGroup()
        // In a Marmot group, a sender with receipts on asks for them on each message. That is also
        // how the other members know this device understands one, and a receipt goes into a group
        // only once every member asks (docs/delivery-receipts.md, R2). A NIP-17 chat does not ask,
        // for now (R8). The tag is hashed into the id like any other.
        val asksForReceipts = mlsGroup != null &&
            DeliveryReceiptSettingsStore(database).isEnabled(localChatRoom.chatRoom.userPublicKey)
        fun Array<Array<String>>.withReceiptRequest() = if (asksForReceipts) DeliveryReceipt.withRequest(this) else this

        if (mlsGroup != null) {
            // Resolved before anything is written. A recipient outside the room cannot be
            // sent to -- the wrap would be undecryptable by every member including them,
            // while the group still saw that a private message had gone somewhere -- and
            // the room is also where the relay hint for the `p` tag comes from.
            val directMessageRecipient = directMessageRecipientPublicKey?.let { recipient ->
                require(recipient != localChatRoom.chatRoom.userPublicKey) {
                    "Cannot send a direct message to yourself: the wrap's throwaway key means it could never be read back"
                }

                localChatRoom.localParticipants
                    .map { it.participant }
                    .firstOrNull { it.participantPublicKey == recipient }
                    ?: throw IllegalArgumentException(
                        "Cannot send a direct message to $recipient: not a member of ${localChatRoom.chatRoom.id}"
                    )
            }

            // Create ChatRumor...
            val createdAt = sendClockEpochSecondsForTest?.invoke() ?: Clock.System.now().epochSeconds
            val marmotInnerEventKind = when {
                // A direct message is a NIP-17 chat message that happens to travel inside
                // the group, so it keeps kind:14 instead of being mapped down to the
                // group's kind:9. That is also what tells the two apart on the way back in.
                directMessageRecipient != null -> ChatMessageEvent.KIND
                messageType == ChatMessageEvent.KIND -> ChatEvent.KIND // nip-17 chatMessageEvent.kind is in MLS chatMessage.kind
                else -> messageType
            }

            val normalizedThreadRootId = if (directMessageRecipient == null) {
                mobi.giza.compose.nostr.ChatThreads.normalizeEventIdOrNull(threadRootEventId)
            } else {
                null
            }
            val normalizedReplyToEventId = if (directMessageRecipient == null) {
                mobi.giza.compose.nostr.ChatReplies.normalizeEventIdOrNull(replyToEventId)
            } else {
                null
            }
            val effectiveReplyToMessageId = if (directMessageRecipient == null) replyToMessageId else null

            val marmotInnerEventBaseTags = (directMessageRecipient?.let { recipient ->
                arrayOf(
                    PTag.assemble(
                        recipient.participantPublicKey,
                        recipient.relayHint?.let { NormalizedRelayUrl(it) }
                    )
                )
            } ?: (
                mobi.giza.compose.nostr.ChatThreads.assembleThreadTags(normalizedThreadRootId) +
                    mobi.giza.compose.nostr.ChatReplies.assembleReplyTags(normalizedReplyToEventId) +
                    mobi.giza.compose.nostr.ChatMentions.assembleMentionTags(
                        text = text,
                        relayHintFor = { pubkey ->
                            localChatRoom.localParticipants
                                .firstOrNull { it.participant.participantPublicKey.equals(pubkey, ignoreCase = true) }
                                ?.participant
                                ?.relayHint
                        }
                    )
                ) + extraTags).withReceiptRequest()

            beforeLinkPreviewEnqueueWriteForTest?.invoke()
            return database.withWriteTransaction {
                // Enforce the persisted link-preview preference inside the enqueue write
                // transaction so a concurrent opt-out cannot commit between check and insert.
                val effectiveLinkPreview = if (
                    linkPreview != null &&
                    LinkPreviewSettingsStore(database).get(localChatRoom.chatRoom.userPublicKey).generateLinkPreviews
                ) {
                    linkPreview
                } else {
                    null
                }

                // The preview goes on before the id is hashed, so it is signed with the message,
                // and only if it is still for the text's first link. docs/link-previews.md, D2.
                // Its own row is filed from these tags when the line is upserted (Phase 3).
                // For a direct message the queued row IS the rumor the wrap will carry, so
                // this id is the one the recipient arrives at after unwrapping -- and, on the
                // way out, the one the notary uses to find this chat message again. The wrap
                // built around it has its own id, which is why that lookup keys on the row.
                // Allocate a fresh unused id/timestamp so an independent send never upserts over
                // an existing queued, sent, or opt-out-stripped row.
                var effectiveCreatedAt = createdAt
                var marmotInnerEventTags = mobi.giza.compose.nostr.LinkPreviews.withPreview(
                    baseTags = marmotInnerEventBaseTags,
                    content = text,
                    preview = effectiveLinkPreview,
                    createdAt = effectiveCreatedAt,
                )
                var marmotInnerEventId = EventHasher.hashId(
                    pubKey = localChatRoom.chatRoom.userPublicKey,
                    createdAt = effectiveCreatedAt,
                    tags = marmotInnerEventTags,
                    content = text,
                    kind = marmotInnerEventKind
                )
                while (database.marmotInnerEventDao().getById(marmotInnerEventId) != null) {
                    effectiveCreatedAt += 1L
                    marmotInnerEventTags = mobi.giza.compose.nostr.LinkPreviews.withPreview(
                        baseTags = marmotInnerEventBaseTags,
                        content = text,
                        preview = effectiveLinkPreview,
                        createdAt = effectiveCreatedAt,
                    )
                    marmotInnerEventId = EventHasher.hashId(
                        pubKey = localChatRoom.chatRoom.userPublicKey,
                        createdAt = effectiveCreatedAt,
                        tags = marmotInnerEventTags,
                        content = text,
                        kind = marmotInnerEventKind
                    )
                }

                database.marmotInnerEventDao().upsert(
                    MarmotInnerEvent(
                        id = marmotInnerEventId,
                        publicKey = localChatRoom.chatRoom.userPublicKey,
                        createdAt = Instant.fromEpochSeconds(effectiveCreatedAt),
                        tags = marmotInnerEventTags,
                        content = text,
                        chatRoomId = localChatRoom.chatRoom.id,
                        kind = marmotInnerEventKind,
                        directMessageRecipientPublicKey = directMessageRecipient?.participantPublicKey
                    )
                )
                database.chatMessageDao().upsert(
                    ChatMessage(
                        content = text,
                        chatRoomId = localChatRoom.chatRoom.id,
                        senderPublicKey = localChatRoom.chatRoom.userPublicKey,
                        isUserMessage = true,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = null,
                        marmotInnerEventId = marmotInnerEventId,
                        // The sender's only copy: the wrap is sealed with a key that is
                        // discarded, so nothing can reconstruct these words from the
                        // transcript later, on this device or any other.
                        messageType = if (directMessageRecipient != null) {
                            ChatMessage.TYPE_DIRECT_MESSAGE
                        } else {
                            "message"
                        },
                        directMessageRecipientPublicKey = directMessageRecipient?.participantPublicKey,
                        replyToMessageId = effectiveReplyToMessageId,
                        replyToEventId = normalizedReplyToEventId,
                        threadRootEventId = normalizedThreadRootId,
                        // The inner event's time, after any bump above: the time every other
                        // member and the sender's other devices see (docs/message-timestamps.md, F2).
                        createdAt = Instant.fromEpochSeconds(effectiveCreatedAt),
                    )
                )
                marmotInnerEventId
            }
        } else {
            // Send GiftWrapMessage
            // Everyone but the sender, or the sender alone in a note to self
            // (docs/notes-to-self.md, D2).
            val receiverTags = nip17ReceiverTags(localChatRoom)
            val canonicalReplyToEventId = if (directMessageRecipientPublicKey == null) {
                replyToEventId?.let { id ->
                    database.giftWrapPayloadDao().getById(id)?.rumorEventId()
                        ?: mobi.giza.compose.nostr.ChatReplies.normalizeEventIdOrNull(id)
                }
            } else {
                null
            }
            val effectiveReplyToMessageId = if (directMessageRecipientPublicKey == null) {
                replyToMessageId
            } else {
                null
            }
            val baseTags = (
                receiverTags + mobi.giza.compose.nostr.ChatReplies.assembleReplyTags(canonicalReplyToEventId)
                ).toTypedArray() + extraTags

            val createdAt = sendClockEpochSecondsForTest?.invoke() ?: Clock.System.now().epochSeconds
            val disappearingStore = DisappearingSettingsStore(database)
            val expiryProbe = disappearingStore.stamp(
                chatRoomId = localChatRoom.chatRoom.id,
                userPublicKey = localChatRoom.chatRoom.userPublicKey,
                kind = messageType,
                createdAt = createdAt,
                tags = emptyArray(),
            )
            val rumorExpiryBytes = expiryProbe.sumOf { mobi.giza.compose.nostr.LinkPreviews.serializedTagBytes(it) + 1 }
            val hasExpiry = expiryProbe.isNotEmpty()
            val maxWrapExpiryBytes = if (hasExpiry) {
                mobi.giza.compose.nostr.LinkPreviews.serializedTagBytes(
                    arrayOf(DisappearingMessages.TAG, (createdAt + 1_000_000_000L).toString())
                ) + 1
            } else {
                0
            }
            val wrapParticipants =
                localChatRoom.localParticipants.map { it.participant } +
                    database.participantDao().findParticipantsByChatRoomId(localChatRoom.chatRoom.id)
            val maxOuterPTagBytes = wrapParticipants
                .maxOfOrNull { p ->
                    val pTag = PTag.assemble(
                        p.participantPublicKey,
                        p.relayHint?.let { runCatching { NormalizedRelayUrl(it) }.getOrNull() },
                    )
                    mobi.giza.compose.nostr.LinkPreviews.serializedTagBytes(pTag) + 1
                } ?: 0
            val maxOuterWrapTagsBytes = maxOuterPTagBytes + maxWrapExpiryBytes
            beforeLinkPreviewEnqueueWriteForTest?.invoke()
            return database.withWriteTransaction {
                val effectiveLinkPreview = if (
                    linkPreview != null &&
                    LinkPreviewSettingsStore(database).get(localChatRoom.chatRoom.userPublicKey).generateLinkPreviews
                ) {
                    linkPreview
                } else {
                    null
                }
                // The expiry is one of the rumor's tags, so it goes on before the id is hashed: the
                // payload id is the id the recipient arrives at. docs/disappearing-messages.md, D4.
                // Allocate a fresh unused id/timestamp so an independent send never overwrites an
                // existing queued, sealed, or opt-out-stripped row.
                var effectiveCreatedAt = createdAt
                var tags = disappearingStore.stamp(
                    chatRoomId = localChatRoom.chatRoom.id,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                    kind = messageType,
                    createdAt = effectiveCreatedAt,
                    // The preview before the expiry, both before the hash. docs/link-previews.md, D2.
                    tags = mobi.giza.compose.nostr.LinkPreviews.withPreview(
                        baseTags = baseTags,
                        content = text,
                        preview = effectiveLinkPreview,
                        createdAt = effectiveCreatedAt,
                        extraReservedRumorBytes = rumorExpiryBytes,
                        budgetBytes = mobi.giza.compose.nostr.LinkPreviews.nip17RumorBudgetBytes(maxOuterWrapTagsBytes),
                    ),
                )
                var giftWrapPayloadId = EventHasher.hashId(
                    pubKey = localChatRoom.chatRoom.userPublicKey,
                    createdAt = effectiveCreatedAt,
                    tags = tags,
                    content = text,
                    kind = messageType
                )
                while (database.giftWrapPayloadDao().getById(giftWrapPayloadId) != null) {
                    effectiveCreatedAt += 1L
                    tags = disappearingStore.stamp(
                        chatRoomId = localChatRoom.chatRoom.id,
                        userPublicKey = localChatRoom.chatRoom.userPublicKey,
                        kind = messageType,
                        createdAt = effectiveCreatedAt,
                        tags = mobi.giza.compose.nostr.LinkPreviews.withPreview(
                            baseTags = baseTags,
                            content = text,
                            preview = effectiveLinkPreview,
                            createdAt = effectiveCreatedAt,
                            extraReservedRumorBytes = rumorExpiryBytes,
                            budgetBytes = mobi.giza.compose.nostr.LinkPreviews.nip17RumorBudgetBytes(maxOuterWrapTagsBytes),
                        ),
                    )
                    giftWrapPayloadId = EventHasher.hashId(
                        pubKey = localChatRoom.chatRoom.userPublicKey,
                        createdAt = effectiveCreatedAt,
                        tags = tags,
                        content = text,
                        kind = messageType
                    )
                }

                val payload = GiftWrapPayload(
                    id = giftWrapPayloadId,
                    kind = messageType,
                    tags = tags,
                    createdAt = Instant.fromEpochSeconds(effectiveCreatedAt),
                    content = text,
                    chatRoomId = localChatRoom.chatRoom.id,
                    publicKey = localChatRoom.chatRoom.userPublicKey
                )
                database.giftWrapPayloadDao().insert(payload)

                database.chatMessageDao().upsert(
                    ChatMessage(
                        // A file message's content is its URL, which the attachment shows; the line has no words.
                        content = if (messageType == ChatMessageEncryptedFileHeaderEvent.KIND) "" else text,
                        chatRoomId = localChatRoom.chatRoom.id,
                        senderPublicKey = localChatRoom.chatRoom.userPublicKey,
                        isUserMessage = true,
                        giftWrapPayloadId = giftWrapPayloadId,
                        marmotGroupEventId = null,
                        marmotInnerEventId = null,
                        replyToMessageId = effectiveReplyToMessageId,
                        replyToEventId = canonicalReplyToEventId,
                        expiresAt = payload.expiresAt,
                        // The rumor's time, as the recipients file it (docs/message-timestamps.md, F2).
                        createdAt = payload.createdAt,
                    )
                )
                giftWrapPayloadId
            }
        }
    }

    override fun updateChatRoomSubject(
        publicKey: String,
        subject: String
    ): mobi.giza.compose.database.model.ChatRoom? {
        // TODO: Update chatRoom with subject...
        return null
    }

    override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> {
        return database.giftWrapPayloadDao().observeUnsealedGiftWrapPayloads(publicKey)
    }

    override suspend fun deleteNoteToSelf(localChatRoom: LocalChatRoom, chatMessage: ChatMessage): Boolean =
        database.withWriteTransaction {
            val chatRoomId = localChatRoom.chatRoom.id
            val userPublicKey = localChatRoom.chatRoom.userPublicKey
            require(localChatRoom.isNotesToSelf) { "Only a note to self is deleted this way" }
            require(chatMessage.chatRoomId == chatRoomId && chatMessage.isUserMessage) { "Not a note in $chatRoomId" }
            val payloadId = chatMessage.giftWrapPayloadId ?: return@withWriteTransaction false
            val note = database.giftWrapPayloadDao().getById(payloadId) ?: return@withWriteTransaction false
            require(note.chatRoomId == chatRoomId && note.publicKey.equals(userPublicKey, ignoreCase = true)) {
                "Not a note owned by $userPublicKey in $chatRoomId"
            }
            val rumorId = note.rumorEventId()

            // The deletion first, so that a crash between the two leaves a note the other devices
            // will still delete rather than one this device forgot and they keep.
            val (createdAt, stampedTags, deletionId) = nextUniqueNip17Event(
                chatRoomId = chatRoomId,
                pubKey = userPublicKey,
                kind = DeletionRequestEvent.KIND,
                baseTags = NotesToSelf.deletionTags(userPublicKey, rumorId),
                content = "",
            )
            database.giftWrapPayloadDao().upsert(
                GiftWrapPayload(
                    id = deletionId,
                    kind = DeletionRequestEvent.KIND,
                    tags = stampedTags,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    content = "",
                    chatRoomId = chatRoomId,
                    publicKey = userPublicKey,
                )
            )
            NotesToSelfDeletion.forget(database, chatRoomId, setOf(rumorId)).isNotEmpty()
        }

    override suspend fun sendAgain(chatMessageId: Long): Int = database.withWriteTransaction {
        val now = Clock.System.now()
        val requeued = database.broadcastNostrEventRequestDao().requeueRefusedForChatMessage(chatMessageId, now)

        // A NIP-17 recipient may have announced relays since: their wrap goes there too. A Marmot
        // message's relays are the room's, and a new one is the room's business, not this message's.
        val settingsStore = LinkPreviewSettingsStore(database)
        val attempts = database.broadcastNostrEventRequestDao().getByChatMessageId(chatMessageId)
        val added = database.chatMessageRecipientDao().getByChatMessageId(chatMessageId)
            .mapNotNull { recipient -> recipient.wrapNostrEventId?.let { recipient.recipientPublicKey to it } }
            .sumOf { (recipient, wrapId) ->
                if (settingsStore.isBroadcastEventRevoked(wrapId)) return@sumOf 0
                val tried = attempts.filter { it.nostrEventId == wrapId }.mapTo(HashSet()) { it.relayURL }
                val announced = DmRelayRouting.extractVerifiedAnnouncedRelays(
                    database.nostrEventDao().getNostrEventsByPublicKeyAndKind(recipient, DmRelayListEvent.KIND),
                    recipient,
                )
                val fresh = DmRelayRouting.unionWithDefaults(announced).map { it.url }.filter { it !in tried }
                if (fresh.isEmpty()) return@sumOf 0
                val ids = database.broadcastNostrEventRequestDao().insert(
                    fresh.map { mobi.giza.compose.database.model.BroadcastNostrEventRequest(nostrEventId = wrapId, relayURL = it, createdAt = now, updatedAt = now) }
                )
                ids.forEach { id ->
                    database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                        mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation(
                            chatMessageId = chatMessageId,
                            broadcastNostrEventRequestId = id,
                        )
                    )
                }
                ids.size
            }
        requeued + added
    }

    override suspend fun sealGiftWrapPayload(
        giftWrapPayload: GiftWrapPayload,
        nostrSignerSync: NostrSignerSync
    ) {
        sealGiftWrapPayload(giftWrapPayload, NostrSignerInternal(nostrSignerSync.keyPair))
    }

    override fun observeOldestOwedDeliveryReceipt(publicKey: HexKey): Flow<kotlin.time.Instant?> =
        database.deliveryReceiptDao().observeOldestUnsent(publicKey)

    override suspend fun flushDeliveryReceipts(publicKey: HexKey): Int = database.withWriteTransaction {
        mobi.giza.compose.managers.DeliveryReceipts.flush(database, publicKey).size
    }

    override suspend fun sealGiftWrapPayload(
        giftWrapPayload: GiftWrapPayload,
        signer: NostrSigner
    ): Boolean {
        val settingsStore = LinkPreviewSettingsStore(database)
        var activePayloadId = giftWrapPayload.id
        for (attempt in 0 until 2) {
            val current = database.withWriteTransaction {
                val found = database.giftWrapPayloadDao().getById(activePayloadId)
                    ?: if (LinkPreviewSettingsStore.hasPreviewTag(giftWrapPayload.tags)) {
                        settingsStore.lookupStrippedReplacementIdInTx(
                            scope = LinkPreviewSettingsStore.SCOPE_NIP17,
                            userPublicKey = giftWrapPayload.publicKey,
                            oldId = activePayloadId,
                        )?.let { database.giftWrapPayloadDao().getById(it) }
                    } else {
                        null
                    }
                if (found == null || found.giftWrapSealId != null) {
                    return@withWriteTransaction found
                }
                if (
                    LinkPreviewSettingsStore.hasPreviewTag(found.tags) &&
                    !settingsStore.get(found.publicKey).generateLinkPreviews
                ) {
                    settingsStore.stripQueuedGiftWrapPayloadInTx(found)
                } else {
                    found
                }
            }
            if (current == null || current.giftWrapSealId != null) {
                logger.d("Skipping payload $activePayloadId: already sealed or removed")
                return true
            }
            activePayloadId = current.id

            if (current.kind != WelcomeEvent.KIND) {
                val chatRoom = database.chatRoomDao().findChatRoomById(current.chatRoomId)
                if (chatRoom?.chatRoom?.mlsGroupState != null) {
                    logger.e(
                        "Refusing to seal payload ${current.id}: ${current.chatRoomId} is an MLS room, " +
                            "and sealing would broadcast it to relays"
                    )
                    return true
                }
            }

            val rumorExpiry = DisappearingMessages.expirationOf(current.tags, current.createdAt.epochSeconds)
            if (rumorExpiry != null && DisappearingMessages.isExpired(rumorExpiry, Clock.System.now().epochSeconds)) {
                logger.w("Not sealing payload ${current.id}: it expired before it could be sent")
                return true
            }

            val eligibleParticipants = database.participantDao().findParticipantsByChatRoomId(current.chatRoomId).filter { participant ->
                if (current.kind != WelcomeEvent.KIND) return@filter true
                logger.i("Only giftWrap welcomeEvent payload (${current.id}) to the participant who published the related keyPackage")
                val welcomeEvent = WelcomeEvent(
                    id = current.id,
                    pubKey = signer.pubKey,
                    tags = current.tags,
                    content = current.content,
                    createdAt = current.createdAt.epochSeconds,
                    sig = ""
                )

                val shouldBeGiftWrapped: Boolean = welcomeEvent.keyPackageEventId()?.let { keyPackageEventId ->
                    val marmotKeyPackage = database.marmotKeyPackageDao().getMarmotKeyPackageById(
                        keyPackageEventId
                    )

                    logger.i("MarmoteKeyPackage published by ${marmotKeyPackage?.publicKey}")

                    marmotKeyPackage?.publicKey == participant.participantPublicKey
                } ?: false

                if (!shouldBeGiftWrapped) {
                    logger.w("Participant ${participant.participantPublicKey} didn't publish key package for this welcome event")
                }
                shouldBeGiftWrapped
            }

            if (eligibleParticipants.isEmpty()) return false

            val sealedWithLinkPreview = LinkPreviewSettingsStore.hasPreviewTag(current.tags)

            // Finish every remote operation before persisting any recipient's wrap. A failure or
            // crash halfway through must leave the payload wholly queued, not sealed to only a
            // prefix of the room and therefore absent from the retry query. Bound concurrent
            // recipient sealing to speed up multi-member groups without flooding remote signers.
            val sealSemaphore = Semaphore(MAX_CONCURRENT_SEAL_RECIPIENTS)
            val prepared = coroutineScope {
                eligibleParticipants.map { participant ->
                    async {
                        sealSemaphore.withPermit {
                            val wrapperSigner = NostrSignerSync(keyPair = KeyPair())
                            // A host kind that stays on the device is never sealed.
                            mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(current.kind, "a gift wrap")
                            val giftWrapPayloadRumor = RumorAssembler.assembleRumor(
                                pubKey = signer.pubKey,
                                ev = EventTemplate(
                                    createdAt = current.createdAt.epochSeconds,
                                    kind = current.kind,
                                    tags = current.tags,
                                    content = current.content
                                )
                            )
                            logger.d("Seal ${current.id} to ${participant.participantPublicKey}")
                            val encryptedRumor = signer.nip44Encrypt(
                                plaintext = giftWrapPayloadRumor.toJson(),
                                toPublicKey = participant.participantPublicKey,
                            )
                            val sealCreatedAt = TimeUtils.randomWithTwoDays()
                            val sealedRumorEvent: SealEvent = signer.sign(
                                createdAt = sealCreatedAt,
                                kind = SealEvent.KIND,
                                tags = emptyArray(),
                                content = encryptedRumor,
                            )
                            require(
                                sealedRumorEvent.verify() && sealedRumorEvent.matchesSigningRequest(
                                    requestedPublicKey = signer.pubKey,
                                    requestedCreatedAt = sealCreatedAt,
                                    requestedKind = SealEvent.KIND,
                                    requestedTags = emptyArray(),
                                    requestedContent = encryptedRumor,
                                )
                            ) { "Signer returned a seal event that does not match the signing request" }
                            logger.d("SealEvent: ${sealedRumorEvent.id}")

                            val wrapCreatedAt = TimeUtils.randomWithTwoDays()
                            val wrapExpiry = DisappearingMessages.wrapExpiration(rumorExpiry, current.createdAt.epochSeconds, wrapCreatedAt)
                            val giftWrapEvent = wrapperSigner.signNormal<GiftWrapEvent>(
                                createdAt = wrapCreatedAt,
                                kind = GiftWrapEvent.KIND,
                                tags = listOfNotNull(
                                    PTag.assemble(participant.participantPublicKey, participant.relayHint?.let { NormalizedRelayUrl(it) }),
                                    wrapExpiry?.let { arrayOf(DisappearingMessages.TAG, it.toString()) },
                                ).toTypedArray(),
                                content = wrapperSigner.nip44Encrypt(
                                    plaintext = sealedRumorEvent.toJson(),
                                    toPublicKey = participant.participantPublicKey
                                )
                            )
                            logger.d("giftWrapEvent: id=${giftWrapEvent.id.take(8)}… kind=${giftWrapEvent.kind}")

                            PreparedGiftWrap(
                                seal = sealedRumorEvent,
                                wrap = giftWrapEvent,
                                receiver = PTag(
                                    pubKey = participant.participantPublicKey,
                                    relayHint = participant.relayHint?.let { NormalizedRelayUrl(it) }
                                ),
                            )
                        }
                    }
                }.awaitAll()
            }

            beforePersistSealedGiftWrapForTest?.invoke()

            val retryPayloadId: HexKey? = database.withWriteTransaction {
                val latest = database.giftWrapPayloadDao().getById(current.id)
                if (latest == null) {
                    if (sealedWithLinkPreview) {
                        val mappedId = settingsStore.lookupStrippedReplacementIdInTx(
                            scope = LinkPreviewSettingsStore.SCOPE_NIP17,
                            userPublicKey = current.publicKey,
                            oldId = current.id,
                        )
                        val strippedRow = mappedId?.let { database.giftWrapPayloadDao().getById(it) }
                        if (strippedRow != null && strippedRow.giftWrapSealId == null) {
                            return@withWriteTransaction strippedRow.id
                        }
                    }
                    logger.d("Skipping persist for payload ${current.id}: already sealed or removed")
                    return@withWriteTransaction null
                }
                if (latest.giftWrapSealId != null) {
                    logger.d("Skipping persist for payload ${current.id}: already sealed or removed")
                    return@withWriteTransaction null
                }
                if (sealedWithLinkPreview && !settingsStore.get(latest.publicKey).generateLinkPreviews) {
                    val stripped = settingsStore.stripQueuedGiftWrapPayloadInTx(latest)
                    if (stripped != null && stripped.giftWrapSealId == null) {
                        return@withWriteTransaction stripped.id
                    }
                    return@withWriteTransaction null
                }

                var payloadToPersist: GiftWrapPayload = latest
                prepared.forEach { output ->
                    database.nostrNip17Dao().persistAndBroadcastGiftWrap(
                        giftWrapPayload = payloadToPersist,
                        sealedRumorEvent = output.seal,
                        giftWrapEvent = output.wrap,
                        receiverPublicKey = output.receiver,
                    )
                    if (payloadToPersist.giftWrapSealId == null) {
                        payloadToPersist = payloadToPersist.copy(giftWrapSealId = output.seal.id)
                    }
                }
                null
            }
            if (retryPayloadId == null) return true
            if (attempt == 1) {
                logger.w("Link preview preference flipped concurrently while sealing ${current.id}; leaving stripped payload $retryPayloadId queued for next pass")
                return false
            }
            activePayloadId = retryPayloadId
        }
        return true
    }

    override suspend fun leaveChatRoom(
        localChatRoom: LocalChatRoom,
        onCompletion: () -> Unit
    ) {
        // A current-profile room is left by a SelfRemove proposal the admins commit,
        // the local state dropped and the room closed here -- see MarmotOutboundDao.leave.
        // A legacy room, or one this device holds no state for, is left the way it
        // always was: the flag, and a line.
        // Route isolated malformed-ratchet or unreadable/corrupt MLS rooms through the atomic
        // local-leave path before the CURRENT/LEGACY split so undecodable blobs (which
        // marmotProfile() maps to LEGACY) never hit sendChatMessage() -> toMlsGroup() and throw.
        if (localChatRoom.chatRoom.leftGroupAt == null && localChatRoom.chatRoom.mlsGroupState != null) {
            val engine = database.marmotEngine
            engine.ensureRestored()
            if (engine.leaveIsolatedOrUnreadableRoom(localChatRoom.chatRoom.id, localChatRoom.routingId, Clock.System.now())) {
                onCompletion.invoke()
                return
            }
        }
        if (localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT && localChatRoom.chatRoom.leftGroupAt == null) {
            database.marmotOutboundDao().leave(localChatRoom)
            onCompletion.invoke()
            return
        }

        database.chatRoomDao().upsert(
            chatRoom = localChatRoom.chatRoom.copy(
                leftGroupAt = Clock.System.now()
            )
        )
        try {
            database.marmotEngine.forgetKnownOrdinaryRoom(localChatRoom.routingId)
        } catch (_: IllegalStateException) {
            // Engine not initialized or database wiped; nothing to unlatch.
        }

        // TODO: Process this in the notary...
        sendChatMessage(
            text = "Left group",
            localChatRoom = localChatRoom,
            // TODO: Add Information/LeaveChatGroup Message Type...
        )

        onCompletion.invoke()
    }

    override suspend fun reconcileAdmins(chatRoomId: String): Boolean {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return false
        // A row whose state this build cannot read has no admin set to agree with.
        val group = runCatching { room.chatRoom.toMlsGroup() }.getOrNull() ?: return false
        return AdminFlags.reconcile(database, chatRoomId, group) > 0
    }

    override suspend fun adminFloor(chatRoomId: String): Int {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return 1
        val group = runCatching { room.chatRoom.toMlsGroup() }.getOrNull() ?: return 1
        return AdminGovernance.adminFloor(database, chatRoomId, group, activePublicKey ?: room.chatRoom.userPublicKey)
    }

    override suspend fun governanceStatus(chatRoomId: String): GovernanceStatus? {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return null
        if (room.chatRoom.marmotProfile() != MarmotProfile.CURRENT) return null
        val group = database.marmotEngine.groupFor(room.routingId) ?: return null
        if (!AdminGovernance.isKeyedRoom(group)) return null
        return GovernanceGate.minimumAdmins(group)?.let { GovernanceStatus.Governed(it) }
    }

    override suspend fun memberActionOptions(localChatRoom: LocalChatRoom): Map<HexKey, List<MemberActionOption>> {
        val chatRoom = localChatRoom.chatRoom
        val me = chatRoom.userPublicKey
        val rows = localChatRoom.localParticipants.map { it.participant.participantPublicKey }
        val hasLeft = chatRoom.leftGroupAt != null
        // Off the current profile there is no admin policy to read: the room's kind
        // is the whole answer, and the participants' flags say which role to name.
        val flaggedAdmins = localChatRoom.localParticipants
            .filter { it.participant.adminAt != null }
            .map { it.participant.participantPublicKey }
            .toSet()
        val context = when {
            chatRoom.mlsGroupState == null ->
                MemberActionContext(MemberActionRoom.NIP17, me, admins = flaggedAdmins, members = emptySet(), hasLeft = hasLeft)
            chatRoom.marmotProfile() != MarmotProfile.CURRENT ->
                MemberActionContext(MemberActionRoom.LEGACY, me, admins = flaggedAdmins, members = emptySet(), hasLeft = hasLeft)
            else -> {
                // A row whose state this build cannot read has no rules to read either.
                val group = runCatching { chatRoom.toMlsGroup() }.getOrNull() ?: return emptyMap()
                val context = AdminGovernance.context(group, me, AdminGovernance.adminFloor(database, chatRoom.id, group, me))
                val engine = database.marmotEngine
                context.copy(
                    hasLeft = hasLeft,
                    // Work in flight, which clears by itself: the gate holding an earlier
                    // commit until a relay accepts it, and offers nobody has answered.
                    // docs/member-row-actions.md, Phase 5.
                    changePending = engine.groupFor(localChatRoom.routingId) != null &&
                        !engine.canPrepareLocalCommit(localChatRoom.routingId),
                    offeredAdmin = if (context.isKeyed) PromotionManager.unansweredOfferTargets(database, chatRoom.id) else emptySet(),
                ).let { if (it.isKeyed) withShares(localChatRoom, it) else it }
            }
        }
        return MemberActionPolicy.options(context, rows)
    }

    /**
     * [context] with what the room's shares say about its member rows: a rotation
     * still under way, and whom it waits on, and who holds a live share.
     * docs/admin-change-rotation.md, Phase 3.
     */
    private suspend fun withShares(localChatRoom: LocalChatRoom, context: MemberActionContext): MemberActionContext {
        val me = activePublicKey ?: localChatRoom.chatRoom.userPublicKey
        val key = AdminGovernance.keyOf(database, localChatRoom.chatRoom.id, me) ?: return context
        val holders = ShareGenerations.active(database, key).roster
            .filter { it.standing == ShareStanding.LIVE }
            .map { it.memberPublicKey }
            .toSet()
        val pending = AdminGovernance.adminChangeHold(database, localChatRoom, me)?.let { hold ->
            val waitingOn = (hold as? RotationHold.Running)
                ?.let { database.shareRefreshDao().getSessionById(it.refreshId, me) }
                ?.let { ShareRefreshManager.progress(database, it)?.waitingOn }
                .orEmpty()
            MemberActionBlocker.RotationPending(waitingOn.toSet())
        }
        return context.copy(rotationPending = pending, shareHolders = holders)
    }

    override suspend fun promoteMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) {
        // The key, for the rotation a first promotion starts (docs/admin-change-rotation.md, Phase 6).
        database.marmotOutboundDao().promote(localChatRoom, memberPublicKey, privateKeyOrNull()?.second)
    }

    override suspend fun demoteMember(localChatRoom: LocalChatRoom, adminPublicKey: HexKey) {
        database.marmotOutboundDao().demote(localChatRoom, adminPublicKey)
    }

    override suspend fun pendingPromotion(chatRoomId: String): PromotionManager.Offer? {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return null
        return PromotionManager.pendingOffer(database, chatRoomId, room.chatRoom.userPublicKey)
    }

    override fun observePendingPromotion(chatRoomId: String): Flow<PromotionManager.Offer?> =
        // This room's offers and acceptances, not every room's: each change re-works the offer
        // through the Marmot engine, and counting every room's re-worked it on every inner event
        // any group received (docs/android-performance.md, Phase 1.4).
        database.marmotInnerEventDao()
            .observeCountByChatRoomAndKinds(chatRoomId, listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT))
            .map { pendingPromotion(chatRoomId) }
            .distinctUntilChanged()

    override suspend fun acceptPromotion(localChatRoom: LocalChatRoom, offerId: HexKey): String? {
        val identity = activeIdentity.value ?: return "No identity is signed in"
        val hostSeed = identity.hostKeySeed ?: return "This identity cannot sign"
        return runCatching {
            PromotionManager.accept(database, localChatRoom, identity.nostrPublicKey, hostSeed, offerId)
        }.exceptionOrNull()?.let { it.message ?: it::class.simpleName ?: "Unknown error" }
    }

    override suspend fun stepDownAndLeave(localChatRoom: LocalChatRoom, heir: HexKey?) {
        database.marmotOutboundDao().stepDownAndLeave(localChatRoom, heir)
    }

    override suspend fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) {
        database.marmotOutboundDao().removeMember(localChatRoom, memberPublicKey)
    }

    override suspend fun holdsShare(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): Boolean =
        runCatching {
            ShareRefreshManager.liveIdOf(database, localChatRoom, activePublicKey ?: localChatRoom.chatRoom.userPublicKey, memberPublicKey) != null
        }.getOrDefault(false)

    /** The key the room's Shares section is about: the one its key state names, else the one this device signs it with. */
    private suspend fun shareKeyOf(localChatRoom: LocalChatRoom): DkgSession? {
        val roomId = localChatRoom.chatRoom.id
        val me = activePublicKey ?: localChatRoom.chatRoom.userPublicKey
        return GroupKeyStateManager.keyStateFor(database, roomId)?.dkgSessionId?.let { database.dkgSessionDao().getSessionById(it, me) }
            ?.takeIf { it.stage == DkgRitualStage.COMPLETE }
            ?: FrostSigningManager.completedKey(database, roomId, me)
            ?: database.dkgSessionDao()
                .getCompletedSessionsForUser(me)
                .firstOrNull { key ->
                    val threshold = key.thresholdPublicKey ?: return@firstOrNull false
                    mobi.giza.compose.managers.SharedKeyDerivation.marmotGroupId(threshold).equals(roomId, ignoreCase = true)
                }
    }

    override suspend fun sharesSummary(localChatRoom: LocalChatRoom): SharesSummary? = runCatching {
        if (localChatRoom.chatRoom.mlsGroupState == null) return null
        val key = shareKeyOf(localChatRoom) ?: return null
        val me = localChatRoom.chatRoom.userPublicKey
        val shares = ShareGenerations.active(database, key)
        if (shares.roster.isEmpty()) return null
        val names = localChatRoom.localParticipants.associate { it.participant.participantPublicKey to it.profile?.humanReadableNameOrPubkey() }
        fun nameOf(member: HexKey) = names[member] ?: member.take(8)
        val refreshes = database.shareRefreshDao().getSessionsForKey(key.id, key.userPublicKey)
        val repairs = database.shareRepairDao().getSessionsForKey(key.id, key.userPublicKey)
        val pending = refreshes.mapNotNull { session ->
            when (ShareRefreshManager.pendingApproval(database, session)) {
                ShareRefreshApprovalStep.DEAL -> {
                    val roster = ShareGenerations.at(database, key, session.baseGeneration)?.roster.orEmpty()
                        .associate { it.participantId to it.memberPublicKey }
                    SharesSummary.PendingApproval(
                        sessionId = session.id,
                        kind = SharesSummary.PendingApproval.Kind.REFRESH_DEAL,
                        withheld = session.withheldStandings().map { (id, standing) ->
                            SharesSummary.Withheld(roster[id]?.let(::nameOf) ?: id.toString(), standing)
                        },
                    )
                }
                // Never pending since docs/rotate-shares-single-approval.md.
                ShareRefreshApprovalStep.CONFIRM, null -> null
            }
        } + repairs.filter { ShareRepairManager.isAwaitingApproval(database, it) }
            .map { SharesSummary.PendingApproval(it.id, SharesSummary.PendingApproval.Kind.REPAIR_HELP) }
        val runningRefresh = refreshes.firstOrNull { it.stage != ShareRefreshStage.COMPLETE && it.stage != ShareRefreshStage.FAILED }
        val running = runningRefresh?.let { session ->
            // The approval row covers a member not yet asked; this is everything after it.
            if (ShareRefreshManager.pendingApproval(database, session) != null) return@let null
            ShareRefreshManager.progress(database, session)?.let { progress ->
                SharesSummary.Running(
                    sessionId = session.id,
                    step = when (progress.step) {
                        ShareRefreshManager.Progress.Step.DEALING -> SharesSummary.Running.Step.DEALING
                        ShareRefreshManager.Progress.Step.STORING -> SharesSummary.Running.Step.STORING
                    },
                    waitingOn = progress.waitingOn.map(::nameOf),
                    since = progress.since,
                    canAbandon = progress.canAbandon,
                    takingAway = takingAway(localChatRoom, key, session).associateWith(::nameOf),
                )
            }
        } ?: signingNewGeneration(localChatRoom, key, shares.generation, refreshes)
        // The roster has a row per participant id, and a reinstated admin has two.
        val members = SharesSummary.byMember(
            shares.roster.map { entry ->
                SharesSummary.Member(entry.memberPublicKey, nameOf(entry.memberPublicKey), entry.standing, entry.memberPublicKey == me)
            }
        )
        val mine = members.firstOrNull { it.isSelf }
        val activeRefresh = refreshes.firstOrNull { it.stage != ShareRefreshStage.COMPLETE && it.stage != ShareRefreshStage.FAILED }
        val openOwnRepairs = repairs.filter {
            it.targetPublicKey.equals(me, ignoreCase = true) &&
                it.generation == shares.generation &&
                it.stage != ShareRepairStage.FAILED &&
                it.stage != ShareRepairStage.COMPLETE
        }
        val activeOwnRepair = openOwnRepairs.firstOrNull {
            !DeviceCeremonyLeadership.isOrphanedPinnedSession(database, me, it.id)
        }
        val refreshLeadership = DeviceCeremonyLeadership.resolveForShareRefresh(
            database = database,
            userPublicKey = me,
            key = key,
            baseGeneration = activeRefresh?.baseGeneration,
            refreshSessionId = activeRefresh?.id,
        )
        val repairTargetLeadership = DeviceCeremonyLeadership.resolveForShareRepairTarget(
            database = database,
            userPublicKey = me,
            key = key,
            repairSessionId = activeOwnRepair?.id,
        )
        val canRecoverMissingLiveShare = DeviceCeremonyLeadership.canRecoverMissingLiveShare(database, me, key)
        // Do not gate retry on `activeOwnRepair == null`: ShareRepair has no wire abort event, so
        // if a helper emits SHARE and is unlinked (auto-abandoning locally on the surviving helper)
        // or no surviving helper holds this generation's share, the target's COLLECTING session
        // stalls indefinitely. Keeping `canAskToBeRepaired` enabled for the target leader lets
        // `askToBeRepaired` abandon the stalled own session and start a fresh repair, while passive
        // siblings still see `repairTargetLeadership.isLeader == false` and cannot collide.
        val canAskToBeRepaired = repairTargetLeadership.isLeader &&
            (mine?.standing == ShareStanding.STALE || canRecoverMissingLiveShare)
        val passiveLeadership = (if (mine?.standing == ShareStanding.STALE || canRecoverMissingLiveShare) {
            repairTargetLeadership
        } else {
            refreshLeadership
        }) as? CeremonyLeadership.Passive
        SharesSummary(
            generation = shares.generation,
            members = members,
            pending = pending,
            rotation = if (shares.secretShare == null || !refreshLeadership.isLeader) {
                SharesSummary.Rotation.Unavailable
            } else {
                when (val hold = ShareRefreshManager.rotationHold(database, localChatRoom, key)) {
                    null -> SharesSummary.Rotation.Available
                    is RotationHold.Running -> SharesSummary.Rotation.Held(SharesSummary.Rotation.Reason.ROTATION_RUNNING)
                    is RotationHold.AwaitingKeyState -> SharesSummary.Rotation.Held(
                        SharesSummary.Rotation.Reason.AWAITING_SIGNATURES,
                        canAskForSignature = hold.signingSessionId == null,
                    )
                    is RotationHold.Behind -> SharesSummary.Rotation.Held(SharesSummary.Rotation.Reason.BEHIND)
                    is RotationHold.AdminChangeInFlight -> SharesSummary.Rotation.Held(SharesSummary.Rotation.Reason.ADMIN_CHANGE)
                    is RotationHold.Enrolling -> SharesSummary.Rotation.Held(SharesSummary.Rotation.Reason.ENROLLING, who = nameOf(hold.memberPublicKey))
                }
            },
            canAskToBeRepaired = canAskToBeRepaired,
            running = running,
            lastFailure = refreshes.firstOrNull()?.takeIf { it.stage == ShareRefreshStage.FAILED }?.failureReason,
            isPassiveDevice = passiveLeadership != null,
            handledOnDeviceLabel = passiveLeadership?.leaderLabel,
        )
    }.getOrNull()

    /**
     * Whom [session] withholds for good because the group's signature took them out
     * of the admins: the cause the running card names (docs/admin-change-rotation.md,
     * Phase 7).
     */
    private suspend fun takingAway(localChatRoom: LocalChatRoom, key: DkgSession, session: ShareRefreshSession): List<HexKey> {
        val admins = RoomAdmins.of(database, localChatRoom.chatRoom.id) ?: return emptyList()
        val roster = ShareGenerations.at(database, key, session.baseGeneration)?.roster.orEmpty()
            .associate { it.participantId to it.memberPublicKey }
        return session.withheldStandings()
            .filterValues { it == ShareStanding.RETIRED }
            .keys.mapNotNull { roster[it] }
            .filter { admins.removedBySignature(it) }
    }

    /**
     * The last step of a rotation: complete, and the group signing the new
     * generation's key state, which the old shares wait on before they are
     * deleted. Shown only while that signature is actually open, so a key state
     * nobody is asking for does not read as one under way.
     */
    private suspend fun signingNewGeneration(
        localChatRoom: LocalChatRoom,
        key: DkgSession,
        generation: Int,
        refreshes: List<ShareRefreshSession>,
    ): SharesSummary.Running? {
        val refresh = refreshes.firstOrNull { it.stage == ShareRefreshStage.COMPLETE && it.baseGeneration + 1 == generation } ?: return null
        val signed = GroupKeyStateManager.signedStateFor(database, localChatRoom.chatRoom.id)
        if ((signed?.keyState?.generation ?: 0) >= generation) return null
        val signing = database.frostSigningSessionDao()
        val open = signing.getOpenSessionsForKey(key.id, key.userPublicKey).firstOrNull { session ->
            (session.generation ?: 0) == generation && signing.getItems(session.id, session.userPublicKey).singleOrNull()
                ?.let { Event.fromJsonOrNull(it.unsignedEventJson)?.kind } == GroupKeyStateEvent.KIND
        } ?: return null
        return SharesSummary.Running(
            sessionId = refresh.id,
            step = SharesSummary.Running.Step.SIGNING,
            waitingOn = emptyList(),
            since = open.createdAt,
            canAbandon = false,
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeSharesInputs(chatRoomId: String): Flow<Unit> =
        activeIdentity.map { it?.nostrPublicKey }.distinctUntilChanged().flatMapLatest { me ->
            if (me == null) return@flatMapLatest flowOf(Unit)
            combine(
                database.groupKeyStateDao().observeByChatRoomId(chatRoomId),
                database.frostSigningSessionDao().observeSessionsForChatRoom(chatRoomId, me),
                database.shareRefreshDao().observeSessionsForRoom(chatRoomId, me),
            ) { _, _, _ -> }
        }

    private fun failureOf(t: Throwable?): String? = t?.let { it.message ?: it::class.simpleName ?: "Unknown error" }

    private fun privateKeyOrNull(): Pair<HexKey, ByteArray>? {
        val identity = activeIdentity.value ?: return null
        val hostSeed = identity.hostKeySeed ?: return null
        return identity.nostrPublicKey to hostSeed
    }

    override suspend fun rotateShares(localChatRoom: LocalChatRoom): String? {
        val (me, privateKey) = privateKeyOrNull() ?: return "This identity cannot sign"
        val key = shareKeyOf(localChatRoom) ?: return "This group has no shared key"
        return failureOf(runCatching { ShareRefreshManager.proposeRefresh(database, localChatRoom, me, privateKey, key) }.exceptionOrNull())
    }

    override suspend fun rotationPreview(localChatRoom: LocalChatRoom, without: HexKey?): RotationPreview? = runCatching {
        val me = localChatRoom.chatRoom.userPublicKey
        val preview = ShareRefreshManager.preview(database, localChatRoom, me, without) ?: return null
        val names = localChatRoom.localParticipants.associate { it.participant.participantPublicKey to it.profile?.humanReadableNameOrPubkey() }
        fun nameOf(member: HexKey) = names[member] ?: member.take(8)
        RotationPreview(
            takingPart = preview.takingPart.map(::nameOf),
            untilBroughtBack = preview.withheld.filterValues { it == ShareStanding.STALE }.keys.map(::nameOf),
            forGood = preview.withheld.filterValues { it == ShareStanding.RETIRED }.keys.map(::nameOf),
            refusal = preview.refusal,
        )
    }.getOrNull()

    override suspend fun approveShares(localChatRoom: LocalChatRoom, approval: SharesSummary.PendingApproval): String? {
        val (me, privateKey) = privateKeyOrNull() ?: return "This identity cannot sign"
        return failureOf(runCatching {
            when (approval.kind) {
                SharesSummary.PendingApproval.Kind.REFRESH_DEAL ->
                    ShareRefreshManager.approve(database, localChatRoom, approval.sessionId, me, privateKey)
                SharesSummary.PendingApproval.Kind.REPAIR_HELP ->
                    ShareRepairManager.approve(database, localChatRoom, approval.sessionId, me, privateKey)
            }
        }.exceptionOrNull())
    }

    override suspend fun proposeKeyState(localChatRoom: LocalChatRoom): String? {
        val (me, _) = privateKeyOrNull() ?: return "This identity cannot sign"
        val key = shareKeyOf(localChatRoom) ?: return "This group has no shared key"
        return failureOf(runCatching { ShareRefreshManager.proposeOwedKeyState(database, localChatRoom, me, key) }.exceptionOrNull())
    }

    override suspend fun abandonRotation(localChatRoom: LocalChatRoom, sessionId: String): String? =
        failureOf(runCatching {
            ShareRefreshManager.abandon(database, localChatRoom, sessionId, activePublicKey ?: error("No identity is signed in"))
        }.exceptionOrNull())

    override suspend fun askToBeRepaired(localChatRoom: LocalChatRoom): String? {
        val (me, privateKey) = privateKeyOrNull() ?: return "This identity cannot sign"
        val key = shareKeyOf(localChatRoom) ?: return "This group has no shared key"
        val shares = ShareGenerations.active(database, key)
        val hasMissingLiveShare = shares.secretShare == null && shares.roster.any {
            it.memberPublicKey.equals(me, ignoreCase = true) && it.standing == ShareStanding.LIVE
        }
        val openOwnRepairs = database.shareRepairDao().getSessionsForKey(key.id, me)
            .filter {
                it.targetPublicKey.equals(me, ignoreCase = true) &&
                    it.generation == shares.generation &&
                    it.stage != ShareRepairStage.FAILED &&
                    it.stage != ShareRepairStage.COMPLETE
            }
        if (hasMissingLiveShare) {
            val recovered = runCatching {
                DeviceCeremonyLeadership.recoverShareForCustodyTakeover(database, me, key, privateKey)
            }.getOrElse { return failureOf(it) }
            if (recovered) {
                openOwnRepairs.forEach { openRepair ->
                    ShareRepairManager.abandon(database, openRepair.id, openRepair.userPublicKey)
                }
                return null
            }
        }
        for (openRepair in openOwnRepairs) {
            if (!ShareRepairManager.abandon(database, openRepair.id, openRepair.userPublicKey)) {
                val leadership = DeviceCeremonyLeadership.resolveForShareRepairTarget(
                    database = database,
                    userPublicKey = me,
                    key = key,
                    repairSessionId = openRepair.id,
                )
                return (leadership as? CeremonyLeadership.Passive)?.passiveMessage()
                    ?: "A share repair is already in progress on another linked device"
            }
        }
        val enrollmentRetry = openOwnRepairs.firstOrNull {
            it.nParticipants != null && it.generation == shares.generation
        }
        return failureOf(
            runCatching {
                ShareRepairManager.requestRepair(
                    database = database,
                    localChatRoom = localChatRoom,
                    userPublicKey = me,
                    nostrPrivateKey = privateKey,
                    key = key,
                    targetId = enrollmentRetry?.targetId,
                    nParticipants = enrollmentRetry?.nParticipants,
                )
            }.exceptionOrNull()
        )
    }

    override suspend fun rotateSharesWithout(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): String? {
        val identity = activeIdentity.value ?: return "No identity is signed in"
        val hostSeed = identity.hostKeySeed ?: return "This identity cannot sign"
        return runCatching {
            ShareRefreshManager.proposeWithout(database, localChatRoom, identity.nostrPublicKey, hostSeed, memberPublicKey)
        }.exceptionOrNull()?.let { it.message ?: it::class.simpleName ?: "Unknown error" }
    }

    override suspend fun setPeerToPeerFiles(localChatRoom: LocalChatRoom, allowed: Boolean) {
        database.marmotOutboundDao().setPeerToPeerFiles(localChatRoom, allowed)
    }

    override suspend fun disbandChatRoom(localChatRoom: LocalChatRoom) {
        database.marmotOutboundDao().disband(localChatRoom)
    }

    override suspend fun activateAccountDevices(localChatRoom: LocalChatRoom): AccountDevicesActivationResult =
        database.marmotOutboundDao().activateAccountDevices(localChatRoom)

    override suspend fun softDeleteChatRoom(
        chatRoom: ChatRoom,
        onCompletion: () -> Unit
    ) {
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(chatRoom.id)
        database.chatRoomDao().upsert(
            chatRoom.copy(
                deletedAt = Clock.System.now()
            )
        )
        try {
            database.marmotEngine.forgetKnownOrdinaryRoom(routingId)
        } catch (_: IllegalStateException) {
            // Engine not initialized or database wiped; nothing to unlatch.
        }
        // The room stays as a hidden row; what its files left on this device and on servers goes.
        // The rows go only once their files have, and the sweeper finds them again otherwise.
        val attachments = database.chatAttachmentDao().getByChatRoomId(chatRoom.id)
        if (attachments.isNotEmpty()) scope.launch { onAttachmentsDeleted(attachments) }

        onCompletion.invoke()
    }

    override suspend fun deleteChatRoom(
        chatRoom: ChatRoom,
        onCompletion: () -> Unit
    ) {
        // Hidden first, so the sweeper can find its files again if this stops part way; then its
        // files go, while their rows still say where they are; then the room, and the rows with it.
        // A room whose files would not all go stays hidden, for the sweeper to finish.
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(chatRoom.id)
        database.chatRoomDao().upsert(chatRoom.copy(deletedAt = chatRoom.deletedAt ?: Clock.System.now()))
        try {
            database.marmotEngine.forgetKnownOrdinaryRoom(routingId)
        } catch (_: IllegalStateException) {
            // Engine not initialized or database wiped; nothing to unlatch.
        }
        val attachments = database.chatAttachmentDao().getByChatRoomId(chatRoom.id)
        val kept = if (attachments.isEmpty()) 0 else scope.async { onAttachmentsDeleted(attachments) }.await()
        if (kept == 0) {
            database.chatRoomDao().delete(chatRoom)
            database.scrubFreedPages()
        } else {
            logger.w { "Kept ${chatRoom.id.take(8)}… hidden: $kept of its files are still to go" }
        }

        onCompletion.invoke()
    }

    /**
     * MLS needs only the public key; direct-message NIP-44 and resumed ceremonies also
     * use the active identity's signer and device-local host seed. A different or absent
     * identity stays read-only.
     */
    override suspend fun reindexMarmotGroupEvents(
        chatRoomId: String,
        userPublicKey: HexKey
    ): MarmotReindexReport {
        val identity = activeIdentity.value?.takeIf { it.nostrPublicKey == userPublicKey }
        return database.nostrDao().reindexMarmotGroupEvents(
            chatRoomId = chatRoomId,
            activeKeyPair = identity?.toKeyPair() ?: KeyPair(pubKey = userPublicKey.hexToByteArray()),
            hostKeySeed = identity?.hostKeySeed,
            signer = identity?.signer,
        )
    }

    companion object {
        const val TAG = "DatabaseChatRepository"
        private const val MAX_CONCURRENT_SEAL_RECIPIENTS = 3

        /** How many of a peer's newest packages are searched for one of the room's suite: a few devices, two slots each. */
        private const val KEY_PACKAGE_CANDIDATES = 40
    }
}
