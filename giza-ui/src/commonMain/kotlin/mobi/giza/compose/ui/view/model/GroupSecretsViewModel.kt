package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.ui.view.state.GroupSecretsUIState

/** A group's stored secrets, watched for as long as the screen lives (docs/group-stored-secrets.md, Phase 8). */
class GroupSecretsViewModel(
    val chatRoomId: String,
    initialUIState: GroupSecretsUIState,
    val chatRepository: ChatRepository,
    val frostSigningRepository: FrostSigningRepository,
    val storedSecretRepository: StoredSecretRepository,
) : ViewModel() {
    var uiState: GroupSecretsUIState by mutableStateOf(initialUIState)
        private set

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                uiState = GroupSecretsUIState.Error("Couldn't find the group")
                return@launch
            }
            val canStore = storedSecretRepository.canStore(chatRoomId)
            combine(
                storedSecretRepository.observeSecrets(chatRoomId),
                frostSigningRepository.observeSessionsForChatRoom(chatRoomId),
            ) { secrets, sessions ->
                val open = sessions
                    .filter { it.session.stage != FrostSigningStage.COMPLETE && it.session.stage != FrostSigningStage.FAILED }
                    .groupingBy { it.session.dkgSessionId }
                    .eachCount()
                secrets.map { GroupSecretsUIState.Row(it, open[it.id] ?: 0) }
            }.collect { rows ->
                uiState = GroupSecretsUIState.Loaded(localChatRoom, rows, canStore)
            }
        }
    }

    companion object {
        fun factory(
            chatRoomId: String,
            initialUIState: GroupSecretsUIState = GroupSecretsUIState.Loading,
            chatRepository: ChatRepository,
            frostSigningRepository: FrostSigningRepository,
            storedSecretRepository: StoredSecretRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                GroupSecretsViewModel(chatRoomId, initialUIState, chatRepository, frostSigningRepository, storedSecretRepository)
            }
        }
    }
}
