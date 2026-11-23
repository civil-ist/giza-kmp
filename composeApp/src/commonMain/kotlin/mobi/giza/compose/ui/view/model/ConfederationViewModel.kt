package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationUIState

/**
 * A formed confederation from one of its member groups (docs/confederation-profile.md, D1): its
 * profile, its groups, the proposals for it to sign something, its posts and its charter. Watched,
 * since a proposal, an answer and a newly signed event all arrive while the screen is open.
 */
class ConfederationViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    val confederationId: HexKey,
    initialConfederationUIState: ConfederationUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val state = MutableStateFlow(initialConfederationUIState)
    val uiState: StateFlow<ConfederationUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId) ?: run {
                state.value = ConfederationUIState.Error("Couldn't find the group")
                return@launch
            }
            val membership = confederationRepository.membership(confederationId) ?: run {
                state.value = ConfederationUIState.NotHeld
                return@launch
            }
            val holders = confederationRepository.roleHolders(confederationId)
            val names = membership.groups.associateWith { confederationRepository.nameOf(it, chatRoomId) }
            val groups = membership.groups.map { group ->
                ConfederationUIState.Group(group, names.getValue(group), holders[group].orEmpty().map { confederationRepository.nameOf(it) })
            }
            val readsChanges = confederationRepository.isAdmin(chatRoomId, activeUserPublicKey)
            val problem = confederationRepository.changeProblem(chatRoomId, activeUserPublicKey, confederationId)
            val formingProposalId = confederationRepository.formingProposalOf(confederationId)

            combine(
                combine(
                    confederationRepository.observeProfile(confederationId),
                    confederationRepository.observeChanges(confederationId),
                    confederationRepository.observePendingChange(chatRoomId, confederationId),
                ) { profile, changes, pending -> Triple(profile, changes, pending) },
                confederationRepository.observePosts(confederationId),
                confederationRepository.observeCharterSigned(confederationId),
            ) { profileAndChanges, posts, charterSigned -> Triple(profileAndChanges, posts, charterSigned) }.collect { (profileAndChanges, posts, charterSigned) ->
                val (profile, changes, pending) = profileAndChanges
                state.value = ConfederationUIState.Loaded(
                    localChatRoom = localChatRoom,
                    confederationId = confederationId,
                    name = membership.name,
                    threshold = membership.threshold,
                    groups = groups,
                    profile = profile,
                    changes = changes,
                    readsChanges = readsChanges,
                    problem = problem,
                    pendingSessionId = pending?.id,
                    formingProposalId = formingProposalId,
                    posts = posts,
                    charterSigned = charterSigned,
                    names = names,
                )
            }
        }
    }

    /**
     * Proposes, from this group, that the confederation sign its charter (docs/confederation-proposals.md):
     * the group's signing session's id to [onSuccess], since the group signs the proposal first.
     */
    fun proposeCharter(onSuccess: (sessionId: String) -> Unit, onFailure: () -> Unit) {
        val loaded = state.value as? ConfederationUIState.Loaded ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val session = runCatching { confederationRepository.proposeCharter(loaded.localChatRoom, activeUserPublicKey, confederationId) }.getOrNull()
            launch(Dispatchers.Main) { if (session != null) onSuccess(session.id) else onFailure() }
        }
    }

    companion object {

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            confederationId: HexKey,
            initialConfederationUIState: ConfederationUIState = ConfederationUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationViewModel(
                    activeUserPublicKey, chatRoomId, confederationId, initialConfederationUIState, chatRepository, confederationRepository,
                )
            }
        }
    }
}
