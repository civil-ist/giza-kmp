package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.database.model.ConfederationSigningAttempt

/** One attempt by a confederation to sign an event (docs/confederation.md, Phase 15). */
sealed interface ConfederationSigningUIState {
    data class Loaded(
        val attempt: ConfederationSigningAttempt,
        val event: Event,
        /** Every role holder, with their answer for each group they hold a role in. */
        val answers: List<ConfederationSigningAnswer>,
        val roleCount: Int,
        val groupCount: Int,
        val isActing: Boolean = false,
    ) : ConfederationSigningUIState

    data object NotHeld : ConfederationSigningUIState

    data object Loading : ConfederationSigningUIState
}

/**
 * One role holder's answer, by group: a person seated in several groups answers for each of them,
 * and the answers can differ -- on a profile, each follows whether that group had endorsed it when
 * the signing began. Both lists empty while they have not said.
 */
data class ConfederationSigningAnswer(
    val name: String,
    val approvedFor: List<String> = emptyList(),
    val declinedFor: List<String> = emptyList(),
) {
    val hasSaid: Boolean get() = approvedFor.isNotEmpty() || declinedFor.isNotEmpty()
}
