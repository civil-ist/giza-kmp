package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom

sealed interface ChatRoomMessagingUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /** The confederation key ceremony this room carries, if it is one's room. */
        val keyCeremony: KeyCeremonyLink? = null,
    ): ChatRoomMessagingUIState

    data class Error(
        val message: String
    ): ChatRoomMessagingUIState
    data object Loading: ChatRoomMessagingUIState
    data object InitiatingNewChat: ChatRoomMessagingUIState
}


/**
 * A confederation's key ceremony, from the room it runs in: the way to it from there, since the room
 * is made by the first message to arrive, before its owner has joined (docs/confederation.md, Phase 11).
 */
data class KeyCeremonyLink(
    val proposalId: HexKey,
    /** Whether this device's owner has joined the latest attempt. */
    val joined: Boolean,
    /**
     * The confederation the ceremony made, once it has: the room has nothing more to do, and the way
     * from it is to the confederation (docs/confederation-profile.md, D10).
     */
    val formed: FormedConfederation? = null,
)

/** A formed confederation, and the member group this device opens it from. */
data class FormedConfederation(val confederationId: HexKey, val name: String, val homeGroupId: String?)
