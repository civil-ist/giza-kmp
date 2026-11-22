package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus
import mobi.giza.compose.repository.ProfileChangeProblem

/** A formed confederation, seen from one of its member groups (docs/confederation-profile.md, D1). */
sealed interface ConfederationUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        val confederationId: HexKey,
        val name: String,
        /** How many of [groups] must act for it to sign. */
        val threshold: Int,
        val groups: List<Group>,
        /** The newest profile the confederation has signed that this device holds. */
        val profile: GroupNostrProfile? = null,
        /** The changes to its profile this device holds, newest first: an admin's device holds them, nobody else's. */
        val changes: List<ConfederationProfileChangeStatus> = emptyList(),
        /** Whether this member reads the groups' statements: one of the group's admins. */
        val readsChanges: Boolean = false,
        /** Why this member cannot propose a change from this group, or null when they can. */
        val problem: ProfileChangeProblem? = null,
        /** A change this group is being asked to propose, not yet signed. */
        val pendingSessionId: String? = null,
        /** The proposal the confederation was formed from, where this device holds it. */
        val formingProposalId: HexKey? = null,
        /** Whether this device holds the confederation's own room. */
        val holdsRoom: Boolean = false,
        /** How to name each group. */
        val names: Map<HexKey, String> = emptyMap(),
    ) : ConfederationUIState {
        val canEdit: Boolean get() = problem == null && pendingSessionId == null
    }

    /** A member group, with the admins who hold its roles where this device knows them. */
    data class Group(val publicKey: HexKey, val name: String, val roleHolders: List<String>)

    data object NotHeld : ConfederationUIState

    data class Error(val message: String) : ConfederationUIState

    data object Loading : ConfederationUIState
}
