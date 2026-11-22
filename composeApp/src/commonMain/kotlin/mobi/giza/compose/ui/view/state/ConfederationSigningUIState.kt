package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.database.model.ConfederationSigningAttempt

/** One attempt by a confederation to sign an event (docs/confederation.md, Phase 15). */
sealed interface ConfederationSigningUIState {
    data class Loaded(
        val attempt: ConfederationSigningAttempt,
        val event: Event,
        /** Every role holder by name, with their answer: true, false, or null while they have not said. */
        val answers: List<Pair<String, Boolean?>>,
        val roleCount: Int,
        val groupCount: Int,
        val isActing: Boolean = false,
    ) : ConfederationSigningUIState

    data object NotHeld : ConfederationSigningUIState

    data object Loading : ConfederationSigningUIState
}
