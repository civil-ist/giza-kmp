package mobi.giza.compose.ui.view.state

sealed interface ChatRoomListUIState {
    data class Loaded(
        val chatRoomList: List<mobi.giza.compose.database.model.intermdiate.LocalChatRoom>,
        /** Rooms with unread lines, by room id. A room absent here has none. */
        val unread: Map<String, mobi.giza.compose.database.dao.RoomUnread> = emptyMap(),
    ): ChatRoomListUIState {
        /** Resolved and placeholder profiles for pubkeys mentioned in room last-message previews. */
        var mentionedProfiles: Map<com.vitorpamplona.quartz.nip01Core.core.HexKey, mobi.giza.compose.database.model.Profile> = emptyMap()
            private set

        constructor(
            chatRoomList: List<mobi.giza.compose.database.model.intermdiate.LocalChatRoom>,
            unread: Map<String, mobi.giza.compose.database.dao.RoomUnread>,
            mentionedProfiles: Map<com.vitorpamplona.quartz.nip01Core.core.HexKey, mobi.giza.compose.database.model.Profile>,
        ) : this(chatRoomList = chatRoomList, unread = unread) {
            this.mentionedProfiles = mentionedProfiles
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Loaded) return false
            return chatRoomList == other.chatRoomList &&
                unread == other.unread &&
                mentionedProfiles == other.mentionedProfiles
        }

        override fun hashCode(): Int {
            var result = chatRoomList.hashCode()
            result = 31 * result + unread.hashCode()
            result = 31 * result + mentionedProfiles.hashCode()
            return result
        }

        override fun toString(): String =
            "Loaded(chatRoomList=$chatRoomList, unread=$unread, mentionedProfiles=$mentionedProfiles)"
    }

    data object Error: ChatRoomListUIState
    data object Loading: ChatRoomListUIState
}
