package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.UserMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.managers.ConfederationChangeRefusal
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState.Field
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState.FieldName

/**
 * One proposal for a confederation to sign something -- a profile, a post, its charter -- from one of
 * its groups, and the group's answer to it (docs/confederation-profile.md, D3;
 * docs/confederation-proposals.md). Answering is a group signature, so each button opens a signing
 * session and the screen goes to it; one answer at a time.
 *
 * [requestedId] may be a signing attempt's id, from a line written before lines named the proposal: the
 * repository reads it as the proposal the attempt was signing.
 */
class ConfederationChangeViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    /** The proposal's id, or a signing attempt's: see the class's note. */
    val requestedId: HexKey,
    initialUIState: ConfederationChangeUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag(TAG)
    private val state = MutableStateFlow(initialUIState)
    val uiState: StateFlow<ConfederationChangeUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId) ?: run {
                state.value = ConfederationChangeUIState.Error("Couldn't find the group")
                return@launch
            }
            val canAnswer = GroupStatementCapability.roomIsOpen(localChatRoom) && chatRepository.canSign(chatRoomId) &&
                confederationRepository.isAdmin(chatRoomId, activeUserPublicKey) &&
                confederationRepository.holdsAnnouncedInbox(chatRoomId, activeUserPublicKey)
            val changeId = confederationRepository.proposalIdOf(requestedId)
            val base = confederationRepository.profileBaseOf(changeId)

            combine(
                confederationRepository.observeChange(changeId),
                confederationRepository.observePendingChangeAnswer(chatRoomId, changeId),
            ) { status, pending -> status to pending }.collect { (status, pending) ->
                if (status == null) {
                    state.value = ConfederationChangeUIState.NotHeld
                    return@collect
                }
                val acting = (state.value as? ConfederationChangeUIState.Loaded)?.isActing == true
                val membership = confederationRepository.membership(status.change.confederation)
                val membershipMatches = membership != null &&
                    status.change.groups.toSet() == membership.groups.toSet() &&
                    (!membership.fromRecord || status.change.threshold == membership.threshold)
                state.value = ConfederationChangeUIState.Loaded(
                    localChatRoom = localChatRoom,
                    status = status,
                    confederationName = membership?.name ?: "",
                    // Only a profile is a difference from something; a post or a charter is shown as itself.
                    differences = if (status.change.isProfile) differences(base, ConfederationChangeRefusal.metadataOf(status.change.event)) else emptyList(),
                    names = status.change.groups.associateWith { confederationRepository.nameOf(it, chatRoomId) },
                    canAnswer = canAnswer && membershipMatches,
                    pendingSessionId = pending?.id,
                    isActing = acting,
                )
            }
        }
    }

    fun endorse(onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeEndorsement(loaded.localChatRoom, activeUserPublicKey, loaded.status.change.id)
    }

    /** An objection, with [reason]; from the group that proposed the change, its withdrawal. */
    fun objectTo(reason: String, onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeObjection(loaded.localChatRoom, activeUserPublicKey, loaded.status.change.id, reason.trim())
    }

    private fun act(
        onSuccess: (String) -> Unit,
        onFailure: () -> Unit,
        propose: suspend (ConfederationChangeUIState.Loaded) -> FrostSigningSession,
    ) {
        val loaded = state.value as? ConfederationChangeUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationChangeUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            val session = runCatching { propose(loaded) }
                .onFailure { logger.e("Could not ask $chatRoomId to answer ${loaded.status.change.id}", it) }
                .getOrNull()
            state.update { (it as? ConfederationChangeUIState.Loaded)?.copy(isActing = false) ?: it }
            viewModelScope.launch(Dispatchers.Main) { if (session != null) onSuccess(session.id) else onFailure() }
        }
    }

    companion object {
        private const val TAG = "ConfederationChangeViewModel"

        /** The fields a person edits that differ between [before] and [after]. */
        fun differences(before: UserMetadata?, after: UserMetadata?): List<Field> {
            fun String?.clean() = this?.takeIf { it.isNotBlank() }
            return listOf(
                Field(FieldName.NAME, before?.anyName().clean(), after?.anyName().clean()),
                Field(FieldName.ABOUT, before?.about.clean(), after?.about.clean()),
                Field(FieldName.PICTURE, before?.picture.clean(), after?.picture.clean()),
                Field(FieldName.WEBSITE, before?.website.clean(), after?.website.clean()),
                Field(FieldName.NIP05, before?.nip05.clean(), after?.nip05.clean()),
            ).filter { it.before != it.after }
        }

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            changeId: HexKey,
            initialUIState: ConfederationChangeUIState = ConfederationChangeUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationChangeViewModel(activeUserPublicKey, chatRoomId, changeId, initialUIState, chatRepository, confederationRepository)
            }
        }
    }
}
