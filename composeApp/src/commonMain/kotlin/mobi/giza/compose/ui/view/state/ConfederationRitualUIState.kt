package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.ConfederationCeremony

/** A confederation's key ceremony on this device (docs/confederation.md, Phase 11). */
sealed interface ConfederationRitualUIState {
    data class Loaded(
        val ceremony: ConfederationCeremony,
        val name: String,
        /** Each group, its threshold, and its admins by name. */
        val groups: List<GroupRoles>,
        val threshold: Int,
        /** Each step, in order, and who it is still waiting on. Empty for a step that is done. */
        val steps: List<Step>,
        val awaitingJoin: Boolean,
        val isActing: Boolean = false,
    ) : ConfederationRitualUIState

    data class GroupRoles(val name: String, val threshold: Int, val admins: List<String>)

    enum class StepKind { HOST_KEYS, CONTRIBUTIONS, AUTHORIZATIONS, SHARES_STORED }

    data class Step(val kind: StepKind, val waitingOn: List<String>)

    /**
     * No ceremony on this device yet, and its owner can join one: nothing is made here until they
     * do, so this is what a device sees that heard the others start without it.
     */
    data class Joinable(
        val name: String,
        val groups: List<GroupRoles>,
        val threshold: Int,
        val isActing: Boolean = false,
    ) : ConfederationRitualUIState

    data object NotHeld : ConfederationRitualUIState

    data object Loading : ConfederationRitualUIState
}
