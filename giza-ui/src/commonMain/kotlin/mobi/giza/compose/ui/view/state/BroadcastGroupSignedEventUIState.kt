package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.GroupRelayList

sealed interface BroadcastGroupSignedEventUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /** The event to send, as the group signed it. What goes on the wire is this, byte for byte. */
        val signedEvent: GroupSignedEvent,
        /**
         * The group's relay lists, which is what the relay picker is filled in
         * from: the General list's write relays when the group has agreed one, and
         * never a relay it has blocked. See
         * `BroadcastGroupSignedEventViewModel.defaultRelaysFor`.
         */
        val relayLists: List<GroupRelayList> = emptyList(),
    ): BroadcastGroupSignedEventUIState

    data class Error(
        val message: String
    ): BroadcastGroupSignedEventUIState

    data object Loading: BroadcastGroupSignedEventUIState
}
