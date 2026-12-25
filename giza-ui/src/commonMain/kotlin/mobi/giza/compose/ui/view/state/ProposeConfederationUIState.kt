package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom

/** The form for proposing a confederation (docs/confederation.md, Phase 6). */
sealed interface ProposeConfederationUIState {
    data class Loaded(
        val localChatRoom: LocalChatRoom,
        /** This group, looked up the way every other is: only a group with a public profile takes part (D2). */
        val ownGroup: GroupLookup,
        /** The other groups invited, in the order they were added. */
        val invitees: List<GroupLookup> = emptyList(),
        /** How many groups must take part for the confederation to sign. */
        val threshold: Int = 2,
        val expiryDays: Int = 7,
        /** What this group's acceptance would disclose, or null if it could not take part as it stands. */
        val adminCount: Int? = null,
        val groupThreshold: Int? = null,
        /** Whether this member may coordinate: one of the group's current admins (D4). */
        val isAdmin: Boolean = false,
        /** Whether this device holds a share of an open room's key. */
        val canSign: Boolean = false,
        /** Whether this device holds the inbox key this group has announced: its statements are sent from it (D5). */
        val hasInbox: Boolean = false,
        val isProposing: Boolean = false,
    ) : ProposeConfederationUIState {
        /** Every group on the proposal, this one first. */
        val groupCount: Int get() = invitees.size + 1

        val canTakePart: Boolean get() = adminCount != null

        val everyGroupFound: Boolean
            get() = ownGroup.lookup is Lookup.Found && invitees.all { it.lookup is Lookup.Found }

        fun canPropose(name: String): Boolean =
            canSign && isAdmin && canTakePart && hasInbox && !isProposing && name.isNotBlank() &&
                invitees.isNotEmpty() && everyGroupFound && threshold in 2..groupCount
    }

    /** A group on the proposal, and what the relays said about its profile. */
    data class GroupLookup(val publicKey: HexKey, val lookup: Lookup)

    sealed interface Lookup {
        data object Looking : Lookup
        data class Found(val name: String?, val picture: String?) : Lookup
        /** A public profile, but no inbox announced: nothing could be sent to it (docs/confederation-without-coordinator.md, D5). */
        data class NoInbox(val name: String?, val picture: String?) : Lookup
        data object NotFound : Lookup
    }

    data class Error(val message: String) : ProposeConfederationUIState

    data object Loading : ProposeConfederationUIState
}
