package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.model.GroupDmConversationSummary
import mobi.giza.compose.repository.model.GroupDmLine
import mobi.giza.compose.repository.model.GroupDmPending

sealed interface GroupDmListUIState {
    data object Loading : GroupDmListUIState
    data class Error(val message: String) : GroupDmListUIState
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val conversations: List<GroupDmConversationSummary>,
        val pending: GroupDmPending,
        val isAdmin: Boolean,
    ) : GroupDmListUIState
}

sealed interface GroupDmConversationUIState {
    data object Loading : GroupDmConversationUIState
    data class Error(val message: String) : GroupDmConversationUIState
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val participants: List<HexKey>,
        val names: List<String>,
        val lines: List<GroupDmLine>,
        val isAdmin: Boolean,
    ) : GroupDmConversationUIState
}
