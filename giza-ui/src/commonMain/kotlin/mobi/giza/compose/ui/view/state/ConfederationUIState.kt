package mobi.giza.compose.ui.view.state

import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.GroupPost
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus
import mobi.giza.compose.repository.ChangeProblem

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
        /**
         * The proposals for it to sign something -- a profile, a post, its charter -- this device holds,
         * newest first: an admin's device holds them, nobody else's (docs/confederation-proposals.md).
         */
        val changes: List<ConfederationChangeStatus> = emptyList(),
        /** Whether this member reads the groups' statements: one of the group's admins. */
        val readsChanges: Boolean = false,
        /** Why this member cannot put a proposal to this group, or null when they can. */
        val problem: ChangeProblem? = null,
        /** A proposal this group is being asked to make, not yet signed: one at a time. */
        val pendingSessionId: String? = null,
        /** The proposal the confederation was formed from, where this device holds it. */
        val formingProposalId: HexKey? = null,
        /** The posts it has signed that this device holds, newest first. */
        val posts: List<GroupPost> = emptyList(),
        /** Whether this device holds the charter it has signed. */
        val charterSigned: Boolean = false,
        /** How to name each group. */
        val names: Map<HexKey, String> = emptyMap(),
    ) : ConfederationUIState {
        /** Whether this member can put a proposal to the group now: nothing stands in the way, and none is being signed. */
        val canEdit: Boolean get() = problem == null && pendingSessionId == null

        /** A charter proposal still open or being signed: a second would only cross it. */
        val charterProposed: Boolean
            get() = changes.any {
                it.change.kind == ConfederationKinds.CHARTER &&
                    (it.state == ConfederationChangeState.OPEN || it.state == ConfederationChangeState.ENDORSED)
            }
    }

    /** A member group, with the admins who hold its roles where this device knows them. */
    data class Group(val publicKey: HexKey, val name: String, val roleHolders: List<String>)

    data object NotHeld : ConfederationUIState

    data class Error(val message: String) : ConfederationUIState

    data object Loading : ConfederationUIState
}
