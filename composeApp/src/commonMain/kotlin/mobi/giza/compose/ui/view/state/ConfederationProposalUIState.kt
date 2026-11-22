package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.ConfederationManager
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.nostr.confederation.ConfederationStatus

/** One proposal, seen from one of the groups it names (docs/confederation.md, Phase 7). */
sealed interface ConfederationProposalUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val status: ConfederationStatus,
        /** How to name each group on it. */
        val names: Map<HexKey, String> = emptyMap(),
        /** A signing session this group has open over an answer, if any: one at a time. */
        val pendingSessionId: String? = null,
        /** Whether this device can put an answer to the group: an open room and a share. */
        val canSign: Boolean = false,
        val isActing: Boolean = false,
        /** Once every group has accepted, on every device: what it can say about forming it. */
        val outcome: ConfederationManager.Outcome? = null,
        /** Whether this device's owner is an admin of one of the groups, and so holds a role (D8). */
        val holdsRole: Boolean = false,
        /** The key ceremony this device holds for the proposal, once one is open. */
        val ceremony: ConfederationCeremony? = null,
    ) : ConfederationProposalUIState {
        private val roomId get() = localChatRoom.chatRoom.id

        private val open get() = status.state == mobi.giza.compose.nostr.confederation.ConfederationProposalState.OPEN

        /** This group is invited, has not answered, and nothing is waiting to be signed. */
        val canAnswer: Boolean
            get() = canSign && open && pendingSessionId == null && status.proposal.lists(roomId) &&
                status.proposal.proposingGroup != roomId && !status.hasAnswered(roomId)

        /** This group made it, and it is still open. */
        val canWithdraw: Boolean
            get() = canSign && open && pendingSessionId == null && status.proposal.proposingGroup == roomId
    }

    data object NotHeld : ConfederationProposalUIState

    data class Error(val message: String) : ConfederationProposalUIState

    data object Loading : ConfederationProposalUIState
}
