package mobi.giza.compose.ui.view.model

import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.identity.CredentialParser
import mobi.giza.compose.nostr.DirectMessagePeerSync
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.GroupLookup
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.Lookup
import mobi.giza.compose.managers.ConfederationName

/**
 * The form a group's admin fills in to propose a confederation (docs/confederation.md,
 * Phase 6): the groups, how many must act, a name and how long the proposal stays open.
 *
 * Every group on it -- this one included -- is looked up on the relays as it is added, and only
 * a group whose kind:0 and inbox (a 10044) the relays return can take part
 * (docs/confederation-without-coordinator.md, D5): the proposal is sealed to every group's inbox.
 * A profile this group signed and never sent is not public, so this group is looked up the same
 * way; and this group has to have an inbox this device holds the key of, since it is sent from it.
 */
class ProposeConfederationViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    initialProposeConfederationUIState: ProposeConfederationUIState,
    val chatRepository: ChatRepository,
    val nostrRepository: NostrRepository,
    val confederationRepository: ConfederationRepository,
    private val lookupTimeout: Duration = RELAY_LOOKUP_TIMEOUT,
) : ViewModel() {
    private val logger = Logger.withTag(TAG)

    /**
     * A flow updated atomically rather than a Compose state written in place: profile lookups
     * settle on IO threads while the member adds and removes groups on the main one, and a
     * read-modify-write from each would lose one of them -- a group left "looking" for good.
     */
    private val state = MutableStateFlow(initialProposeConfederationUIState)
    val uiState: StateFlow<ProposeConfederationUIState> = state.asStateFlow()

    val proposeConfederationUIState: ProposeConfederationUIState get() = state.value

    /** Applies [transform] to the loaded form, atomically; nothing while it is not loaded. */
    private fun updateLoaded(transform: (ProposeConfederationUIState.Loaded) -> ProposeConfederationUIState.Loaded) {
        state.update { current -> (current as? ProposeConfederationUIState.Loaded)?.let(transform) ?: current }
    }

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                state.value = ProposeConfederationUIState.Error("Couldn't find the group")
                return@launch
            }
            val disclosure = confederationRepository.disclosure(chatRoomId)
            val canTakePart = disclosure?.canTakePart == true
            state.value = ProposeConfederationUIState.Loaded(
                localChatRoom = localChatRoom,
                ownGroup = GroupLookup(chatRoomId, Lookup.Looking),
                adminCount = disclosure?.admins?.size?.takeIf { canTakePart },
                groupThreshold = disclosure?.threshold?.takeIf { canTakePart },
                isAdmin = confederationRepository.isAdmin(chatRoomId, activeUserPublicKey),
                canSign = GroupStatementCapability.roomIsOpen(localChatRoom) && chatRepository.canSign(chatRoomId),
                hasInbox = confederationRepository.holdsAnnouncedInbox(chatRoomId, activeUserPublicKey),
            )
            lookUp(chatRoomId)
        }
    }

    enum class AddResult { ADDED, NOT_AN_NPUB, ALREADY_ON_IT, TOO_MANY }

    /** Adds the group [raw] names -- an npub, or its 64-character hex -- and asks the relays for its profile. */
    fun addGroup(raw: String): AddResult {
        if (state.value !is ProposeConfederationUIState.Loaded) return AddResult.NOT_AN_NPUB
        val token = raw.trim()
        val publicKey = CredentialParser.npubOrNull(token)
            ?: token.lowercase().takeIf(ConfederationKinds::isPublicKey)
            ?: return AddResult.NOT_AN_NPUB

        var result = AddResult.ADDED
        updateLoaded { loaded ->
            if (publicKey == chatRoomId || loaded.invitees.any { it.publicKey == publicKey }) {
                result = AddResult.ALREADY_ON_IT
                loaded
            } else if (loaded.groupCount >= ConfederationKinds.MAX_SUPERGROUP_GROUPS) {
                // Every statement is sealed to every group: past this, one no longer fits a message.
                result = AddResult.TOO_MANY
                loaded
            } else {
                result = AddResult.ADDED
                loaded.copy(
                    invitees = loaded.invitees + GroupLookup(publicKey, Lookup.Looking),
                    // A new group raises the default majority with it, never past what was chosen.
                    threshold = maxOf(loaded.threshold, defaultThreshold(loaded.groupCount + 1)).coerceAtMost(loaded.groupCount + 1),
                )
            }
        }
        if (result == AddResult.ADDED) lookUp(publicKey)
        return result
    }

    fun removeGroup(publicKey: HexKey) {
        updateLoaded { loaded ->
            val invitees = loaded.invitees.filterNot { it.publicKey == publicKey }
            loaded.copy(
                invitees = invitees,
                threshold = loaded.threshold.coerceIn(ConfederationKinds.MIN_GROUPS, maxOf(ConfederationKinds.MIN_GROUPS, invitees.size + 1)),
            )
        }
    }

    fun setThreshold(threshold: Int) = updateLoaded { loaded ->
        loaded.copy(threshold = threshold.coerceIn(ConfederationKinds.MIN_GROUPS, maxOf(ConfederationKinds.MIN_GROUPS, loaded.groupCount)))
    }

    fun setExpiryDays(days: Int) = updateLoaded { loaded -> loaded.copy(expiryDays = days.coerceIn(1, MAX_EXPIRY_DAYS)) }

    /** Opens the group's signing session over the proposal and its own acceptance (D3). */
    fun propose(name: String, onSuccess: (sessionId: String) -> Unit, onFailure: () -> Unit) {
        val form = state.value as? ProposeConfederationUIState.Loaded ?: return
        if (!form.canPropose(name)) return
        updateLoaded { it.copy(isProposing = true) }

        viewModelScope.launch(Dispatchers.IO) {
            val session = runCatching {
                confederationRepository.proposeConfederation(
                    localChatRoom = form.localChatRoom,
                    userPublicKey = activeUserPublicKey,
                    invitees = form.invitees.map { it.publicKey },
                    threshold = form.threshold,
                    // The one place a confederation's name is normalised: typed, not yet
                    // signed. Once signed it is compared byte for byte (ConfederationName).
                    name = ConfederationName.bare(name),
                    expiresAt = Clock.System.now().epochSeconds + form.expiryDays * SECONDS_PER_DAY,
                )
            }.onFailure { logger.e("Could not propose a confederation for $chatRoomId", it) }.getOrNull()

            updateLoaded { it.copy(isProposing = false) }
            viewModelScope.launch(Dispatchers.Main) {
                if (session != null) onSuccess(session.id) else onFailure()
            }
        }
    }

    /** Asks the relays for [publicKey]'s kind:0, 10044 and 10050, and waits a while for the profile and the inbox (D5). */
    private fun lookUp(publicKey: HexKey) {
        // Not cancelled when its group is removed: what it settles then names nobody on the
        // form, and is dropped by [settle].
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                nostrRepository.queueSynchronizeNostrEvent(DirectMessagePeerSync.profileRequests(publicKey, DirectMessagePeerSync.GROUP_KINDS))
            }.onFailure { logger.w(throwable = it) { "Could not ask the relays about $publicKey" } }

            val profile: Profile? = withTimeoutOrNull(lookupTimeout) {
                nostrRepository.observeProfileWithPublicKey(publicKey).first { it?.isResolved() == true }
            }
            val inbox = profile != null && (publicKey == chatRoomId || withTimeoutOrNull(lookupTimeout) {
                while (!confederationRepository.hasInbox(publicKey)) delay(INBOX_POLL)
                true
            } == true)
            val lookup = profile?.let {
                val name = it.displayName?.takeIf(String::isNotBlank) ?: it.userName?.takeIf(String::isNotBlank)
                if (inbox) Lookup.Found(name = name, picture = it.picture) else Lookup.NoInbox(name = name, picture = it.picture)
            } ?: Lookup.NotFound
            settle(publicKey, lookup)
        }
    }

    private fun settle(publicKey: HexKey, lookup: Lookup) = updateLoaded { loaded ->
        if (publicKey == chatRoomId) {
            loaded.copy(ownGroup = loaded.ownGroup.copy(lookup = lookup))
        } else {
            loaded.copy(invitees = loaded.invitees.map { if (it.publicKey == publicKey) it.copy(lookup = lookup) else it })
        }
    }

    companion object {
        private const val TAG = "ProposeConfederationViewModel"
        private const val SECONDS_PER_DAY = 24L * 60 * 60
        val MAX_EXPIRY_DAYS = (ConfederationKinds.MAX_EXPIRY_SECONDS / SECONDS_PER_DAY).toInt()

        /** How long to wait on the relays for a group's profile before saying none was found. */
        val RELAY_LOOKUP_TIMEOUT = 20.seconds

        /** How often to look again for a group's inbox announcement while the relays are asked. */
        private val INBOX_POLL = 250.milliseconds

        /** A majority of the groups, never fewer than two: the rule a group's own quorum starts on. */
        fun defaultThreshold(groupCount: Int): Int = maxOf(ConfederationKinds.MIN_GROUPS, groupCount / 2 + 1)

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            initialProposeConfederationUIState: ProposeConfederationUIState = ProposeConfederationUIState.Loading,
            chatRepository: ChatRepository,
            nostrRepository: NostrRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ProposeConfederationViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    initialProposeConfederationUIState = initialProposeConfederationUIState,
                    chatRepository = chatRepository,
                    nostrRepository = nostrRepository,
                    confederationRepository = confederationRepository,
                )
            }
        }
    }
}
