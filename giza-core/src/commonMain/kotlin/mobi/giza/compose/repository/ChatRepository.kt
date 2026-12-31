package mobi.giza.compose.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatReaction
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalGroupKeyState
import mobi.giza.compose.database.model.types.MarmotReindexReport
import mobi.giza.compose.managers.AccountDevicesActivationResult
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.managers.PromotionManager
import mobi.giza.compose.managers.MemberActionPolicy
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.repository.model.MemberActionOption
import mobi.giza.compose.repository.model.SharesSummary
import mobi.giza.compose.repository.model.RotationPreview

interface ChatRepository {
    suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>>

    /**
     * The chat list for display and for anything that only asks which rooms are groups: every
     * room as [observeChatRoomListByPublicKey] gives it, but with `mlsGroupState` elided to
     * [mobi.giza.compose.database.model.ChatRoom.MLS_STATE_ELIDED] -- not loaded, not decrypted.
     * Never restore a group from these rows (docs/android-performance.md, Phase 1.3).
     */
    suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> =
        observeChatRoomListByPublicKey(publicKey)

    /** [observeChatRoomSummaryListByPublicKey], once. */
    suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> =
        getChatRoomListByPublicKey(publicKey)

    /**
     * Marks [chatRoomId] read up to its newest line. A no-op where nothing stores read state.
     * docs/notifications-and-background-sync.md, D8.
     */
    suspend fun markChatRoomRead(chatRoomId: String) {}

