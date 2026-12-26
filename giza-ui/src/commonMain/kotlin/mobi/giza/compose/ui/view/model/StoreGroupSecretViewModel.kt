package mobi.giza.compose.ui.view.model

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.identity.CredentialParser
import mobi.giza.compose.identity.SignInCredential
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.ui.view.state.StoreGroupSecretUIState

/**
 * The composer that stores a secret with the group (docs/group-stored-secrets.md, Phase 8).
 *
 * The secret lives in the screen's text field and is handed to the repository once, on Store;
 * nothing here keeps a copy.
 */
class StoreGroupSecretViewModel(
    val chatRoomId: String,
    initialUIState: StoreGroupSecretUIState,
    val chatRepository: ChatRepository,
    val nostrRepository: NostrRepository,
    val storedSecretRepository: StoredSecretRepository,
) : ViewModel() {
    var uiState: StoreGroupSecretUIState by mutableStateOf(initialUIState)
        private set

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    private val logger = Logger.withTag("StoreGroupSecretViewModel")

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            uiState = if (localChatRoom == null) {
                StoreGroupSecretUIState.Error("Couldn't find the group")
            } else {
                val holders = storedSecretRepository.holdersNow(chatRoomId)
                StoreGroupSecretUIState.Loaded(
                    localChatRoom = localChatRoom,
                    holderNames = holders?.first?.map { holder ->
                        runCatching { nostrRepository.getProfileWithPublicKey(holder.member) }.getOrNull()?.humanReadableNameOrPubkey()
                            ?: holder.member.shortened()
                    },
                    threshold = holders?.second ?: 0,
                )
            }
        }
    }

    /** The npub an nsec as typed opens, for the preview, or null while it isn't one. */
    fun npubOf(secret: String): String? =
        ((CredentialParser.parse(secret) as? CredentialParser.Result.Recognised)?.credential as? SignInCredential.NostrSecret)?.nostrPublicKey

    fun store(type: StoredSecretType, label: String, secret: String, onSuccess: (String) -> Unit, onFailure: (String) -> Unit) {
        val loaded = uiState as? StoreGroupSecretUIState.Loaded ?: return
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val result = storedSecretRepository.store(loaded.localChatRoom, type, label, secret)
            result.exceptionOrNull()?.let { logger.w("Couldn't store a secret in $chatRoomId: ${it.message}") }
            viewModelScope.launch(Dispatchers.Main) {
                result.fold(
                    onSuccess = { onSuccess(it.id) },
                    onFailure = { onFailure(it.message ?: "") },
                )
            }
            isActionPending.value = false
        }
    }

    companion object {
        fun factory(
            chatRoomId: String,
            initialUIState: StoreGroupSecretUIState = StoreGroupSecretUIState.Loading,
            chatRepository: ChatRepository,
            nostrRepository: NostrRepository,
            storedSecretRepository: StoredSecretRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                StoreGroupSecretViewModel(chatRoomId, initialUIState, chatRepository, nostrRepository, storedSecretRepository)
            }
        }
    }
}
