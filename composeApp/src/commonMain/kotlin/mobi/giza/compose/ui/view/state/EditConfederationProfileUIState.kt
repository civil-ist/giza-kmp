package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.repository.ProfileChangeProblem

/** The form for a change to a confederation's profile (docs/confederation-profile.md, D2). */
sealed interface EditConfederationProfileUIState {
    data class Loaded(
        val confederationId: HexKey,
        val name: String,
        val threshold: Int,
        val groupCount: Int,
        /** The profile the change edits: the newest this device holds. */
        val profile: GroupNostrProfile?,
        /** The member groups this member can propose from, the one it was opened from first. */
        val proposingGroups: List<HexKey>,
        val names: Map<HexKey, String>,
        /** Why the group it was opened from cannot propose, when no group can. */
        val problem: ProfileChangeProblem?,
        val selectedGroup: HexKey?,
        val isActing: Boolean = false,
    ) : EditConfederationProfileUIState

    data object NotHeld : EditConfederationProfileUIState

    data object Loading : EditConfederationProfileUIState
}
