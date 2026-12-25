package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.confederation.ConfederationStatus

/** A group's confederation proposals, as this device holds them (docs/confederation.md, Phase 6). */
sealed interface ConfederationsUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /** Every proposal naming this group, its own included, newest first. */
        val proposals: List<Item> = emptyList(),
        /** Whether this member can propose one: an open keyed room, a share, and an admin (D4). */
        val canPropose: Boolean = false,
    ) : ConfederationsUIState

    /** One proposal, and how to name the group that made it. */
    data class Item(
        val status: ConfederationStatus,
        val proposerName: String,
        val formed: Boolean = false,
        /** The formed confederation's id, which its card opens. docs/confederation-profile.md, D1. */
        val confederationId: String? = null,
    )

    data class Error(val message: String) : ConfederationsUIState

    data object Loading : ConfederationsUIState
}