    /** Each of [publicKey]'s rooms that has unread lines, by room id. Empty where nothing stores them. */
    fun observeUnreadCounts(publicKey: String): Flow<Map<String, mobi.giza.compose.database.dao.RoomUnread>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())

    /** Mutes or unmutes [chatRoomId]: [mobi.giza.compose.database.model.ChatRoom.NOTIFICATIONS_ALL] or `…_MUTED`. */
    suspend fun setChatRoomNotifications(chatRoomId: String, notifications: String) {}

    /** The files attached to [chatRoomId]'s messages, as they are sent, arrive and are fetched (docs/p2p-media-webtorrent.md, Phase 8). */
    fun observeChatAttachments(chatRoomId: String): kotlinx.coroutines.flow.Flow<List<mobi.giza.compose.database.model.ChatAttachment>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    /**
     * The Blossom server this person's files in [chatRoomId] are copied to, or null for peer to
     * peer only (docs/p2p-media-webtorrent.md, D8). Their own choice, kept on this device.
     */
    suspend fun setChatRoomBlossomServer(chatRoomId: String, serverUrl: String?) {}

    /**
     * The servers [publicKey]'s own kind-10063 list names (BUD-03), from the newest list whose
     * signature checks, for the picker to suggest (D8). Follows the list as it arrives.
     */
    fun observeBlossomServersOf(publicKey: HexKey): kotlinx.coroutines.flow.Flow<List<String>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    /** Asks the relays for [publicKey]'s kind-10063 list, which [observeBlossomServersOf] then shows. */
    suspend fun requestBlossomServerList(publicKey: HexKey) {}

    suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom>

    suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom?

    /**
     * Ask the group for its signed history if this device holds none of it.
     *
     * True when a request went out. Safe to call on every open: it is a no-op
     * for a room that already holds work and for one still waiting on an answer.
     * See docs/member-chronicle.md for why the joiner asks rather than the inviter
     * pushing.
     */
    suspend fun requestGroupHistoryIfMissing(chatRoomId: String, userPublicKey: HexKey): Boolean

    /**
     * What the group has said this room signs with, or null while it has said
     * nothing.
     *
     * The row the app resolves a signing request against -- see
     * `FrostSigningManager.completedKey` -- and the thing the group detail screen
     * puts at the top, because which key a room signs as is the one fact about a
     * room that decides whether anything it signs will be believed. With the
     * groups that certified the room as their subgroup, since the two are one
     * signed statement.
     */
    suspend fun groupKeyState(chatRoomId: String): LocalGroupKeyState?

    /**
     * The event the group signed to say it, as the group signed it.
     *
     * Kept apart from [groupKeyState] because they can be missing separately and
     * mean different things when they are. The state is this device's reading;
     * this is the statement, with the signature on it, for a member who wants to
     * see or check what the group actually put its key to.
     */
    suspend fun signedGroupKeyStateEvent(chatRoomId: String): GroupSignedEvent?

    /**
     * The newest profile this group signed for itself, or null when it has signed
     * none that this device holds.
     *
     * The group's identity on nostr is the room's own id, so it has one to
     * describe whether or not it ever has. Read off the group's signed events and
     * verified there -- see `GroupNostrProfile` -- so a room shows the profile its
     * own key signed or shows that it has none. docs/group-nostr-profile-and-posts.md.
     */
    suspend fun groupNostrProfile(chatRoomId: String): GroupNostrProfile?

    /**
     * The kind:1s this group signed, newest first.
     *
     * The group speaking as itself, which is a different thing from a member
     * speaking in the room -- the transcript is the second. Unlike the profile
     * these accumulate rather than replace, so this is a list and an empty one
     * means the group has said nothing publicly that this device holds.
     */
    suspend fun groupPosts(chatRoomId: String): List<GroupPost>

    /**
     * Where the group has said it lives on nostr: one entry per [GroupRelaySet], in
     * the editor's order, the newest list the group signed for each.
     *
     * Never short. A set the group has never agreed reads back unsigned and empty,
     * so a screen always has a row per set and `GroupRelayList.isAgreed` separates
     * "never said" from "said nothing". docs/group-nostr-profile-and-posts.md, D1.
     *
     * Throws when the lists cannot be read, rather than answering "never agreed":
     * broadcast drops what the group blocked, and a failed read must not look like
     * a group that blocked nothing.
     */
    suspend fun groupRelayLists(chatRoomId: String): List<GroupRelayList> =
        GroupRelayList.allAmong(emptyList(), chatRoomId)

    /**
     * One event the group signed, as the group signed it, or null when this
     * device does not hold it or it was signed in some other room.
     *
     * Scoped to the room rather than looked up by id alone, because the id
     * arrives as a navigation argument and the screen it opens names a room in
     * its title: an event from one room shown under another room's name would
     * be a lie the signature check cannot catch, since both rooms' events verify.
     */
    suspend fun groupSignedEvent(chatRoomId: String, id: HexKey): GroupSignedEvent?

    /**
     * Every event of [kind] the group of [chatRoomId] signed and this device filed, as the group
     * signed them. What a host reads its own kinds off -- Curare's curated schemas and entries --
     * as the library reads its posts and relay lists. Empty where the device holds none.
     */
    suspend fun groupSignedEvents(chatRoomId: String, kind: Kind): List<GroupSignedEvent> = emptyList()

    /**
     * Every subgroup this room has certified, as far as this device knows.
     *
     * Read off the parent's own signed certificates rather than off a table, so
     * it includes children whose room this device does not have -- which is the
     * normal position of a member who is not in the subgroup. See
     * `SubgroupManager.subgroupsOf`.
     */
    suspend fun subgroupsOf(chatRoomId: String): List<SubgroupManager.Subgroup>

    /**
     * The groups this room is a subgroup of, verified, in canonical order --
     * empty if it is nobody's child.
     *
     * Off the room's lineage, which only carries parents whose certificates
     * were checked. A member welcomed in after the founding holds no state and
     * gets none here even when the room really is a subgroup.
     */
    suspend fun parentsOf(chatRoomId: String): List<HexKey>


    /**
     * Whether this device holds a share of the group's key, and so could take
     * part in signing for it.
     *
     * Read by the UI so nothing is offered that would throw:
     * `FrostSigningManager.proposeSigningBatch` refuses outright for a device
     * with no share, and a button that throws is not a button.
     */
    suspend fun canSign(chatRoomId: String): Boolean

    /** How many confederation proposals naming [chatRoomId] this device holds. docs/confederation.md. */
    suspend fun confederationProposalCount(chatRoomId: String): Int = 0

    /**
     * Puts a sent message's refused or failed copies back on the queue, byte for byte, and, for
     * NIP-17, queues each recipient's wrap for any relay they have announced since
     * (docs/delivery-receipts.md, D7). Never builds a new event. Returns the number of attempts
     * queued; zero when there was nothing to send again. A fake repository has nothing to send.
     */
    suspend fun sendAgain(chatMessageId: Long): Int = 0

    /**
     * Deletes [chatMessage], a note in the notes room [localChatRoom], from this device and -- by a
     * kind 5 to the author -- from every other device of the user's (docs/notes-to-self.md, D8).
     * Returns false when there was nothing to delete. A fake repository deletes nothing.
     */
    suspend fun deleteNoteToSelf(
        localChatRoom: mobi.giza.compose.database.model.intermdiate.LocalChatRoom,
        chatMessage: mobi.giza.compose.database.model.ChatMessage,
    ): Boolean = false

    /**
     * The group's inbox as its row on the group's screen shows it, or null where this device
     * has nothing of it to show (docs/group-inbox.md, D9).
     */
    suspend fun inboxSummary(localChatRoom: LocalChatRoom): mobi.giza.compose.repository.model.InboxRowSummary? = null


    /**
     * The formed confederations the group of [chatRoomId] is a member of, as (id, name), by record or
     * charter: what the group's screen lists, each opening the confederation's own screen.
     * docs/confederation-profile.md, D1.
     */
    suspend fun memberConfederations(chatRoomId: String): List<Pair<String, String>> = emptyList()

    /** What [chatRoomId]'s screen says about its direct messages, to [userPublicKey]. docs/group-threshold-ecdh.md. */
    suspend fun groupDmRow(chatRoomId: String, userPublicKey: HexKey): mobi.giza.compose.repository.model.GroupDmRow? = null

    /**
     * Whether the signed-in identity can put a proposal for [confederationId] to sign something to
     * [chatRoomId]'s group: an admin of a member group, holding its inbox key. docs/confederation-proposals.md.
     */
    suspend fun canSignAsConfederation(chatRoomId: String, confederationId: HexKey): Boolean = false

    /**
     * Proposes, in [localChatRoom], that its group propose that [confederationId] sign one event: the
     * group's quorum signs it to every member group, which endorse or object (docs/confederation-proposals.md).
     * The group's signing session's id.
     */
    suspend fun proposeAsConfederation(localChatRoom: LocalChatRoom, confederationId: HexKey, kind: Kind, tags: Array<Array<String>>, content: String): String =
        throw UnsupportedOperationException("No confederation here")

    /** Who [confederationId] says it is, and its name: the byline over a post the confederation is to sign. */
    suspend fun confederationByline(confederationId: HexKey): Pair<GroupNostrProfile?, String>? = null

    /**
     * Why these members cannot hold a subgroup ceremony together, or null when
     * they can.
     *
     * Read by the picker so a subgroup that could only fail is never offered, and
     * again on confirm, because a screen not drawing something is not a guard.
     * See `SubgroupManager.refuseSubgroup`.
     */
    suspend fun refuseSubgroup(
        parentChatRoomId: String,
        adminPublicKeys: Set<HexKey>,
        coordinatorPublicKey: HexKey,
    ): String?

    suspend fun getAllParticipantsWithPubKey(publicKey: HexKey): List<Participant>

    /**
     * The room that is a conversation between [userPublicKey] and [peerPublicKey]
     * alone, if there is one: its members are exactly the two of them, or the one of
     * them when the two keys are the same. A group of two is not told apart from a
     * direct message here -- the schema does not record which a room is -- so this is
     * the rule `ChatRoomMessagingViewModel.initiateNewChat` has applied since it was
     * written, in one place with its name on it. See docs/npub-profile-preview.md.
     */
    suspend fun findDirectMessageRoom(userPublicKey: HexKey, peerPublicKey: HexKey): LocalChatRoom?

    suspend fun getChatMessageListByChatRoomId(chatRoomId: String): List<LocalChatMessage>

    /**
     * A window of [chatRoomId]'s channel, newest first, as it changes: its newest [limit] lines,
     * without the replies attached to its threads -- [observeThreadSummaries] counts those and
     * [observeThread] reads one (docs/android-performance.md, Phases 2.1 and 2.2). The window a
     * transcript shows, widened as its reader scrolls back. [Int.MAX_VALUE] is the whole channel.
     */
    suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>>

    /** Every thread of [chatRoomId], counted, by lowercase root id, as it changes. */
    fun observeThreadSummaries(chatRoomId: String): Flow<Map<HexKey, mobi.giza.compose.nostr.ChatThreads.ThreadSummary>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())

    /** One thread of [chatRoomId]: its root and its replies, oldest first, as it changes. */
    fun observeThread(chatRoomId: String, rootId: HexKey): Flow<List<LocalChatMessage>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    /**
     * Every agent approval prompt and answer in [chatRoomId] -- its channel's, however old, and its
     * threads' -- as they change.
     */
    fun observeApprovalLines(chatRoomId: String): Flow<List<LocalChatMessage>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    /**
     * A line a reply quotes that is older than the transcript's window: by its row when the reply
     * names one, else by the event the reply names. Null where nothing stores lines.
     */
    suspend fun findQuotedMessage(chatRoomId: String, rowId: Long?, eventIds: List<HexKey>): LocalChatMessage? = null

    /** Live `kind:7` reactions stored for [chatRoomId], oldest first. */
    fun observeChatReactionsByChatRoomId(chatRoomId: String): Flow<List<ChatReaction>> =
        kotlinx.coroutines.flow.flowOf(emptyList())

    /**
     * Toggles [emoji] on [targetMessage] in [localChatRoom].
     * Returns `true` when added or `false` when retracted.
     */
    suspend fun toggleReaction(
        localChatRoom: LocalChatRoom,
        targetMessage: ChatMessage,
        emoji: String,
    ): Boolean = false

    suspend fun getOrCreateChatRoom(
        chatRoomId: String,
        activeUserPublicKey: HexKey,
        relayHint: String?,
        defaultSubject: String?,
        description: String?,
        mlsGroupState: String?
    ): LocalChatRoom?

    suspend fun getChatMessageRelayForPublicKey(publicKey: HexKey): DmRelayListEvent?

    /**
     * Which of [publicKeys] this device holds a chat message relay list (kind 10050) for, re-emitted
     * as lists arrive. Empty by default, for a repository that keeps none.
     */
    fun observeChatMessageRelayListAuthors(publicKeys: List<HexKey>): kotlinx.coroutines.flow.Flow<Set<HexKey>> =
        kotlinx.coroutines.flow.flowOf(emptySet())

    fun observeDmRelaysForPublicKey(publicKey: HexKey): Flow<List<NormalizedRelayUrl>> =
        kotlinx.coroutines.flow.flowOf(mobi.giza.compose.nostr.Relays.DefaultDMRelayList)

    suspend fun getDmRelaysForPublicKey(publicKey: HexKey): List<NormalizedRelayUrl> =
        mobi.giza.compose.nostr.Relays.DefaultDMRelayList

    /**
     * A peer's usable KeyPackage for a room on [roomProfile].
     *
     * A legacy room takes the newest of any profile -- both shapes fit it. A
     * current-profile room takes the newest current-profile package or none: the
     * legacy one is deliberately the newest a peer publishes while they publish both,
     * and cannot join a current-profile room. See docs/marmot-v2.md, Phase 3.
     */
    suspend fun getMarmotKeyPackageForPublicKey(
        publicKey: HexKey,
        roomProfile: MarmotProfile = MarmotProfile.LEGACY,
    ): MarmotKeyPackage?

    suspend fun observeMarmotKeyPackageForPublicKey(
        publicKey: HexKey,
        roomProfile: MarmotProfile = MarmotProfile.LEGACY,
    ): Flow<MarmotKeyPackage?>

    /**
     * A peer's usable KeyPackage for a room on [roomProfile] whose group runs [ciphersuite].
     *
     * A KeyPackage fits only a group of its own suite, and an MDK device publishes one per suite
     * into two slots, so "the newest" alone picks either at random
     * (docs/post-quantum-ciphersuites.md, Phase 0). The default narrows the newest one, for
     * repositories that keep a single package per peer; one whose bytes do not decode is left
     * for `addMember` to refuse, as it was before suites.
     */
    suspend fun getMarmotKeyPackageForPublicKey(
        publicKey: HexKey,
        roomProfile: MarmotProfile,
        ciphersuite: Int,
    ): MarmotKeyPackage? =
        getMarmotKeyPackageForPublicKey(publicKey, roomProfile)?.takeIf { it.fitsSuite(ciphersuite) }

    suspend fun observeMarmotKeyPackageForPublicKey(
        publicKey: HexKey,
        roomProfile: MarmotProfile,
        ciphersuite: Int,
    ): Flow<MarmotKeyPackage?> =
        observeMarmotKeyPackageForPublicKey(publicKey, roomProfile).map { it?.takeIf { kp -> kp.fitsSuite(ciphersuite) } }

    /**
     * Observes a specific KeyPackage row identified by [keyPackageEventId] and owned by [publicKey],
     * matching [roomProfile] when [roomProfile] is [MarmotProfile.CURRENT]. Used for ceremony-pinned
     * KeyPackages so another client's newer `kind:30443` never shadows the share-holding device.
     */
    suspend fun observeMarmotKeyPackageById(
        keyPackageEventId: HexKey,
        publicKey: HexKey,
        roomProfile: MarmotProfile = MarmotProfile.CURRENT,
    ): Flow<MarmotKeyPackage?> = kotlinx.coroutines.flow.flowOf(null)

    /** Schedules a targeted relay fetch for [keyPackageEventId] authored by [authorPublicKey]. */
    suspend fun scheduleKeyPackageFetchById(
        keyPackageEventId: HexKey,
        authorPublicKey: HexKey,
        ownerPublicKey: HexKey? = null,
    ) {}

    suspend fun getPublicKeysWithMarmotKeyPackage(
        roomProfile: MarmotProfile = MarmotProfile.CURRENT,
    ): Set<HexKey> = emptySet()

    /**
     * Creates a NIP-17 group: participants and a room, no MLS group. Membership is
     * the p-tag set carried by each message, so there is nothing to invite anyone to.
     */
    suspend fun createNip17ChatRoom(
        userPublicKey: HexKey,
        participantPublicKeys: List<HexKey>,
        subject: String? = null,
        description: String? = null
    ): LocalChatRoom?

    suspend fun createMlsDirectMessage(
        name: String? = null,
        description: String? = null,
        userPublicKey: HexKey,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage
    ): String

    /**
     * Record that [chatRoomId]'s kind:445 traffic travels under [routingId]. On the
     * legacy profile the two are one value; on the current profile the address is
     * minted at random and this is what ties it back. See `MarmotRouting`.
     */
    suspend fun recordMarmotRouting(chatRoomId: HexKey, routingId: HexKey)

    suspend fun inviteMember(
        localChatRoom: LocalChatRoom,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
    )

    /**
     * Adds every member in one MLS commit, returning those that could not be added.
     *
     * Prefer this to looping [inviteMember] whenever the membership is known up
     * front: one commit means no intermediate epoch for a member to miss, which is
     * a silent failure rather than a loud one. See docs/marmot-membership.md.
     */
    suspend fun addMembers(
        localChatRoom: LocalChatRoom,
        peers: List<Pair<HexKey, MarmotKeyPackage>>,
    ): List<HexKey>

    /**
     * Creates the Marmot room [ceremony]'s key derives, with everyone the ceremony
     * was run with as its admins, and welcomes them into it.
     *
     * Two flows want exactly this: the admin room a group opens after its
     * ceremony, and a subgroup. See `MarmotGroupCreation`, which holds the rules
     * -- every key package before anything exists, the admins baked into epoch 0,
     * and the key state filed before the members are added.
     *
     * Takes the ceremony rather than a list of admins on purpose. The room's id
     * is derived, so its epoch-0 admin list is fixed at that address for good, and
     * the founding members of a robust group are exactly the ceremony's
     * participants -- so the one place that set is read is the one place a room is
     * made. [ceremonyRoom] is the room the ceremony ran in, read only for a
     * ceremony that predates its own participant list. See
     * docs/robust-group-admins.md, Phase 1.
     *
     * Refuses rather than half-creates: the id is derived, so a partly created
     * room occupies that address permanently and there is no second id to retry
     * with.
     */
    suspend fun createMarmotGroup(
        ceremony: DkgSession,
        ceremonyRoom: LocalChatRoom,
        keyPair: KeyPair,
    ): MarmotGroupCreation.Outcome

    /**
     * Invites the founding members [ceremony]'s room never reached, when its
     * founding invite never went out. See `MarmotGroupCreation.finishFoundingInvite`
     * and docs/robust-group-admins.md, Phase 4.
     */
    suspend fun finishFoundingInvite(ceremony: DkgSession, ceremonyRoom: LocalChatRoom): MarmotGroupCreation.FoundingInvite

    /** [finishFoundingInvite] for the room [chatRoomId], through the ceremony its key state names. */
    suspend fun finishFoundingInvite(chatRoomId: String): MarmotGroupCreation.FoundingInvite

    /** The founders [localChatRoom]'s founding invite never reached; empty when there are none to reach. */
    suspend fun uninvitedFounders(localChatRoom: LocalChatRoom): Set<HexKey>

    /**
     * The admin rooms [chatRoomId]'s own key ceremonies made that this device holds,
     * newest first: where the members of a NIP-17 room are admins, one room per group
     * they have made there. Empty for a room with no finished ceremony of its own.
     *
     * A list because the same people share one NIP-17 room however many groups they
     * make; picking the newest used to hide every group but the last
     * (docs/nip17-multiple-ceremonies.md).
     */
    suspend fun adminRoomsOf(chatRoomId: String): List<AdminRoom>

    /**
     * Every group the members of NIP-17 room [chatRoomId] have made in it, newest
     * first, failed ones left out: each one's ceremony and, once it has a key, the
     * room it makes. Empty for a room that has made none, and for a Marmot room,
     * which holds no group's ceremony of its own.
     */
    suspend fun groupsMadeIn(chatRoomId: String): List<GroupMadeHere>

    /**
     * Brings every Marmot room's admin flags in line with its group's policy, for
     * the rooms joined before the Welcome wrote any. Once per start. See
     * `AdminFlags.reconcileAll` and docs/robust-group-admins.md, Phase 6.
     */
    suspend fun reconcileAdminFlags(): Int

    /**
     * Takes every key ceremony [keyPair] coordinated from a key to a working room,
     * until cancelled: asks the group to sign its key state (a subgroup's parent to
     * certify it first) and creates the room. See `CeremonyFollowThrough` and
     * docs/automatic-key-ceremony.md, Phase 6.
     */
    suspend fun followThroughCeremonies(keyPair: KeyPair)

    /**
     * Sends [text] to the room, or -- when [directMessageRecipientPublicKey] is given --
     * to that one member of it.
     *
     * A direct message still travels as one group event that every member receives and
     * can see the shape of; only its contents are private. See
     * docs/marmot-direct-messages.md. NIP-17 rooms do not support it: there is no group
     * for the rest of to see it, so a private message there is just a message.
     */
    suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind = ChatMessageEvent.KIND,
        directMessageRecipientPublicKey: HexKey? = null,
        threadRootEventId: HexKey? = null,
    )

    suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind = ChatMessageEvent.KIND,
        directMessageRecipientPublicKey: HexKey? = null,
        threadRootEventId: HexKey? = null,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
    ) = sendChatMessage(
        text = text,
        localChatRoom = localChatRoom,
        messageType = messageType,
        directMessageRecipientPublicKey = directMessageRecipientPublicKey,
        threadRootEventId = threadRootEventId,
    )

    /**
     * Queues a message carrying files, with [extraTags] (the attachments' `imeta` tags, or a
     * kind-15 file message's tags) among its tags, and returns its event id
     * (docs/p2p-media-webtorrent.md, Phase 5). [attachments] are recorded against that id in the
     * same transaction, so the message is never queued without them: the epoch an attachment was
     * encrypted under is what its message is held to. Unsupported by default.
     */
    suspend fun sendAttachmentMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind,
        extraTags: Array<Array<String>>,
        attachments: List<mobi.giza.compose.database.model.ChatAttachment> = emptyList(),
        replyToEventId: HexKey? = null,
        replyToMessageId: Long? = null,
        threadRootEventId: HexKey? = null,
    ): HexKey = throw UnsupportedOperationException("this repository cannot send attachments")

    /** As above, with the link preview made while it was written. docs/link-previews.md, Phase 5. */
    suspend fun sendChatMessage(
        text: String,
        localChatRoom: LocalChatRoom,
        messageType: Kind = ChatMessageEvent.KIND,
        directMessageRecipientPublicKey: HexKey? = null,
        threadRootEventId: HexKey? = null,
        replyToEventId: HexKey?,
        replyToMessageId: Long?,
        linkPreview: mobi.giza.compose.nostr.LinkPreviews.LinkPreview?,
    ) = sendChatMessage(
        text = text,
        localChatRoom = localChatRoom,
        messageType = messageType,
        directMessageRecipientPublicKey = directMessageRecipientPublicKey,
        threadRootEventId = threadRootEventId,
        replyToEventId = replyToEventId,
        replyToMessageId = replyToMessageId,
    )

    /** An identity's link preview setting. docs/link-previews.md, D7. */
    fun observeChatPreferences(userPublicKey: HexKey): Flow<mobi.giza.compose.database.model.ChatPreferences> =
        kotlinx.coroutines.flow.flowOf(mobi.giza.compose.database.model.ChatPreferences(userPublicKey))

    /** Answers the one-time link preview notice; [turnOff] turns previews off as it does. */
    suspend fun answerLinkPreviewNotice(userPublicKey: HexKey, turnOff: Boolean) = Unit

    /** Maps canonical NIP-59 rumor IDs -> local stored `GiftWrapPayload.id` for inbound NIP-17 chat lines. */
    fun observeNip17RumorAliasesByChatRoomId(chatRoomId: String): Flow<Map<HexKey, HexKey>> =
        kotlinx.coroutines.flow.flowOf(emptyMap())

    /**
     * Sends an unambiguous, agent-addressed decision (`once`, `session`, `always`, or `deny`) in
     * response to a structured [mobi.giza.compose.nostr.AgentApprovals.ApprovalRequest].
     */
    suspend fun sendAgentApprovalReply(
        localChatRoom: LocalChatRoom,
        request: mobi.giza.compose.nostr.AgentApprovals.ApprovalRequest,
        promptEventId: HexKey?,
        targetAgentPubkey: HexKey,
        choice: mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice,
        threadRootEventId: HexKey? = null,
    ) {}

    fun updateChatRoomSubject(publicKey: String, subject: String): ChatRoom?

    /**
     * The whole unsealed backlog for [publicKey], oldest first.
     *
     * See `GiftWrapPayloadDao.observeUnsealedGiftWrapPayloads`: a payload that cannot be
     * sealed used to be the entire queue. Callers work through it and a refusal costs
     * only the payload it refuses.
     */
    suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>>

    suspend fun sealGiftWrapPayload(giftWrapPayload: GiftWrapPayload, nostrSignerSync: NostrSignerSync)

    /**
     * Suspending [NostrSigner] variant supporting both local keys and NIP-46 remote signers.
     * Returns `true` when the payload was sealed (or is already sealed / permanently skipped)
     * and `false` when it was intentionally deferred without sealing (for example, a Welcome
     * whose invitee has not yet published a matching KeyPackage).
     */
    suspend fun sealGiftWrapPayload(giftWrapPayload: GiftWrapPayload, signer: NostrSigner): Boolean =
        throw UnsupportedOperationException("sealGiftWrapPayload(NostrSigner) not implemented")

    /**
     * When the oldest delivery receipt [publicKey] still owes was written, or null when none is
     * owed: what the batching window counts from (docs/delivery-receipts.md, R4).
     */
    fun observeOldestOwedDeliveryReceipt(publicKey: HexKey): Flow<kotlin.time.Instant?> = emptyFlow()

    /** Queues everything [publicKey] owes as receipts for the sealer. Returns how many were queued. */
    suspend fun flushDeliveryReceipts(publicKey: HexKey): Int = 0

    suspend fun leaveChatRoom(
        localChatRoom: LocalChatRoom,
        onCompletion: () -> Unit
    )

    /**
     * Brings the room's admin flags into line with its group's admin set, without a
     * caption. Returns whether any changed. See docs/member-admin-promotion.md, Phase 1.
     */
    suspend fun reconcileAdmins(chatRoomId: String): Boolean

    /**
     * The fewest admins the room may be left with: one in a convenient room, at
     * least three -- and never fewer than its quorum -- in a keyed one.
     * docs/member-admin-promotion.md, R3.
     */
    suspend fun adminFloor(chatRoomId: String): Int

    /**
     * Where a keyed room stands on needing the group's signature, or null for any
     * other room. Says, for this device, that it follows signed commits, if it has
     * not yet. docs/member-admin-promotion.md, Phase 4b.
     */
    suspend fun governanceStatus(chatRoomId: String): GovernanceStatus?

    /**
     * What each member row of [localChatRoom] offers, and why an item is not open:
     * [MemberActionPolicy] over the room's state and what only the database knows.
     * Every room and every viewer gets an answer -- a member who is not an admin is
     * told why, not shown nothing. The detail screen and the screen that explains a
     * closed action both read it here, so they cannot disagree.
     * docs/member-row-actions.md, Phase 2.
     */
    suspend fun memberActionOptions(localChatRoom: LocalChatRoom): Map<HexKey, List<MemberActionOption>>


    /**
     * Removes [memberPublicKey] from a current-profile room this device administers:
     * a commit through the publish gate, applied when a relay accepts it. See
     * docs/marmot-v2.md, Phase 7.
     */
    suspend fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey)

    /**
     * Makes [memberPublicKey] an admin of a convenient room this device
     * administers: one commit through the publish gate, captioned when it is
     * applied. Throws with words a person can act on when it cannot be done. See
     * docs/member-admin-promotion.md, Phase 6.
     */
    suspend fun promoteMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey)

    /**
     * Makes [adminPublicKey] stop being an admin of a convenient room this device
     * administers -- this device's own account included, which is stepping down.
     * Throws with words a person can act on when it cannot be done.
     */
    suspend fun demoteMember(localChatRoom: LocalChatRoom, adminPublicKey: HexKey)

    /**
     * Leaves a convenient room this device administers: steps down -- making
     * [heir] an admin first, when this device is the only one -- and leaves once
     * that is accepted. docs/member-admin-promotion.md, Phase 10.
     */
    suspend fun stepDownAndLeave(localChatRoom: LocalChatRoom, heir: HexKey?)

    /**
     * An offer to this device's account to become an admin of a keyed room that it
     * has not answered, or null. docs/member-admin-promotion.md, Phase 8.
     */
    suspend fun pendingPromotion(chatRoomId: String): PromotionManager.Offer?

    /** Observes [pendingPromotion] for [chatRoomId] as promotion offers/acceptances arrive. */
    fun observePendingPromotion(chatRoomId: String): Flow<PromotionManager.Offer?> = emptyFlow()

    /** Accepts [offerId]. Returns null when the acceptance went out, or why it could not. */
    suspend fun acceptPromotion(localChatRoom: LocalChatRoom, offerId: HexKey): String?

    /**
     * Whether [memberPublicKey] holds a live share of the room's key, and so
     * whether a removal leaves them able to help sign until the shares are
     * rotated without them (docs/frost-share-refresh.md, Phase 9).
     */
    suspend fun holdsShare(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): Boolean

    /**
     * Proposes rotating the room's shares without [memberPublicKey], withheld for
     * good. Returns null when the proposal went out, or why it could not.
     */
    suspend fun rotateSharesWithout(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): String?

    /** The room's key as the Shares section shows it, or null when the room has none. */
    suspend fun sharesSummary(localChatRoom: LocalChatRoom): SharesSummary?

    /**
     * Emits whenever something [sharesSummary] reads for [chatRoomId] may have
     * changed -- the key state the group signed, a signing session, a refresh --
     * so the section follows the group without being reopened
     * (docs/rotation-waits-for-key-state.md, Phase 3).
     */
    fun observeSharesInputs(chatRoomId: String): Flow<Unit>

    /** Proposes rotating every share of the room's key. Null on success, or why not. */
    suspend fun rotateShares(localChatRoom: LocalChatRoom): String?

    /**
     * Who a rotation proposed from this device would take part and who it would
     * leave out -- [without] for good, as after a removal -- or null when the room
     * has no key this device can rotate. Nothing is sent.
     */
    suspend fun rotationPreview(localChatRoom: LocalChatRoom, without: HexKey? = null): RotationPreview?

    /** Answers what [approval] asks. Null on success, or why not. */
    suspend fun approveShares(localChatRoom: LocalChatRoom, approval: SharesSummary.PendingApproval): String?

    /**
     * Asks the group to sign the key state at the generation the last rotation
     * produced, when nobody here is asking (docs/rotation-waits-for-key-state.md, R4).
     * Null when the request went out, or why it did not.
     */
    suspend fun proposeKeyState(localChatRoom: LocalChatRoom): String?

    /** Ends the rotation [sessionId] for everyone. Null on success, or why not. */
    suspend fun abandonRotation(localChatRoom: LocalChatRoom, sessionId: String): String?

    /** Asks the group to bring this device's stale id back. Null on success, or why not. */
    suspend fun askToBeRepaired(localChatRoom: LocalChatRoom): String?

    /**
     * Turns "Allow peer-to-peer files" on or off, as an admin: a commit, proposed for the
     * group's signature in a governed room. Unsupported by default.
     */
    suspend fun setPeerToPeerFiles(localChatRoom: LocalChatRoom, allowed: Boolean): Unit =
        throw UnsupportedOperationException("This repository cannot change a group's media policy")

    /**
     * Disbands a current-profile room this device administers. Absorbing: once the
     * disband commit is applied nobody rejoins, and a replacement conversation is a
     * new group.
     */
    suspend fun disbandChatRoom(localChatRoom: LocalChatRoom)

    /**
     * Enables `marmot.group.account-devices.v1` (`0x800d`) for an eligible current-profile room,
     * either directly by commit or via a governance quorum proposal when governed.
     */
    suspend fun activateAccountDevices(localChatRoom: LocalChatRoom): AccountDevicesActivationResult

    suspend fun softDeleteChatRoom(
        chatRoom: ChatRoom,
        onCompletion: () -> Unit
    )

    suspend fun deleteChatRoom(
        chatRoom: ChatRoom,
        onCompletion: () -> Unit
    )

    /**
     * Reads the room's stored marmot group events again, so ones the group could
     * not make sense of when they arrived get another chance now that the events
     * they were waiting on have landed.
     *
     * Only events with nothing to show for them are replayed, so a room where
     * nothing went wrong is left exactly as it was.
     */
    suspend fun reindexMarmotGroupEvents(
        chatRoomId: String,
        userPublicKey: HexKey
    ): MarmotReindexReport

    companion object {
        val NO_OP_CHAT_REPOSITORY = object: ChatRepository {
            override suspend fun requestGroupHistoryIfMissing(
                chatRoomId: String,
                userPublicKey: HexKey
            ): Boolean = false

            override suspend fun groupKeyState(chatRoomId: String): LocalGroupKeyState? = null

            override suspend fun signedGroupKeyStateEvent(
                chatRoomId: String
            ): GroupSignedEvent? = null

            override suspend fun groupNostrProfile(chatRoomId: String): GroupNostrProfile? = null

            override suspend fun groupPosts(chatRoomId: String): List<GroupPost> = emptyList()

            override suspend fun groupSignedEvent(chatRoomId: String, id: HexKey): GroupSignedEvent? = null

            override suspend fun subgroupsOf(chatRoomId: String): List<SubgroupManager.Subgroup> =
                emptyList()

            override suspend fun parentsOf(chatRoomId: String): List<HexKey> = emptyList()

            override suspend fun canSign(chatRoomId: String): Boolean = false

            override suspend fun refuseSubgroup(
                parentChatRoomId: String,
                adminPublicKeys: Set<HexKey>,
                coordinatorPublicKey: HexKey,
            ): String? = "No database"

            override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> {
                return flow {  }
            }

            override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> {
                return emptyList()
            }

            override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? {
                return null
            }

            override suspend fun getAllParticipantsWithPubKey(publicKey: HexKey): List<Participant> {
                TODO("Not yet implemented")
            }

            override suspend fun findDirectMessageRoom(userPublicKey: HexKey, peerPublicKey: HexKey): LocalChatRoom? {
                TODO("Not yet implemented")
            }

            override suspend fun getChatMessageListByChatRoomId(chatRoomId: String): List<LocalChatMessage> {
                return emptyList()
            }

            override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>> {
                return flow {
                }
            }

            override suspend fun getOrCreateChatRoom(
                chatRoomId: String,
                activeUserPublicKey: HexKey,
                relayHint: String?,
                defaultSubject: String?,
                description: String?,
                mlsGroupState: String?
            ): LocalChatRoom? {
                return null
            }

            override suspend fun getChatMessageRelayForPublicKey(publicKey: HexKey): DmRelayListEvent? {
                return null
            }

            override suspend fun getMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile): MarmotKeyPackage? {
                TODO("Not yet implemented")
            }

            override suspend fun observeMarmotKeyPackageForPublicKey(publicKey: HexKey, roomProfile: MarmotProfile): Flow<MarmotKeyPackage?> {
                TODO("Not yet implemented")
            }

            override suspend fun createNip17ChatRoom(
                userPublicKey: HexKey,
                participantPublicKeys: List<HexKey>,
                subject: String?,
                description: String?
            ): LocalChatRoom? {
                return null
            }

            override suspend fun createMlsDirectMessage(
                name: String?,
                description: String?,
                userPublicKey: HexKey,
                peerPublicKey: HexKey,
                peerKeyPackage: MarmotKeyPackage
            ): String {
                TODO("Not yet implemented")
            }

            override suspend fun recordMarmotRouting(chatRoomId: HexKey, routingId: HexKey) = Unit

            override suspend fun inviteMember(
                localChatRoom: LocalChatRoom,
                peerPublicKey: HexKey,
                peerKeyPackage: MarmotKeyPackage
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun addMembers(
                localChatRoom: LocalChatRoom,
                peers: List<Pair<HexKey, MarmotKeyPackage>>
            ): List<HexKey> = peers.map { it.first }

            override suspend fun createMarmotGroup(
                ceremony: DkgSession,
                ceremonyRoom: LocalChatRoom,
                keyPair: KeyPair,
            ): MarmotGroupCreation.Outcome =
                MarmotGroupCreation.Outcome.Failed("No database")

            override suspend fun followThroughCeremonies(keyPair: KeyPair) = Unit

            override suspend fun finishFoundingInvite(ceremony: DkgSession, ceremonyRoom: LocalChatRoom) =
                MarmotGroupCreation.FoundingInvite.NothingToDo

            override suspend fun finishFoundingInvite(chatRoomId: String) =
                MarmotGroupCreation.FoundingInvite.NothingToDo

            override suspend fun uninvitedFounders(localChatRoom: LocalChatRoom): Set<HexKey> = emptySet()

            override suspend fun adminRoomsOf(chatRoomId: String): List<AdminRoom> = emptyList()

            override suspend fun groupsMadeIn(chatRoomId: String): List<GroupMadeHere> = emptyList()

            override suspend fun reconcileAdminFlags(): Int = 0


            override suspend fun sendChatMessage(
                text: String,
                localChatRoom: LocalChatRoom,
                messageType: Kind,
                directMessageRecipientPublicKey: HexKey?,
                threadRootEventId: HexKey?,
            ) {
                // TODO("Not yet implemented")
            }

            override fun updateChatRoomSubject(publicKey: String, subject: String): ChatRoom? {
                return null
            }

            override suspend fun observeUnsealedGiftWrapPayloads(publicKey: HexKey): Flow<List<GiftWrapPayload>> {
                TODO("Not yet implemented")
            }

            override suspend fun sealGiftWrapPayload(
                giftWrapPayload: GiftWrapPayload,
                nostrSignerSync: NostrSignerSync
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun leaveChatRoom(
                localChatRoom: LocalChatRoom,
                onCompletion: () -> Unit
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun reconcileAdmins(chatRoomId: String): Boolean = false

            override suspend fun adminFloor(chatRoomId: String): Int = 1

            override suspend fun governanceStatus(chatRoomId: String): GovernanceStatus? = null

            override suspend fun memberActionOptions(localChatRoom: LocalChatRoom): Map<HexKey, List<MemberActionOption>> = emptyMap()

            override suspend fun promoteMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) = Unit

            override suspend fun demoteMember(localChatRoom: LocalChatRoom, adminPublicKey: HexKey) = Unit

            override suspend fun stepDownAndLeave(localChatRoom: LocalChatRoom, heir: HexKey?) = Unit

            override suspend fun pendingPromotion(chatRoomId: String): PromotionManager.Offer? = null

            override suspend fun acceptPromotion(localChatRoom: LocalChatRoom, offerId: HexKey): String? = null

            override suspend fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) = Unit

            override suspend fun holdsShare(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): Boolean = false

            override suspend fun rotateSharesWithout(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): String? = null

            override suspend fun sharesSummary(localChatRoom: LocalChatRoom): SharesSummary? = null

            override fun observeSharesInputs(chatRoomId: String): Flow<Unit> = emptyFlow()

            override suspend fun rotateShares(localChatRoom: LocalChatRoom): String? = null

            override suspend fun rotationPreview(localChatRoom: LocalChatRoom, without: HexKey?): RotationPreview? = null

            override suspend fun approveShares(localChatRoom: LocalChatRoom, approval: SharesSummary.PendingApproval): String? = null

            override suspend fun proposeKeyState(localChatRoom: LocalChatRoom): String? = null

            override suspend fun abandonRotation(localChatRoom: LocalChatRoom, sessionId: String): String? = null

            override suspend fun askToBeRepaired(localChatRoom: LocalChatRoom): String? = null

            override suspend fun disbandChatRoom(localChatRoom: LocalChatRoom) = Unit

            override suspend fun activateAccountDevices(localChatRoom: LocalChatRoom): AccountDevicesActivationResult =
                AccountDevicesActivationResult.ACTIVATED

            override suspend fun softDeleteChatRoom(
                chatRoom: ChatRoom,
                onCompletion: () -> Unit
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun deleteChatRoom(
                chatRoom: ChatRoom,
                onCompletion: () -> Unit
            ) {
                TODO("Not yet implemented")
            }

            override suspend fun reindexMarmotGroupEvents(
                chatRoomId: String,
                userPublicKey: HexKey
            ): MarmotReindexReport = MarmotReindexReport()
        }
    }
}