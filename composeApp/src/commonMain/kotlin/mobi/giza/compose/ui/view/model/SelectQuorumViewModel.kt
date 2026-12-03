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
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.Quorum
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.ImplementationPendingRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.view.state.SelectQuorumUIState

/**
 * Last step of group creation: how many of the group have to agree, and then
 * actually building it.
 *
 * Every group a member makes is robust -- run on a t-of-n key its members
 * generate together -- so the only thing left to decide here is `t`. There used
 * to be a second kind, run by its creator alone; see
 * docs/remove-convenient-groups.md.
 */
class SelectQuorumViewModel(
    val activeUserPublicKey: HexKey,
    val name: String,
    val description: String?,
    val memberPublicKeys: List<HexKey>,
    initialSelectQuorumUIState: SelectQuorumUIState,
    val activeIdentityStateFlow: StateFlow<Identity?>,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository,
    val dkgRepository: DkgRepository,
): ViewModel() {

    var selectQuorumUIState: SelectQuorumUIState by mutableStateOf(initialSelectQuorumUIState)
        private set

    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    /**
     * Set as soon as the room exists. Creating a group is not idempotent, so a second
     * tap after the ceremony failed to start has to open this room rather than make
     * another one.
     */
    val createdChatRoomId: MutableState<String?> = mutableStateOf(null)

    /**
     * Set when the room was made but its key ceremony was not.
     *
     * The room is real and usable either way -- only the shared key is missing, and
     * it can be started again from the group's details. Worth saying rather than
     * navigating on, because the key is the whole of what makes the group robust.
     */
    val keyCeremonyNotStarted: MutableState<Boolean> = mutableStateOf(false)

    /**
     * Everyone who administers the group: the picked members plus the creator.
     *
     * Counted here only to offer a quorum. The admins themselves are read off
     * the ceremony this screen opens -- `ChillDkgRitualManager.proposeRitual`
     * builds its participants by the same rule, the room's members plus the
     * creator -- and `MarmotGroupCreation.createFor` makes the admin room from
     * those. See docs/robust-group-admins.md, Phase 1.
     */
    val adminCount: Int = (memberPublicKeys + activeUserPublicKey).distinct().size

    /**
     * Whether a group this size can be made at all. The member picker does not
     * let a smaller one through, but a route can be built by hand, and the
     * ceremony would refuse it later -- this screen is the honest place to say so.
     */
    val isPossible: Boolean = Quorum.isPossible(adminCount)

    /** Quorums this group can be run on. Empty when it is too small to be made. */
    val quorumRange: IntRange = if (isPossible) Quorum.range(adminCount) else IntRange.EMPTY

    /**
     * How many of [adminCount] admins have to approve a change. Starts on a simple
     * majority and is the user's to move.
     */
    val quorum: MutableState<Int> = mutableStateOf(Quorum.default(adminCount))

    fun initiate() {
        if (!isPossible) {
            logger.w("Asked to make a group of $adminCount; the floor is ${Quorum.MINIMUM_GROUP_SIZE}")
            selectQuorumUIState = SelectQuorumUIState.TooFewPeople
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            val members = memberPublicKeys.mapNotNull { publicKey ->
                nostrRepository.getProfileWithPublicKey(publicKey)
            }

            // The groups these people already have together, read from the room they
            // share without making it. A row from before ceremonies carried a name is
            // named by its room, which is what named it then.
            val existingGroups = dkgRepository
                .getOwnSessionsAmong((memberPublicKeys + activeUserPublicKey).toSet())
                .map { session ->
                    SelectQuorumUIState.ExistingGroup(
                        name = session.subject
                            ?: chatRepository.getChatRoomByIdentifier(session.chatRoomId)?.chatRoom?.subject
                    )
                }

            selectQuorumUIState = SelectQuorumUIState.Loaded(
                members = members,
                existingGroups = existingGroups,
            )
        }
    }

    fun setQuorum(value: Int) {
        // Past creation the quorum is the ceremony's, already on its way to
        // everybody; moving it here would change nothing.
        if (isActionPending.value || createdChatRoomId.value != null || !isPossible) return

        quorum.value = value.coerceIn(quorumRange)
    }

    /** Spells out what the chosen quorum costs the group day to day. */
    fun quorumExplanation(): String {
        val chosenQuorum = quorum.value

        return if (chosenQuorum == adminCount) {
            "Every admin has to agree. If one of you goes quiet, nothing about the group can change."
        } else {
            "Any $chosenQuorum of you can approve a change — the other ${adminCount - chosenQuorum} don't have to be around."
        }
    }

    /**
     * Makes the group: a NIP-17 room, and the key ceremony that makes it robust.
     *
     * NIP-17 has no admin, no privileged member and no MLS group. Membership is simply
     * the p-tag set every message carries, which is why there is nothing to invite
     * anyone to and no key package to wait on -- everybody picked is in the room the
     * moment it exists, and learns about it from the first message.
     *
     * That first message is the key ceremony, opened here rather than left for somebody
     * to find a button for.
     *
     * NIP-17 itself has nothing for the quorum to govern -- no group state to change, and
     * a different member set is simply a different room -- so the only thing that can
     * carry it is a key the group generates together and can only sign with t of n of
     * them present. Everything that ceremony needs is settled by the time the room
     * exists: who is in it, and how many of them have to agree. Waiting would mean
     * handing the user the room they asked for minus the thing that makes it robust.
     *
     * Opening it is also how the rest of the group hears of the room at all. Standing up
     * a NIP-17 room sends nothing to anybody; the proposal is the first event out, and
     * the inbound path builds the same room on the other side from its p-tags. The
     * group's admin room, a Marmot room whose id is derived from the key, follows once
     * the ceremony completes -- `CeremonyFollowThrough` makes it.
     */
    fun createGroup(
        onNavigateToRoute: (Route) -> Unit
    ) {
        if (isActionPending.value) return

        // A group this small is refused before anything is made; see [isPossible].
        if (!isPossible) {
            selectQuorumUIState = SelectQuorumUIState.TooFewPeople
            return
        }

        // The room exists and its ceremony did not start. The user has read that and
        // wants the chat; the ceremony can be started from there.
        createdChatRoomId.value?.let { chatRoomId ->
            onNavigateToRoute.invoke(
                ChatRoomMessagingRoute(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    relayHint = null
                )
            )
            return
        }

        // The ceremony needs the 32-byte host-key seed: the raw nostr secret for local
        // identities, or the device-local hostKeySeed for a NIP-46 remote signer.
        val nostrPrivateKey = activeIdentityStateFlow.value?.hostKeySeed
        if (nostrPrivateKey == null) {
            selectQuorumUIState = SelectQuorumUIState.Error(
                "Couldn't read your keys. Please try again."
            )
            return
        }

        isActionPending.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.createNip17ChatRoom(
                userPublicKey = activeUserPublicKey,
                participantPublicKeys = memberPublicKeys,
                subject = name,
                description = description
            )

            if (localChatRoom == null) {
                withContext(Dispatchers.Main) {
                    isActionPending.value = false
                    onNavigateToRoute.invoke(
                        ImplementationPendingRoute("Something went wrong")
                    )
                }
                return@launch
            }

            createdChatRoomId.value = localChatRoom.chatRoom.id

            // The room's membership is the set this screen was opened for, so the
            // quorum picked against [adminCount] is the same t-of-n the ceremony is
            // asked for.
            //
            // Named outright, never left to the room. The room's id is derived from
            // its members, so the same people making a second group get the first
            // group's room back, still under the first group's name; the group being
            // made here is called what the user typed, and so is the room its key
            // makes. A ceremony still running under this name is handed back rather
            // than opened twice. docs/nip17-multiple-ceremonies.md, Phase 2.
            val session = dkgRepository.proposeRitual(
                localChatRoom = localChatRoom,
                userPublicKey = activeUserPublicKey,
                nostrPrivateKey = nostrPrivateKey,
                threshold = quorum.value,
                subject = name.takeIf { it.isNotBlank() },
            )

            withContext(Dispatchers.Main) {
                isActionPending.value = false

                if (session == null) {
                    // Nothing is rolled back: the room works, the group can talk in it,
                    // and the ceremony can be opened again from the group's details.
                    // Said here rather than navigated past, because a robust group
                    // without a shared key is not what the user asked for.
                    logger.e("Created ${localChatRoom.chatRoom.id} without a key ceremony")
                    keyCeremonyNotStarted.value = true
                    return@withContext
                }

                onNavigateToRoute.invoke(
                    ChatRoomMessagingRoute(
                        activeUserPublicKey = activeUserPublicKey,
                        chatRoomId = localChatRoom.chatRoom.id,
                        relayHint = null
                    )
                )
            }
        }
    }

    companion object {
        private const val TAG = "SelectQuorumViewModel"

        fun factory(
            activeUserPublicKey: HexKey,
            name: String,
            description: String?,
            memberPublicKeys: List<HexKey>,
            initialSelectQuorumUIState: SelectQuorumUIState = SelectQuorumUIState.Loading,
            activeIdentityStateFlow: StateFlow<Identity?>,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository,
            dkgRepository: DkgRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SelectQuorumViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    name = name,
                    description = description,
                    memberPublicKeys = memberPublicKeys,
                    initialSelectQuorumUIState = initialSelectQuorumUIState,
                    activeIdentityStateFlow = activeIdentityStateFlow,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository,
                    dkgRepository = dkgRepository
                )
            }
        }
    }
}
