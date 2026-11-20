package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.Profile

sealed interface SelectChatRoomTypeUIState {
    data class Loaded(
        /** The picked members, for naming them back to the user. */
        val members: List<Profile>
    ): SelectChatRoomTypeUIState

    data class Error(
        val message: String
    ): SelectChatRoomTypeUIState

    /**
     * Fewer people than a group can be made with. The member picker does not let
     * one through, so reaching this is a route somebody built by hand.
     */
    data object TooFewPeople: SelectChatRoomTypeUIState

    data object Loading: SelectChatRoomTypeUIState
}
