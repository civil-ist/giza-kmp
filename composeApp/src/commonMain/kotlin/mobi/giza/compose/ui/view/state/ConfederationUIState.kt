package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.nostr.GroupPost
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
        /** The posts it has signed that this device holds, newest first. */
        val posts: List<GroupPost> = emptyList(),
        /** Whether this person holds a seat, and so can propose what it signs (docs/confederation-room-removal.md, D9). */
        val holdsSeat: Boolean = false,
        /** Whether this device holds the charter it has signed. */
        val charterSigned: Boolean = false,
        /** This person's attempts at it signing something, running first, then the last few ended. */
        val attempts: List<Attempt> = emptyList(),
        /** How to name each group. */
        val names: Map<HexKey, String> = emptyMap(),
    ) : ConfederationUIState {
        val canEdit: Boolean get() = problem == null && pendingSessionId == null
    }

    /** One attempt at the confederation signing something: what, how far it is, and whether it waits on this person. */
    data class Attempt(val id: String, val event: Event?, val stage: ConfederationSigningStage, val awaitingYou: Boolean)

    /** A member group, with the admins who hold its roles where this device knows them. */
    data class Group(val publicKey: HexKey, val name: String, val roleHolders: List<String>)

    data object NotHeld : ConfederationUIState

    data class Error(val message: String) : ConfederationUIState

    data object Loading : ConfederationUIState
}
