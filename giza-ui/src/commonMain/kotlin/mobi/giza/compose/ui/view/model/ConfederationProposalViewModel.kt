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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationProposalUIState

/**
 * One confederation proposal from one of the groups it names, and the group's answer to it
 * (docs/confederation.md, Phase 7). Watched: the other groups' answers arrive from relays while
 * the screen is open, and so does this group's own once its quorum signs.
 */
class ConfederationProposalViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    val proposalId: HexKey,
    initialConfederationProposalUIState: ConfederationProposalUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag(TAG)

    private val state = MutableStateFlow(initialConfederationProposalUIState)
    val uiState: StateFlow<ConfederationProposalUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                state.value = ConfederationProposalUIState.Error("Couldn't find the group")
                return@launch
            }
            val canSign = GroupStatementCapability.roomIsOpen(localChatRoom) && chatRepository.canSign(chatRoomId)

            combine(
                confederationRepository.observeStatus(proposalId),
                confederationRepository.observePendingAnswer(chatRoomId, proposalId),
                confederationRepository.observeCeremony(proposalId),
            ) { status, pending, ceremony -> Triple(status, pending, ceremony) }.collect { (status, pending, ceremony) ->
                if (status == null) {
                    state.value = ConfederationProposalUIState.NotHeld
                    return@collect
                }
                val keys = status.proposal.groupPublicKeys
                val names = keys.associateWith { confederationRepository.nameOf(it, chatRoomId) }
                val acting = (state.value as? ConfederationProposalUIState.Loaded)?.isActing == true
                state.value = ConfederationProposalUIState.Loaded(
                    localChatRoom = localChatRoom,
                    status = status,
                    names = names,
                    pendingSessionId = pending?.id,
                    canSign = canSign,
                    isActing = acting,
                    outcome = if (status.state == ConfederationProposalState.ACCEPTED) {
                        runCatching { confederationRepository.outcome(proposalId) }.getOrNull()
                    } else {
                        null
                    },
                    holdsRole = status.adminLists.values.any { activeUserPublicKey in it.admins },
                    ceremony = ceremony,
                )
            }
        }
    }

    fun accept(onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeAcceptance(loaded.localChatRoom, activeUserPublicKey, proposalId)
    }

    fun reject(reason: String, onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeRejection(loaded.localChatRoom, activeUserPublicKey, proposalId, reason.trim())
    }

    /**
     * Joins the key ceremony, as every admin of every group is offered once every group has
     * accepted (docs/confederation-without-coordinator.md, D8).
     */
    fun joinCeremony(onSuccess: () -> Unit, onFailure: () -> Unit) {
        val loaded = state.value as? ConfederationProposalUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationProposalUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            val opened = runCatching { confederationRepository.joinCeremony(proposalId) }
                .onFailure { logger.e("Could not join the key ceremony for $proposalId", it) }
                .isSuccess
            state.update { (it as? ConfederationProposalUIState.Loaded)?.copy(isActing = false) ?: it }
            viewModelScope.launch(Dispatchers.Main) { if (opened) onSuccess() else onFailure() }
        }
    }

    fun withdraw(onSuccess: (String) -> Unit, onFailure: () -> Unit) = act(onSuccess, onFailure) { loaded ->
        confederationRepository.proposeWithdrawal(loaded.localChatRoom, activeUserPublicKey, proposalId)
    }

    private fun act(
        onSuccess: (String) -> Unit,
        onFailure: () -> Unit,
        propose: suspend (ConfederationProposalUIState.Loaded) -> FrostSigningSession,
    ) {
        val loaded = state.value as? ConfederationProposalUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationProposalUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            val session = runCatching { propose(loaded) }
                .onFailure { logger.e("Could not ask $chatRoomId to answer $proposalId", it) }
                .getOrNull()
            state.update { (it as? ConfederationProposalUIState.Loaded)?.copy(isActing = false) ?: it }
            viewModelScope.launch(Dispatchers.Main) {
                if (session != null) onSuccess(session.id) else onFailure()
            }
        }
    }

    companion object {
        private const val TAG = "ConfederationProposalViewModel"

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            proposalId: HexKey,
            initialConfederationProposalUIState: ConfederationProposalUIState = ConfederationProposalUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationProposalViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    proposalId = proposalId,
                    initialConfederationProposalUIState = initialConfederationProposalUIState,
                    chatRepository = chatRepository,
                    confederationRepository = confederationRepository,
                )
            }
        }
    }
}
