package mobi.giza.compose.ui.view.model

import kotlinx.coroutines.flow.first
import mobi.giza.compose.managers.LiveSubscriptionManager
import mobi.giza.compose.nostr.GroupBackfill
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.MarmotReindexReport
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.managers.AccountDevicesActivationResult
import mobi.giza.compose.managers.AdminGovernance
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.nostr.media.GroupMediaPolicy
import mobi.giza.compose.managers.MarmotGroupFactory
import mobi.giza.compose.managers.WalletRefusal
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.ui.view.state.MultiDeviceRoomStatus
import mobi.giza.compose.repository.model.SharesSummary
import mobi.giza.compose.repository.model.RotationPreview

class ChatRoomDetailViewModel(
    val chatRoomId: String,
    val activeUserPublicKey: HexKey,
    val relayHint: String?,
    initialChatRoomDetailUIState: ChatRoomDetailUIState,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository,
): ViewModel() {

    var chatRoomDetailUIState: ChatRoomDetailUIState by mutableStateOf(initialChatRoomDetailUIState)
        private set

    /**
     * Where the room's replay has got to, for the button that started it.
     *
     * Held here rather than in [ChatRoomDetailUIState] so the button reports its own
     * progress while the sweep runs. A completed sweep still calls [initiateChatRoomDetail]
     * so membership/admin changes applied by replayed commits appear immediately.
     */
    var reindexState: ReindexState by mutableStateOf(ReindexState.Idle)
        private set

    sealed interface ReindexState {
        data object Idle : ReindexState

        data object Running : ReindexState

        data class Done(val report: MarmotReindexReport) : ReindexState

        data class Failed(val message: String) : ReindexState
    }

    /**
     * Where the room's resync has got to, for its button. Held here for the reason [reindexState]
     * is: what the resync fetches reaches the message list by itself.
     */
    var resyncState: ResyncState by mutableStateOf(ResyncState.Idle)
        private set

    sealed interface ResyncState {
        data object Idle : ResyncState

        data object Running : ResyncState

        /**
         * [fetched] new group events. [settled] is false when the button stopped waiting before the
         * relays went quiet; the queue is still working on it.
         */
        data class Done(val fetched: Int, val settled: Boolean) : ResyncState

        data class Failed(val message: String) : ResyncState
    }



    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    fun initiateChatRoomDetail() {
        logger.d("compressed (most likely chat room): $chatRoomId")
        // Get ChatRoomById
        viewModelScope.launch(Dispatchers.IO) {
            // A room made before its creator's flag was written at creation reads as
            // having no admins until a commit arrives; caught up here, silently, before
            // anything reads it. docs/member-admin-promotion.md, Phase 1.
            runCatching { chatRepository.reconcileAdmins(chatRoomId) }
                .onFailure { if (it is CancellationException) throw it else logger.w(throwable = it) { "Couldn't reconcile $chatRoomId's admins" } }
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)

            logger.d("localChatRoom: id=${localChatRoom?.chatRoom?.id?.take(8)}…")
            chatRoomDetailUIState = if (localChatRoom == null) {
                // Initiate new chat... and navigate to new chat...
                ChatRoomDetailUIState.Error("Missing chat room")
            } else {
                // One read of the capability for the things that need it. It
                // walks the room's ceremonies looking for a share, so asking twice
                // would do the same walk twice for one answer.
                val canSign = localChatRoom.chatRoom.mlsGroupState != null &&
                    chatRepository.canSign(chatRoomId)

                // Governance is the current profile's: a leaf the group's admin policy
                // names, in a room still open. Read off the stored state once.
                val group = localChatRoom.chatRoom.takeIf { it.marmotProfile() == MarmotProfile.CURRENT }?.toMlsGroup()
                val isDisbanded = group?.currentGroupState()?.isDisbanded == true
                val canGovern = group != null && group.isLocalAdmin() && !isDisbanded && localChatRoom.chatRoom.leftGroupAt == null

                val localGroupKeyState = chatRepository.groupKeyState(chatRoomId)
                val groupKeyState = localGroupKeyState?.keyState
                // W5: a guarded group's subgroups have to be guarded, which Giza
                // cannot certify -- docs/giza-wallet-removal.md. Any one parent
                // that decided so is enough.
                val subgroupsNeedAWallet = localGroupKeyState?.parents.orEmpty().any { parent ->
                    Event.fromJsonOrNull(parent.birthCertificateJson)?.let(WalletRefusal::isGuarded) == true
                }

                val shares = chatRepository.sharesSummary(localChatRoom)
                // Who governs, and what this device may do about it, from the group's
                // state through the same rules the commits are made by.
                // docs/member-admin-promotion.md, Phase 11.
                val me = localChatRoom.chatRoom.userPublicKey
                val roomIsOpen = !isDisbanded && localChatRoom.chatRoom.leftGroupAt == null
                // The founding members, against what the ceremony that made the
                // room's key said: who the founding invite never reached.
                // docs/robust-group-admins.md, Phase 4.
                val uninvitedFounders = chatRepository.uninvitedFounders(localChatRoom)

                val multiDeviceStatus = when {
                    localChatRoom.chatRoom.mlsGroupState == null || !roomIsOpen -> MultiDeviceRoomStatus.NotApplicable
                    localChatRoom.chatRoom.marmotProfile() == MarmotProfile.LEGACY ->
                        MultiDeviceRoomStatus.LegacyUnsynchronized
                    group == null -> MultiDeviceRoomStatus.NotApplicable
                    else -> when (MarmotGroupFactory.accountDevicesActivationBlocker(group)) {
                        MarmotGroupFactory.AccountDevicesBlocker.ALREADY_ACTIVE -> MultiDeviceRoomStatus.Active
                        MarmotGroupFactory.AccountDevicesBlocker.LEGACY_PROFILE -> MultiDeviceRoomStatus.LegacyUnsynchronized
                        null -> if (canGovern) {
                            MultiDeviceRoomStatus.EligibleForAdmin(governed = GovernanceGate.isGoverned(group))
                        } else {
                            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.NOT_ADMIN)
                        }
                        MarmotGroupFactory.AccountDevicesBlocker.MEMBER_NOT_ADVERTISING,
                        MarmotGroupFactory.AccountDevicesBlocker.LEAF_CARRIES_DATA -> if (!canGovern) {
                            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.NOT_ADMIN)
                        } else {
                            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.MEMBERS_NOT_READY)
                        }
                        MarmotGroupFactory.AccountDevicesBlocker.ACCOUNT_DEVICE_LIMIT -> if (!canGovern) {
                            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.NOT_ADMIN)
                        } else {
                            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.DEVICE_LIMIT_EXCEEDED)
                        }
                    }
                }

                ChatRoomDetailUIState.Loaded(
                    localChatRoom = localChatRoom,
                    groupKeyState = groupKeyState,
                    signedGroupKeyStateEvent = chatRepository.signedGroupKeyStateEvent(chatRoomId),
                    subgroups = chatRepository.subgroupsOf(chatRoomId),
                    parentChatRoomIds = chatRepository.parentsOf(chatRoomId),
                    canAddSubgroup = canSign && !subgroupsNeedAWallet,
                    groupNostrProfile = chatRepository.groupNostrProfile(chatRoomId),
                    groupPosts = chatRepository.groupPosts(chatRoomId),
                    // Only the row's count: a failed read shows "0 of 4" here, and the
                    // relays screen, which acts on the lists, says it could not read them.
                    groupRelayLists = runCatching { chatRepository.groupRelayLists(chatRoomId) }
                        .onFailure { if (it is CancellationException) throw it else logger.w(throwable = it) { "Couldn't read $chatRoomId's relay lists" } }
                        .getOrDefault(emptyList()),
                    confederationProposalCount = chatRepository.confederationProposalCount(chatRoomId),
                    inbox = chatRepository.inboxSummary(localChatRoom),
                    memberConfederations = chatRepository.memberConfederations(chatRoomId),
                    groupDmRow = runCatching { chatRepository.groupDmRow(chatRoomId, localChatRoom.chatRoom.userPublicKey) }
                        .onFailure { if (it is CancellationException) throw it else logger.w(throwable = it) { "Couldn't read $chatRoomId's messages row" } }
                        .getOrNull(),
                    canProposeAsGroup = canSign && roomIsOpen,
                    subgroupsNeedAWallet = canSign && subgroupsNeedAWallet,
                    canGovern = canGovern,
                    peerToPeerFiles = group?.let { GroupMediaPolicy.allowsPeerToPeerFiles(it.currentGroupState().encryptedMedia) },
                    settingsNeedGroupSignature = group != null && GovernanceGate.isGoverned(group),
                    // The same rule `AddMemberToChatRoomConfirmationViewModel` enforces;
                    // this only keeps the button from offering what it would refuse.
                    canInvite = groupKeyState != null &&
                        localChatRoom.chatRoom.mlsGroupState != null &&
                        !isDisbanded &&
                        localChatRoom.chatRoom.leftGroupAt == null,
                    isDisbanded = isDisbanded,
                    shares = shares,
                    adminPublicKeys = group?.currentAdminIdentities().orEmpty(),
                    shareHolders = shares?.members.orEmpty().filter { it.standing == ShareStanding.LIVE }.map { it.publicKey }.toSet(),
                    // For every viewer, not only an admin: what cannot be done says why.
                    // docs/member-row-actions.md, Phase 2.
                    memberActions = runCatching { chatRepository.memberActionOptions(localChatRoom) }
                        .onFailure { if (it is CancellationException) throw it else logger.w(throwable = it) { "Couldn't read $chatRoomId's member actions" } }
                        .getOrElse { emptyMap() },
                    membersWithoutInbox = if (localChatRoom.chatRoom.mlsGroupState == null) {
                        runCatching {
                            chatRepository.peersWithoutInbox(
                                localChatRoom.localParticipants.map { it.participant.participantPublicKey }
                                    .filter { !it.equals(localChatRoom.chatRoom.userPublicKey, ignoreCase = true) }
                            )
                        }
                            .onFailure { if (it is CancellationException) throw it else logger.w(throwable = it) { "Couldn't read $chatRoomId's members' inboxes" } }
                            .getOrDefault(emptySet())
                    } else {
                        emptySet()
                    },
                    adminLeave = group?.takeIf { roomIsOpen }?.let { AdminGovernance.adminLeave(it, me) },
                    governance = runCatching { chatRepository.governanceStatus(chatRoomId) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull(),
                    promotionOffer = runCatching { chatRepository.pendingPromotion(chatRoomId) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                        ?.let { it.id to it.from },
                    uninvitedFounders = uninvitedFounders,
                    founderNames = uninvitedFounders.associateWith { publicKey ->
                        nostrRepository.getProfileWithPublicKey(publicKey)?.humanReadableNameOrPubkey()
                            ?: publicKey.take(SHORTENED_PUBLIC_KEY_LENGTH)
                    },
                    groups = if (localChatRoom.chatRoom.mlsGroupState == null) chatRepository.groupsMadeIn(chatRoomId) else emptyList(),
                    soleAdminName = soleAdminOf(localChatRoom, hasKey = groupKeyState != null)?.let { publicKey ->
                        nostrRepository.getProfileWithPublicKey(publicKey)?.humanReadableNameOrPubkey()
                            ?: publicKey.take(SHORTENED_PUBLIC_KEY_LENGTH)
                    },
                    multiDeviceStatus = multiDeviceStatus,
                    canSign = canSign,
                )
            }
            localChatRoom?.let { observeShares(it.chatRoom.id) }
        }
    }

    /**
     * The one admin of a group run by one person, or null. Every group Giza makes
     * is robust now, so this only finds groups made before that or by a Bennu peer;
     * nothing else on the screen says why such a group behaves unlike the others.
     * docs/remove-convenient-groups.md, Phase 5.
     */
    private fun soleAdminOf(localChatRoom: LocalChatRoom, hasKey: Boolean): HexKey? {
        if (hasKey) return null

        val members = localChatRoom.accountParticipants.size
        if (members <= 2) return null

        val admins = runCatching { localChatRoom.chatRoom.toMlsGroup()?.currentAdminIdentities() }
            .onFailure { logger.w("Couldn't read the admins of ${localChatRoom.chatRoom.id}", it) }
            .getOrNull()
            ?: return null

        return admins.singleOrNull()
    }

    private var sharesObserver: Job? = null

    /**
     * Keeps the Shares section following the group: a key state signed, a
     * proposal declined, a refresh moved on by another device, all while this
     * screen is open (docs/rotation-waits-for-key-state.md, Phase 3). Only the
     * section is read again -- the rest of the screen has its own paths.
     */
    @OptIn(FlowPreview::class)
    private fun observeShares(roomId: String) {
        if (sharesObserver != null) return
        sharesObserver = viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeSharesInputs(roomId)
                // A signing session writes a row per message; read once it settles.
                .debounce(SHARES_SETTLE_MILLIS)
                .collect {
                    val loaded = chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded ?: return@collect
                    val shares = chatRepository.sharesSummary(loaded.localChatRoom)
                    (chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded)?.let { chatRoomDetailUIState = it.copy(shares = shares) }
                }
        }
    }

    /**
     * Removes [memberPublicKey] as an admin, and reloads the screen. The commit is
     * applied when a relay accepts it, so the member's row stays until then; the
     * line saying they were removed is there at once.
     */
    fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey, onDone: (failure: String?, rotationHeld: Boolean) -> Unit = { _, _ -> }) {
        viewModelScope.launch(Dispatchers.IO) {
            // Asked before the removal, while they are still in the room's roster.
            val heldShare = chatRepository.holdsShare(localChatRoom, memberPublicKey)
            val failure = runCatching { chatRepository.removeMember(localChatRoom, memberPublicKey) }
                .exceptionOrNull()
            // Offered only when a rotation could start now; while the last one is
            // unfinished the offer would only be refused
            // (docs/rotation-waits-for-key-state.md, Phase 2). Who else it would
            // leave out, for the offer to name.
            val rotation = if (failure == null && heldShare) chatRepository.sharesSummary(localChatRoom)?.rotation else null
            val preview = if (rotation == SharesSummary.Rotation.Available) chatRepository.rotationPreview(localChatRoom, memberPublicKey) else null
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) {
                onDone(failure?.message, rotation is SharesSummary.Rotation.Held)
                // The removal takes them out of the room, not out of the key: they
                // can still help sign until the shares are rotated without them.
                // A second act, offered rather than folded in -- it needs every
                // remaining holder (docs/frost-share-refresh.md, Phase 9).
                // Not for a removal the group has yet to sign: they are still in the
                // room, and the offer would come before the fact it is about.
                val proposed = (chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded)?.governance is GovernanceStatus.Governed
                if (rotation == SharesSummary.Rotation.Available && !proposed) rotationOffer = RotationOffer(localChatRoom, memberPublicKey, preview)
            }
        }
    }

    /**
     * Runs one change to who administers the room, reloads the screen, and
     * reports: null when the commit went out, or why it could not. The change
     * itself lands when a relay accepts it, and the room says so then.
     * docs/member-admin-promotion.md, Phase 11.
     */
    private fun adminAction(onDone: (String?) -> Unit, action: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { action() }.exceptionOrNull()
            if (failure is CancellationException) throw failure
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) { onDone(failure?.let { it.message ?: "Couldn't make that change" }) }
        }
    }

    /** Accepts becoming an admin of a keyed room. docs/member-admin-promotion.md, Phase 8. */
    fun acceptPromotion(localChatRoom: LocalChatRoom, offerId: HexKey, onDone: (String?) -> Unit) =
        adminAction(onDone) { chatRepository.acceptPromotion(localChatRoom, offerId)?.let { throw IllegalStateException(it) } }

    fun makeAdmin(localChatRoom: LocalChatRoom, memberPublicKey: HexKey, onDone: (String?) -> Unit) =
        adminAction(onDone) { chatRepository.promoteMember(localChatRoom, memberPublicKey) }

    /** Removes [adminPublicKey] as an admin; this device's own account is stepping down. */
    fun removeAsAdmin(localChatRoom: LocalChatRoom, adminPublicKey: HexKey, onDone: (String?) -> Unit) =
        adminAction(onDone) { chatRepository.demoteMember(localChatRoom, adminPublicKey) }

    /**
     * Leaves as an admin: steps down, after making [heir] an admin when this device
     * is the only one, and leaves once that is accepted. Leaves the screen as soon
     * as the first step is sent; a refusal stays on it and goes to [onFailed].
     */
    fun stepDownAndLeave(
        localChatRoom: LocalChatRoom,
        heir: HexKey?,
        onPopBackToRoute: (Route) -> Unit,
        onFailed: (String?) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { chatRepository.stepDownAndLeave(localChatRoom, heir) }.exceptionOrNull()
            if (failure is CancellationException) throw failure
            viewModelScope.launch(Dispatchers.Main) {
                if (failure == null) onPopBackToRoute(HomeRoute(activeUserPublicKey = activeUserPublicKey))
                else onFailed(failure.message)
            }
        }
    }

    /**
     * Finishes the room's founding invite, and reloads the screen. Reports null
     * when it went out, or why not -- naming the founders still without a key
     * package, since only they can publish one. docs/robust-group-admins.md,
     * Phase 4.
     */
    fun inviteFounders(chatRoomId: String, onDone: (MarmotGroupCreation.FoundingInvite) -> Unit = {}) {
        // Waits on relays for key packages, so a second tap would ask twice.
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val invite = runCatching { chatRepository.finishFoundingInvite(chatRoomId) }
                .getOrElse { MarmotGroupCreation.FoundingInvite.Failed(it.message ?: "Couldn't invite them. Please try again.") }
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) {
                isActionPending.value = false
                onDone(invite)
            }
        }
    }

    /**
     * Runs one Shares section action, reloads the screen, and reports: null for
     * done, or why not. Every one of them is a proposal or an answer the group
     * goes on with in the background, so done means sent, not finished.
     */
    private fun sharesAction(onDone: (String?) -> Unit, action: suspend () -> String?) {
        // One at a time: the section's buttons read this, so a second tap while the
        // first is on its way does nothing rather than reporting twice.
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val failure = try {
                action()
            } finally {
                initiateChatRoomDetail()
                viewModelScope.launch(Dispatchers.Main) { isActionPending.value = false }
            }
            viewModelScope.launch(Dispatchers.Main) { onDone(failure) }
        }
    }

    /** A rotation this device could propose, shown before it is: pressing it is the proposer's agreement to take part. */
    data class RotationProposal(val localChatRoom: LocalChatRoom, val preview: RotationPreview)

    var rotationProposal: RotationProposal? by mutableStateOf(null)
        private set

    /**
     * Asks who a rotation would take part and leave out, and shows it. Nothing is
     * sent until [rotateShares]. [onUnavailable] is told when there is nothing to
     * show -- the room has no key this device can rotate.
     */
    fun previewRotation(localChatRoom: LocalChatRoom, onUnavailable: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val preview = chatRepository.rotationPreview(localChatRoom)
            viewModelScope.launch(Dispatchers.Main) {
                if (preview == null) onUnavailable() else rotationProposal = RotationProposal(localChatRoom, preview)
            }
        }
    }

    fun dismissRotationProposal() {
        rotationProposal = null
    }

    /** Proposes the rotation [rotationProposal] showed. */
    fun rotateShares(proposal: RotationProposal, onDone: (String?) -> Unit) {
        rotationProposal = null
        sharesAction(onDone) { chatRepository.rotateShares(proposal.localChatRoom) }
    }

    fun approveShares(localChatRoom: LocalChatRoom, approval: SharesSummary.PendingApproval, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.approveShares(localChatRoom, approval) }

    fun proposeKeyState(localChatRoom: LocalChatRoom, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.proposeKeyState(localChatRoom) }

    fun abandonRotation(localChatRoom: LocalChatRoom, sessionId: String, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.abandonRotation(localChatRoom, sessionId) }

    fun askToBeRepaired(localChatRoom: LocalChatRoom, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.askToBeRepaired(localChatRoom) }

    /**
     * A removed member who still holds a share of the room's key, for the offer to
     * rotate without them, with who else it would leave out.
     */
    data class RotationOffer(val localChatRoom: LocalChatRoom, val memberPublicKey: HexKey, val preview: RotationPreview? = null)

    var rotationOffer: RotationOffer? by mutableStateOf(null)
        private set

    fun dismissRotationOffer() {
        rotationOffer = null
    }

    /** Proposes the rotation [rotationOffer] offered. [onDone] gets null on success, or why it could not. */
    fun rotateSharesWithout(offer: RotationOffer, onDone: (String?) -> Unit) {
        rotationOffer = null
        viewModelScope.launch(Dispatchers.IO) {
            val failure = chatRepository.rotateSharesWithout(offer.localChatRoom, offer.memberPublicKey)
            viewModelScope.launch(Dispatchers.Main) { onDone(failure) }
        }
    }

    /**
     * Turns "Allow peer-to-peer files" on or off, as an admin. [onDone] gets null once the
     * change is committed, or proposed for the group's signature in a governed room, or why
     * it could not be; the screen reads the group again either way.
     */
    fun setPeerToPeerFiles(localChatRoom: LocalChatRoom, allowed: Boolean, onDone: (String?) -> Unit) {
        // A tap while the last one is still on its way would propose the same change twice.
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val failure = try {
                runCatching { chatRepository.setPeerToPeerFiles(localChatRoom, allowed) }
                    .onFailure { if (it is CancellationException) throw it }
                    .exceptionOrNull()
            } finally {
                isActionPending.value = false
            }
            viewModelScope.launch(Dispatchers.Main) { onDone(failure?.let { it.message ?: it::class.simpleName ?: "Unknown error" }) }
            initiateChatRoomDetail()
        }
    }

    /** Enables `0x800d` account-devices requirement for [localChatRoom], or proposes it to the group quorum. */
    fun activateAccountDevices(
        localChatRoom: LocalChatRoom,
        onDone: (AccountDevicesActivationResult) -> Unit,
        onFailed: (String?) -> Unit = {},
    ) {
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = runCatching { chatRepository.activateAccountDevices(localChatRoom) }
            val failure = outcome.exceptionOrNull()
            if (failure is CancellationException) throw failure
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) {
                isActionPending.value = false
                outcome.onSuccess(onDone).onFailure { onFailed(it.message) }
            }
        }
    }

    /** Disbands the group as an admin, then leaves the screen: there is nothing left to show. */
    fun disbandGroup(localChatRoom: LocalChatRoom, onPopBackToRoute: (Route) -> Unit, onFailed: (String?) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { chatRepository.disbandChatRoom(localChatRoom) }.exceptionOrNull()
            viewModelScope.launch(Dispatchers.Main) {
                if (failure == null) {
                    onPopBackToRoute.invoke(HomeRoute(activeUserPublicKey = activeUserPublicKey))
                } else {
                    onFailed(failure.message)
                }
            }
        }
    }

    /**
     * Leaves the group, then leaves the screen. A refusal -- an admin, who has to
     * hand over admin first -- goes to [onFailed] in the words the refusal used, and
     * the screen stays. It used to escape the coroutine, which nobody saw and which
     * on Android is a crash. See docs/member-admin-promotion.md, Phase 10.
     */
    fun leaveGroup(
        localChatRoom: LocalChatRoom,
        onPopBackToRoute: (Route) -> Unit,
        onFailed: (String?) -> Unit = {},
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching {
                chatRepository.leaveChatRoom(
                    localChatRoom,
                    onCompletion = {
                        viewModelScope.launch(Dispatchers.Main) {
                            onPopBackToRoute.invoke(
                                HomeRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                )
                            )
                        }
                    }
                )
            }.exceptionOrNull()
            if (failure is CancellationException) throw failure
            if (failure != null) {
                logger.w(throwable = failure) { "Couldn't leave $chatRoomId" }
                viewModelScope.launch(Dispatchers.Main) { onFailed(failure.message) }
            }
        }
    }

    /**
     * Reads the room's stored marmot group events again.
     *
     * Nostr relays impose no ordering, so a group event can arrive before the group
     * can read it -- a message from an epoch whose commit has not landed, a commit
     * for an epoch ahead of the local one. Nothing revisits those once the gap
     * fills, which is what this is for.
     *
     * Only events with nothing to show for them are replayed, so pressing this on a
     * room where nothing went wrong changes nothing. The feed is observed, so
     * anything recovered appears in the message list without a refresh.
     */
    fun reindexMarmotGroupEvents() {
        if (reindexState is ReindexState.Running) return

        reindexState = ReindexState.Running
        viewModelScope.launch(Dispatchers.IO) {
            reindexState = try {
                val report = chatRepository.reindexMarmotGroupEvents(
                    chatRoomId = chatRoomId,
                    userPublicKey = activeUserPublicKey,
                )
                initiateChatRoomDetail()
                ReindexState.Done(report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Failed to reindex $chatRoomId", e)
                ReindexState.Failed(e.message ?: "Reindex failed")
            }
        }
    }

    /**
     * Asks every relay again for this room's whole group history, and fetches what this device
     * does not hold (Curare's resync).
     *
     * For a backfill that was interrupted: on a relay without NIP-77 the catch-up pages back only to
     * a watermark, and one killed between pages leaves the rest of its gap below the next watermark
     * for good (see `GroupBackfill`). This asks with no watermark -- reconciled where the relay can,
     * paged to the beginning where it cannot -- so whatever is missing is found either way.
     *
     * Then it waits for the queue to go quiet and says how many new events arrived. What arrives is
     * decrypted on the way in, as any group event is; *Reindex events* is for anything that then
     * still cannot be read.
     */
    fun resyncMarmotGroupEvents() {
        if (resyncState is ResyncState.Running) return
        val localChatRoom = (chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded)?.localChatRoom ?: return

        resyncState = ResyncState.Running
        viewModelScope.launch(Dispatchers.IO) {
            resyncState = try {
                val routingIds = localChatRoom.routingIds
                val stored = nostrRepository.observeGroupEventCount(routingIds)
                val before = stored.first()

                // The relays catch-up asks: this account's DM relays and the ones the room
                // announces. The defaults alone would miss a room whose events live elsewhere.
                val relayURLs = LiveSubscriptionManager.groupRelaysFrom(
                    rooms = listOf(localChatRoom),
                    dmRelays = chatRepository.getDmRelaysForPublicKey(activeUserPublicKey),
                )
                nostrRepository.queueNegentropySynchronizeRequest(
                    GroupBackfill.resyncRequests(
                        routingIds = routingIds,
                        relayURLs = relayURLs,
                        ownerPublicKey = activeUserPublicKey,
                    )
                )

                val settled = GroupBackfill.awaitQuiet(
                    outstanding = nostrRepository.observeUnsentSyncCount(GroupBackfill.RESYNC_PURPOSE),
                    stored = stored,
                )

                ResyncState.Done(fetched = stored.first() - before, settled = settled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Failed to resync $chatRoomId", e)
                ResyncState.Failed(e.message ?: "Resync failed")
            }
        }
    }

    fun softDeleteGroup(
        localChatRoom: LocalChatRoom,
        onPopBackToRoute: (Route) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.softDeleteChatRoom(
                chatRoom = localChatRoom.chatRoom,
                onCompletion = {
                    viewModelScope.launch(Dispatchers.Main) {
                        onPopBackToRoute.invoke(
                            HomeRoute(
                                activeUserPublicKey = activeUserPublicKey,
                            )
                        )
                    }
                }
            )
        }
    }


    companion object {
        private const val TAG = "ChatRoomDetailViewModel"

        /** How long the Shares section's inputs have to be still before it is read again. */
        internal const val SHARES_SETTLE_MILLIS = 250L

        /** Enough of a key to tell two founders apart when no profile is stored. */
        private const val SHORTENED_PUBLIC_KEY_LENGTH = 12

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            relayHint: String?,
            initialChatRoomDetailUIState: ChatRoomDetailUIState = ChatRoomDetailUIState.Loading,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatRoomDetailViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    relayHint = relayHint,
                    initialChatRoomDetailUIState = initialChatRoomDetailUIState,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository,
                )
            }
        }
    }
}