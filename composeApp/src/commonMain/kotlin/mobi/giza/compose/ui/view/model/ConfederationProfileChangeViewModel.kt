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
import mobi.giza.compose.managers.ConfederationProfileRefusal
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationProfileChangeUIState
import mobi.giza.compose.ui.view.state.ConfederationProfileChangeUIState.Field
import mobi.giza.compose.ui.view.state.ConfederationProfileChangeUIState.FieldName

/**
 * One change to a confederation's profile from one of its groups, and the group's answer to it
 * (docs/confederation-profile.md, D3). Answering is a group signature, so each button opens a
 * signing session and the screen goes to it; one answer at a time.
 */
class ConfederationProfileChangeViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    val changeId: HexKey,
    initialUIState: ConfederationProfileChangeUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag(TAG)
    private val state = MutableStateFlow(initialUIState)
    val uiState: StateFlow<ConfederationProfileChangeUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId) ?: run {
                state.value = ConfederationProfileChangeUIState.Error("Couldn't find the group")
                return@launch
            }
            val canAnswer = GroupStatementCapability.roomIsOpen(localChatRoom) && chatRepository.canSign(chatRoomId) &&
                confederationRepository.isAdmin(chatRoomId, activeUserPublicKey) &&
                confederationRepository.holdsAnnouncedInbox(chatRoomId, activeUserPublicKey)
            val base = confederationRepository.profileBaseOf(changeId)

            combine(
                confederationRepository.observeProfileChange(changeId),
                confederationRepository.observePendingProfileAnswer(chatRoomId, changeId),
            ) { status, pending -> status to pending }.collect { (status, pending) ->
                if (status == null) {
                    state.value = ConfederationProfileChangeUIState.NotHeld
                    return@collect
                }
                val acting = (state.value as? ConfederationProfileChangeUIState.Loaded)?.isActing == true
                state.value = ConfederationProfileChangeUIState.Loaded(
                    localChatRoom = localChatRoom,
                    status = status,
                    confederationName = confederationRepository.membership(status.change.confederation)?.name ?: "",
                    differences = differences(base, ConfederationProfileRefusal.metadataOf(status.change.profile)),
                    names = status.change.groups.associateWith { confederationRepository.nameOf(it, chatRoomId) },
                    canAnswer = canAnswer,
                    pendingSessionId = pending?.id,
                    isActing = acting,
                )
            }
        }
    }

    fun endorse(onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeProfileEndorsement(loaded.localChatRoom, activeUserPublicKey, changeId)
    }

    /** An objection, with [reason]; from the group that proposed the change, its withdrawal. */
    fun objectTo(reason: String, onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeProfileObjection(loaded.localChatRoom, activeUserPublicKey, changeId, reason.trim())
    }

    private fun act(
        onSuccess: (String) -> Unit,
        onFailure: () -> Unit,
        propose: suspend (ConfederationProfileChangeUIState.Loaded) -> FrostSigningSession,
    ) {
        val loaded = state.value as? ConfederationProfileChangeUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationProfileChangeUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            val session = runCatching { propose(loaded) }
                .onFailure { logger.e("Could not ask $chatRoomId to answer $changeId", it) }
                .getOrNull()
            state.update { (it as? ConfederationProfileChangeUIState.Loaded)?.copy(isActing = false) ?: it }
            viewModelScope.launch(Dispatchers.Main) { if (session != null) onSuccess(session.id) else onFailure() }
        }
    }

    companion object {
        private const val TAG = "ConfederationProfileChangeViewModel"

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
            initialUIState: ConfederationProfileChangeUIState = ConfederationProfileChangeUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationProfileChangeViewModel(activeUserPublicKey, chatRoomId, changeId, initialUIState, chatRepository, confederationRepository)
            }
        }
    }
}
