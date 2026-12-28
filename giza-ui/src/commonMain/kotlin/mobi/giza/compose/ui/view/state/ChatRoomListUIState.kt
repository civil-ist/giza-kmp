package mobi.giza.compose.ui.view.state

sealed interface ChatRoomListUIState {
    data class Loaded(
        val chatRoomList: List<mobi.giza.compose.database.model.intermdiate.LocalChatRoom>,
        /** Rooms with unread lines, by room id. A room absent here has none. */
        val unread: Map<String, mobi.giza.compose.database.dao.RoomUnread> = emptyMap(),
        /** Resolved and placeholder profiles for pubkeys mentioned in room last-message previews. */
        val mentionedProfiles: Map<com.vitorpamplona.quartz.nip01Core.core.HexKey, mobi.giza.compose.database.model.Profile> = emptyMap(),
    ): ChatRoomListUIState {
        constructor(
            chatRoomList: List<mobi.giza.compose.database.model.intermdiate.LocalChatRoom>,
            unread: Map<String, mobi.giza.compose.database.dao.RoomUnread>,
        ) : this(chatRoomList = chatRoomList, unread = unread, mentionedProfiles = emptyMap())
    }

    data object Error: ChatRoomListUIState
    data object Loading: ChatRoomListUIState
}
