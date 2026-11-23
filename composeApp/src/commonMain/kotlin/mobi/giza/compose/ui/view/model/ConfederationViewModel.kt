package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.database.model.ConfederationSigningAttempt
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
 * profile, its groups, and the changes to its profile. Watched, since a change, an answer and a newly
 * signed profile all arrive while the screen is open.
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
            val problem = confederationRepository.profileChangeProblem(chatRoomId, activeUserPublicKey, confederationId)
            val formingProposalId = confederationRepository.formingProposalOf(confederationId)
            val holdsSeat = confederationRepository.holdsSeat(confederationId, activeUserPublicKey)

            combine(
                combine(
                    confederationRepository.observeProfile(confederationId),
                    confederationRepository.observeProfileChanges(confederationId),
                    confederationRepository.observePendingProfileChange(chatRoomId, confederationId),
                ) { profile, changes, pending -> Triple(profile, changes, pending) },
                confederationRepository.observePosts(confederationId),
                confederationRepository.observeCharterSigned(confederationId),
                confederationRepository.observeSigningAttempts(confederationId, activeUserPublicKey),
            ) { profileAndChanges, posts, charterSigned, attempts -> Quad(profileAndChanges, posts, charterSigned, attempts) }.collect { (profileAndChanges, posts, charterSigned, attempts) ->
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
                    holdsSeat = holdsSeat,
                    charterSigned = charterSigned,
                    attempts = attemptsToShow(attempts),
                    names = names,
                )
            }
        }
    }

    /** Proposes that the confederation sign its charter; the attempt's id to [onSuccess]. */
    fun proposeCharter(onSuccess: (attemptId: String) -> Unit, onFailure: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val attemptId = runCatching { confederationRepository.proposeCharter(confederationId) }.getOrNull()
            launch(Dispatchers.Main) { if (attemptId != null) onSuccess(attemptId) else onFailure() }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        /** How many ended attempts the screen keeps under the running ones. */
        const val ENDED_SHOWN = 5

        /** Running first, the ones waiting on this person before the rest; then the newest few that ended. */
        internal fun attemptsToShow(attempts: List<ConfederationSigningAttempt>): List<ConfederationUIState.Attempt> {
            val items = attempts.map { attempt ->
                ConfederationUIState.Attempt(
                    id = attempt.id,
                    event = Event.fromJsonOrNull(attempt.eventJson),
                    stage = attempt.stage,
                    awaitingYou = ConfederationSigningManager.isAwaitingApproval(attempt),
                ) to attempt
            }
            val running = items.filter { it.second.isRunning }.sortedWith(compareBy({ !it.first.awaitingYou }, { -it.second.createdAt.epochSeconds }))
            val ended = items.filter { !it.second.isRunning }.sortedByDescending { it.second.updatedAt }.take(ENDED_SHOWN)
            return (running + ended).map { it.first }
        }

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
