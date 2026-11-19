package mobi.giza.compose.ui.view.model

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
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import mobi.giza.compose.managers.FoundingAdmins
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.MarmotReindexReport
import mobi.giza.compose.managers.WalletRefusal
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.ui.view.state.SharesSummary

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
     * Held here rather than in [ChatRoomDetailUIState] because a replay does not
     * change what the screen is showing -- the message list is observed elsewhere
     * and updates itself -- it only changes what the button has to say for itself.
     */
    var reindexState: ReindexState by mutableStateOf(ReindexState.Idle)
        private set

    sealed interface ReindexState {
        data object Idle : ReindexState

        data object Running : ReindexState

        data class Done(val report: MarmotReindexReport) : ReindexState

        data class Failed(val message: String) : ReindexState
    }



    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    fun initiateChatRoomDetail() {
        logger.d("compressed (most likely chat room): $chatRoomId")
        // Get ChatRoomById
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)

            logger.d("localChatRoom: $localChatRoom")
            chatRoomDetailUIState = if (localChatRoom == null) {
                // Initiate new chat... and navigate to new chat...
                ChatRoomDetailUIState.Error("Missing chat room")
            } else {
                // One read of the capability for the two things that need it. It
                // walks the room's ceremonies looking for a share, so asking twice
                // would do the same walk twice for one answer.
                val canSign = localChatRoom.chatRoom.mlsGroupState != null &&
                    chatRepository.canSign(chatRoomId)

                // Governance is the current profile's: a leaf the group's admin policy
                // names, in a room still open. Read off the stored state once.
                val group = localChatRoom.chatRoom.takeIf { it.marmotProfile() == MarmotProfile.CURRENT }?.toMlsGroup()
                val isDisbanded = group?.currentGroupState()?.isDisbanded == true
                val canGovern = group != null && group.isLocalAdmin() && !isDisbanded && localChatRoom.chatRoom.leftGroupAt == null

                val groupKeyState = chatRepository.groupKeyState(chatRoomId)
                // W5: a guarded group's subgroups have to be guarded, which Giza
                // cannot certify -- docs/giza-wallet-removal.md.
                val subgroupsNeedAWallet = groupKeyState?.birthCertificateJson
                    ?.let { Event.fromJsonOrNull(it) }
                    ?.let(WalletRefusal::isGuarded) == true

                // The founding members, against what the ceremony that made the
                // room's key said: who the policy leaves out, and who the founding
                // invite never reached. docs/robust-group-admins.md, Phases 3 and 4.
                val missingFoundingAdmins = (chatRepository.foundingAdmins(chatRoomId) as? FoundingAdmins.Check.Missing)
                    ?.publicKeys
                    .orEmpty()
                val uninvitedFounders = chatRepository.uninvitedFounders(localChatRoom)

                ChatRoomDetailUIState.Loaded(
                    localChatRoom = localChatRoom,
                    groupKeyState = groupKeyState,
                    signedGroupKeyStateEvent = chatRepository.signedGroupKeyStateEvent(chatRoomId),
                    subgroups = chatRepository.subgroupsOf(chatRoomId),
                    parentChatRoomId = chatRepository.parentOf(chatRoomId),
                    canAddSubgroup = canSign && !subgroupsNeedAWallet,
                    subgroupsNeedAWallet = canSign && subgroupsNeedAWallet,
                    canGovern = canGovern,
                    isDisbanded = isDisbanded,
                    shares = chatRepository.sharesSummary(localChatRoom),
                    missingFoundingAdmins = missingFoundingAdmins,
                    uninvitedFounders = uninvitedFounders,
                    founderNames = (missingFoundingAdmins + uninvitedFounders).associateWith { publicKey ->
                        nostrRepository.getProfileWithPublicKey(publicKey)?.humanReadableNameOrPubkey()
                            ?: publicKey.take(SHORTENED_PUBLIC_KEY_LENGTH)
                    },
                    adminRoomId = if (localChatRoom.chatRoom.mlsGroupState == null) chatRepository.adminRoomOf(chatRoomId) else null,
                )
            }
        }
    }

    /**
     * Removes [memberPublicKey] as an admin, and reloads the screen. The commit is
     * applied when a relay accepts it, so the member's row stays until then; the
     * line saying they were removed is there at once.
     */
    fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey, onDone: (String?) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            // Asked before the removal, while they are still in the room's roster.
            val heldShare = chatRepository.holdsShare(localChatRoom, memberPublicKey)
            val failure = runCatching { chatRepository.removeMember(localChatRoom, memberPublicKey) }
                .exceptionOrNull()
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) {
                onDone(failure?.message)
                // The removal takes them out of the room, not out of the key: they
                // can still help sign until the shares are rotated without them.
                // A second act, offered rather than folded in -- it needs every
                // remaining holder (docs/frost-share-refresh.md, Phase 9).
                if (failure == null && heldShare) rotationOffer = RotationOffer(localChatRoom, memberPublicKey)
            }
        }
    }

    /**
     * Adds the founding members the room's admin policy is missing, as an admin,
     * and reloads the screen. One commit, applied when a relay accepts it, so the
     * warning stays until then. docs/robust-group-admins.md, Phase 3.
     */
    fun addMissingFoundingAdmins(localChatRoom: LocalChatRoom, missing: Set<HexKey>, onDone: (String?) -> Unit = {}) {
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { chatRepository.addAdmins(localChatRoom, missing) }.exceptionOrNull()
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) {
                isActionPending.value = false
                onDone(failure?.message)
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
        viewModelScope.launch(Dispatchers.IO) {
            val failure = action()
            initiateChatRoomDetail()
            viewModelScope.launch(Dispatchers.Main) { onDone(failure) }
        }
    }

    fun rotateShares(localChatRoom: LocalChatRoom, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.rotateShares(localChatRoom) }

    fun approveShares(localChatRoom: LocalChatRoom, approval: SharesSummary.PendingApproval, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.approveShares(localChatRoom, approval) }

    fun abandonRotation(localChatRoom: LocalChatRoom, sessionId: String, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.abandonRotation(localChatRoom, sessionId) }

    fun askToBeRepaired(localChatRoom: LocalChatRoom, onDone: (String?) -> Unit) =
        sharesAction(onDone) { chatRepository.askToBeRepaired(localChatRoom) }

    /** A removed member who still holds a share of the room's key, for the offer to rotate without them. */
    data class RotationOffer(val localChatRoom: LocalChatRoom, val memberPublicKey: HexKey)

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

    fun leaveGroup(
        localChatRoom: LocalChatRoom,
        onPopBackToRoute: (Route) -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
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
                ReindexState.Done(
                    chatRepository.reindexMarmotGroupEvents(
                        chatRoomId = chatRoomId,
                        userPublicKey = activeUserPublicKey,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.e("Failed to reindex $chatRoomId", e)
                ReindexState.Failed(e.message ?: "Reindex failed")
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