package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.ui.view.state.GroupRelaysUIState

/**
 * The group's relay lists, read once for the screen that shows them. One read
 * rather than a watch, for the reason `GroupNostrProfileViewModel` gives.
 */
class GroupRelaysViewModel(
    val chatRoomId: String,
    initialGroupRelaysUIState: GroupRelaysUIState,
    val chatRepository: ChatRepository,
): ViewModel() {

    var groupRelaysUIState: GroupRelaysUIState by mutableStateOf(initialGroupRelaysUIState)
        private set

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            groupRelaysUIState = load()
        }
    }

    /**
     * The screen's state, read once. A failed read of the lists is an error rather
     * than four lists the group never agreed, which would say something untrue.
     */
    internal suspend fun load(): GroupRelaysUIState {
        val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            ?: return GroupRelaysUIState.Error("Couldn't find the group")
        val groupRelayLists = try {
            chatRepository.groupRelayLists(chatRoomId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return GroupRelaysUIState.Error("Couldn't read the group's relay lists")
        }

        return GroupRelaysUIState.Loaded(
            localChatRoom = localChatRoom,
            groupRelayLists = groupRelayLists,
            // Giza's gate (docs/group-nostr-profile-and-posts.md, D4): a
            // Marmot room this member has not left, not disbanded, where
            // this device holds a share.
            canSign = GroupStatementCapability.roomIsOpen(localChatRoom) &&
                chatRepository.canSign(chatRoomId),
        )
    }

    companion object {
        fun factory(
            chatRoomId: String,
            initialGroupRelaysUIState: GroupRelaysUIState = GroupRelaysUIState.Loading,
            chatRepository: ChatRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                GroupRelaysViewModel(
                    chatRoomId = chatRoomId,
                    initialGroupRelaysUIState = initialGroupRelaysUIState,
                    chatRepository = chatRepository,
                )
            }
        }
    }
}
