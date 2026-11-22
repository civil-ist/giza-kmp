package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationsUIState

/**
 * Every confederation proposal naming a group, watched rather than read once: an answer
 * arrives from a relay while the screen is open, and the screen is where a member waits for it
 * (docs/confederation.md, Phase 6).
 */
class ConfederationsViewModel(
    val activeUserPublicKey: HexKey,
    val chatRoomId: String,
    initialConfederationsUIState: ConfederationsUIState,
    val chatRepository: ChatRepository,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {

    var confederationsUIState: ConfederationsUIState by mutableStateOf(initialConfederationsUIState)
        private set

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                confederationsUIState = ConfederationsUIState.Error("Couldn't find the group")
                return@launch
            }

            val canPropose = GroupStatementCapability.roomIsOpen(localChatRoom) &&
                chatRepository.canSign(chatRoomId) &&
                confederationRepository.isAdmin(chatRoomId, activeUserPublicKey)

            combine(
                confederationRepository.observeStatusesNaming(chatRoomId),
                confederationRepository.observeConfederationsOf(chatRoomId),
            ) { statuses, formed -> statuses to formed.associate { it.proposalId to it.id } }.collect { (statuses, formed) ->
                confederationsUIState = ConfederationsUIState.Loaded(
                    localChatRoom = localChatRoom,
                    proposals = statuses.map { status ->
                        ConfederationsUIState.Item(
                            status = status,
                            proposerName = confederationRepository.nameOf(status.proposal.proposingGroup, chatRoomId),
                            formed = status.proposal.id in formed,
                            confederationId = formed[status.proposal.id],
                        )
                    },
                    canPropose = canPropose,
                )
            }
        }
    }

    companion object {
        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            initialConfederationsUIState: ConfederationsUIState = ConfederationsUIState.Loading,
            chatRepository: ChatRepository,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationsViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    initialConfederationsUIState = initialConfederationsUIState,
                    chatRepository = chatRepository,
                    confederationRepository = confederationRepository,
                )
            }
        }
    }
}
