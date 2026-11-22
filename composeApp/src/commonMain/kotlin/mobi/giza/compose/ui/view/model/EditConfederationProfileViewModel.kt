package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.composable.widgets.NostrProfileFieldStates
import mobi.giza.compose.ui.view.state.EditConfederationProfileUIState

/**
 * The form for a change to a confederation's profile (docs/confederation-profile.md, D2). Pressing
 * the button proposes rather than saves: the group chosen signs a statement proposing the change,
 * sealed to every other member group's inbox, and the screen hands over to that signing session.
 */
class EditConfederationProfileViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    val confederationId: HexKey,
    initialUIState: EditConfederationProfileUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag(TAG)
    private val state = MutableStateFlow(initialUIState)
    val uiState: StateFlow<EditConfederationProfileUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val membership = confederationRepository.membership(confederationId) ?: run {
                state.value = EditConfederationProfileUIState.NotHeld
                return@launch
            }
            val groups = confederationRepository.proposingGroupsFor(activeUserPublicKey, confederationId)
                .sortedBy { if (it == chatRoomId) 0 else 1 }
            state.value = EditConfederationProfileUIState.Loaded(
                confederationId = confederationId,
                name = membership.name,
                threshold = membership.threshold,
                groupCount = membership.groups.size,
                profile = confederationRepository.observeProfile(confederationId).first(),
                proposingGroups = groups,
                names = membership.groups.associateWith { confederationRepository.nameOf(it) },
                problem = if (groups.isEmpty()) confederationRepository.profileChangeProblem(chatRoomId, activeUserPublicKey, confederationId) else null,
                selectedGroup = groups.firstOrNull(),
            )
        }
    }

    fun select(group: HexKey) = state.update { (it as? EditConfederationProfileUIState.Loaded)?.copy(selectedGroup = group) ?: it }

    /**
     * Asks the selected group to propose [fields] as the confederation's profile. [onFailure] gets a
     * reason a person can read when there is one: a profile too long for every group's seal.
     */
    fun propose(fields: NostrProfileFieldStates, onSuccess: (groupId: String, sessionId: String) -> Unit, onFailure: (String?) -> Unit) {
        val loaded = state.value as? EditConfederationProfileUIState.Loaded ?: return
        val group = loaded.selectedGroup ?: return
        if (loaded.isActing) return
        state.update { (it as? EditConfederationProfileUIState.Loaded)?.copy(isActing = true) ?: it }
        val template = fields.template(loaded.profile)
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val room = chatRepository.getChatRoomByIdentifier(group) ?: throw IllegalStateException("Couldn't find the group")
                confederationRepository.proposeProfileChange(room, activeUserPublicKey, confederationId, template.tags, template.content)
            }.onFailure { logger.e("Could not propose a profile for $confederationId", it) }
            state.update { (it as? EditConfederationProfileUIState.Loaded)?.copy(isActing = false) ?: it }
            viewModelScope.launch(Dispatchers.Main) {
                result.fold(
                    onSuccess = { onSuccess(group, it.id) },
                    onFailure = { onFailure((it as? IllegalStateException)?.message?.takeIf { message -> message.startsWith("This profile is too long") }) },
                )
            }
        }
    }

    companion object {
        private const val TAG = "EditConfederationProfileViewModel"

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            confederationId: HexKey,
            initialUIState: EditConfederationProfileUIState = EditConfederationProfileUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                EditConfederationProfileViewModel(activeUserPublicKey, chatRoomId, confederationId, initialUIState, chatRepository, confederationRepository)
            }
        }
    }
}
