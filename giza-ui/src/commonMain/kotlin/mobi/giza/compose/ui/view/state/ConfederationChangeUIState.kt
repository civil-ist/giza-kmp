package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus

/** One change to a confederation's profile, seen from one of its groups (docs/confederation-profile.md, D3). */
sealed interface ConfederationChangeUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val status: ConfederationChangeStatus,
        val confederationName: String,
        /** Each field that would change, as (field, before, after). */
        val differences: List<Field>,
        val names: Map<HexKey, String> = emptyMap(),
        /** Whether this member can put an answer to the group: an admin with a share and the group's inbox key. */
        val canAnswer: Boolean = false,
        /** An answer this group is being asked to sign, not yet signed: one at a time. */
        val pendingSessionId: String? = null,
        val isActing: Boolean = false,
    ) : ConfederationChangeUIState {
        private val roomId get() = localChatRoom.chatRoom.id
        private val live get() = status.state == ConfederationChangeState.OPEN || status.state == ConfederationChangeState.ENDORSED

        /** Another group's change this group has not answered, still open. */
        val canEndorseOrObject: Boolean
            get() = canAnswer && pendingSessionId == null && live && status.change.names(roomId) &&
                status.change.proposingGroup != roomId && !status.hasAnswered(roomId)

        /** This group's own change, not yet published or closed. */
        val canWithdraw: Boolean
            get() = canAnswer && pendingSessionId == null && live && status.change.names(roomId) && status.change.proposingGroup == roomId
    }

    enum class FieldName { NAME, ABOUT, PICTURE, WEBSITE, NIP05 }

    data class Field(val name: FieldName, val before: String?, val after: String?)

    data object NotHeld : ConfederationChangeUIState

    data class Error(val message: String) : ConfederationChangeUIState

    data object Loading : ConfederationChangeUIState
}
