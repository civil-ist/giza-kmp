package mobi.giza.compose.ui.view.model

import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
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
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.exceptions.MarmotKeyPackageProfileException
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.AddMemberToChatRoomConfirmationUIState

/**
 * Inviting one person into a room that already exists -- the app's one way of
 * adding a member after a room's founding.
 *
 * Only a room with a threshold key behind it takes one. A room without is a
 * one-to-one chat or a group its creator runs alone, and a third person invited
 * into either is a group run by one person, which Giza no longer makes. The
 * people in it can make a group together instead, robust from the start. The
 * rule lives here, at the one entrance `MarmotRoomEntryPointsJvmTest` pins, and
 * not in the DAO, whose invite the tests drive on keyless rooms to exercise MLS
 * itself. See docs/remove-convenient-groups.md, D7.
 */
class AddMemberToChatRoomConfirmationViewModel(
    val chatRoomId: String,
    val activeUserPublicKey: HexKey,
    val profilePublicKey: HexKey,
    val relayHint: String?,
    initialAddMemberToChatRoomConfirmationUIState: AddMemberToChatRoomConfirmationUIState,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository
): ViewModel() {

    var addMemberToChatRoomConfirmationUIState: AddMemberToChatRoomConfirmationUIState by mutableStateOf(initialAddMemberToChatRoomConfirmationUIState)
        private set

    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    fun initiate() {
        logger.d("compressed (most likely chat room): $chatRoomId")
        // Get ChatRoomById
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)

            if (localChatRoom == null) {
                addMemberToChatRoomConfirmationUIState =
                    AddMemberToChatRoomConfirmationUIState.Error("Couldn't load chat")
                return@launch
            }

            // Said before anything is looked up for the invitee: there is nothing to
            // wait on the relays for if the room will not take them.
            if (!takesNewMembers(chatRoomId)) {
                addMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Error(KEYLESS_ROOM)
                return@launch
            }

            if (profilePublicKey.isBlank()) {
                addMemberToChatRoomConfirmationUIState =
                    AddMemberToChatRoomConfirmationUIState.Error("Failed to find profile...")
                return@launch
            }

            // A direct npub/nprofile/hex invitee may not have cached kind:0 metadata yet.
            // Fall back to a pubkey placeholder while requesting metadata alongside the key
            // package so confirmation stays usable and upgrades live when metadata arrives.
            val placeholderProfile = Profile(
                publicKey = profilePublicKey,
                nostrEventId = "",
            )
            val initialProfile = runCatching {
                nostrRepository.getProfileWithPublicKey(profilePublicKey)
            }.getOrNull()
            var latestProfile = initialProfile ?: placeholderProfile

            // Don't depend on the bulk sync the previous screen fired asynchronously — the
            // contact list is tappable long before that relay round-trip can finish. Ask for
            // this one peer's key package (and metadata if unknown) ourselves.
            scheduleKeyPackageSync(includeMetadata = initialProfile == null)

            // Wait for the relays, but don't spin forever with no explanation. Cancelling this
            // job (rather than testing a shared flag) is what keeps the timeout from racing the
            // arrival and clobbering a Loaded state.
            val lookupTimeout = launch {
                delay(RELAY_LOOKUP_TIMEOUT)
                addMemberToChatRoomConfirmationUIState =
                    AddMemberToChatRoomConfirmationUIState.Error("Profile missing key package event. Try again later, or ask ${latestProfile.humanReadableNameOrPubkey()} to set up encrypted messaging.")
            }

            // Observe rather than read once: the key package usually lands a moment after
            // this screen opens, and the old one-shot read latched a terminal error that no
            // amount of waiting could clear.
            // The package has to fit the room: a current-profile room can add only a
            // current-profile leaf, and the newest package of any profile is, while a
            // peer publishes both, deliberately the legacy one.
            val roomGroup = runCatching { localChatRoom.chatRoom.toMlsGroup() }.getOrNull()
            val roomProfile = roomGroup
                ?.let { if (it.currentGroupState().isCurrentProfile) MarmotProfile.CURRENT else MarmotProfile.LEGACY }
                ?: MarmotProfile.LEGACY
            // And it has to be in the group's suite: a peer on MDK publishes one per suite, and
            // either can be the newer (docs/post-quantum-ciphersuites.md, Phase 0).
            val roomSuite = roomGroup?.cipherSuite?.id ?: MlsCiphersuite.DEFAULT.id
            val profileFlow = runCatching {
                nostrRepository.observeProfileWithPublicKey(profilePublicKey)
            }.getOrNull()
                ?.onStart { emit(initialProfile) }
                ?: flowOf(initialProfile)

            combine(
                chatRepository.observeMarmotKeyPackageForPublicKey(profilePublicKey, roomProfile, roomSuite)
                    .distinctUntilChanged(),
                profileFlow.distinctUntilChanged(),
            ) { marmotKeyPackage, observedProfile ->
                marmotKeyPackage to (observedProfile ?: placeholderProfile)
            }.collect { (marmotKeyPackage, resolvedProfile) ->
                latestProfile = resolvedProfile
                if (marmotKeyPackage != null) {
                    lookupTimeout.cancel()
                    addMemberToChatRoomConfirmationUIState =
                        AddMemberToChatRoomConfirmationUIState.Loaded(
                            localChatRoom = localChatRoom,
                            profile = resolvedProfile,
                            marmotKeyPackage = marmotKeyPackage
                        )
                }
            }
        }
    }

    private suspend fun scheduleKeyPackageSync(includeMetadata: Boolean) {
        val kinds = if (includeMetadata) {
            arrayOf(KeyPackageEvent.KIND, MetadataEvent.KIND)
        } else {
            arrayOf(KeyPackageEvent.KIND)
        }
        val synchronizationFilter = SynchronizationFilter(
            authors = arrayOf(profilePublicKey),
            kinds = kinds,
        )
        runCatching {
            nostrRepository.queueNegentropySynchronizeRequest(
                Relays.DefaultDMRelayList.map { relay ->
                    NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayURL = relay.url,
                            synchronizationFilter = synchronizationFilter
                        ),
                        purpose = "key-packages",
                        synchronizationFilter = synchronizationFilter,
                        relayURL = relay.url,
                        level = 0
                    )
                }
            )
        }
    }

    fun inviteToChatRoom(
        localChatRoom: LocalChatRoom,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
        onInviteSent: () -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            // Again at the act, because a screen not drawing a button is not a guard.
            if (!takesNewMembers(localChatRoom.chatRoom.id)) {
                isActionPending.value = false
                addMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Error(KEYLESS_ROOM)
                return@launch
            }

            // Invite member. `inviteMember` can throw (no MLS state for the room, credential
            // identity mismatch); reporting success regardless popped the user back to the chat
            // as though an invite had been sent when nothing was ever queued.
            val outcome = runCatching {
                chatRepository.inviteMember(
                    localChatRoom = localChatRoom,
                    peerPublicKey = peerPublicKey,
                    peerKeyPackage = peerKeyPackage
                )
            }

            outcome.exceptionOrNull()?.let { e ->
                logger.e("Failed to invite $peerPublicKey to ${localChatRoom.chatRoom.id}", e)
                isActionPending.value = false
                // A key package on the wrong profile is the one failure the member can
                // fix, and a commit still waiting for a relay is the one that fixes
                // itself, so both are shown as themselves rather than as "try again".
                addMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Error(
                    when (e) {
                        is MarmotKeyPackageProfileException, is MarmotCommitPendingException, is MarmotConvergencePendingException -> e.message
                        else -> null
                    } ?: "Couldn't send the invite. Please try again."
                )
                return@launch
            }

            viewModelScope.launch(Dispatchers.Main) {
                onInviteSent.invoke()
            }
        }
    }

    /** Whether [chatRoomId] has a threshold key behind it, which is what lets it grow. */
    private suspend fun takesNewMembers(chatRoomId: String): Boolean =
        chatRepository.groupKeyState(chatRoomId) != null

    companion object {
        private const val TAG = "AddMemberToChatRoomConfirmationViewModel"

        /** Says what to do instead, because the person asking can do it. */
        const val KEYLESS_ROOM =
            "Only a group can take new members. Make a group with everyone instead — it's run by all of you together."

        /** How long to wait on the relays before telling the user we came up empty. */
        private val RELAY_LOOKUP_TIMEOUT = 20.seconds

        fun factory(
            activeUserPublicKey: HexKey,
            profilePublicKey: HexKey,
            chatRoomId: HexKey,
            relayHint: String?,
            initialAddMemberToChatRoomConfirmationUIState: AddMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Loading,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AddMemberToChatRoomConfirmationViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    profilePublicKey = profilePublicKey,
                    relayHint = relayHint,
                    initialAddMemberToChatRoomConfirmationUIState = initialAddMemberToChatRoomConfirmationUIState,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository,
                )
            }
        }
    }
}