package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationSigningAnswer
import mobi.giza.compose.ui.view.state.ConfederationSigningUIState

/** One attempt by a confederation to sign an event, watched as answers arrive (docs/confederation.md, Phase 15). */
class ConfederationSigningViewModel(
    val attemptId: String,
    initialConfederationSigningUIState: ConfederationSigningUIState,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag("ConfederationSigningViewModel")
    private val state = MutableStateFlow(initialConfederationSigningUIState)
    val uiState: StateFlow<ConfederationSigningUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                confederationRepository.observeSigningAttempt(attemptId),
                confederationRepository.observeSigningMessages(attemptId),
            ) { attempt, messages -> attempt to messages }.collect { (attempt, messages) ->
                if (attempt == null) {
                    state.value = ConfederationSigningUIState.NotHeld
                    return@collect
                }
                val plan = confederationRepository.confederationPlan(attempt.confederationId)
                val event = Event.fromJsonOrNull(attempt.signedEventJson ?: attempt.eventJson) ?: return@collect
                // Per group, not per person: somebody seated in several groups can say yes for one and
                // no for another, and is neither simply approving nor simply declining.
                val said = messages.filter { it.kind == ConfederationSigningEvents.AVAILABILITY }.mapNotNull { message ->
                    ConfederationRitualEvents.decodeByGroup(message.payload)?.let { message.senderPublicKey to it }
                }.toMap()
                val groupNames = plan?.groups.orEmpty().associateWith { confederationRepository.nameOf(it) }
                val answers = plan?.people.orEmpty().map { person ->
                    val byGroup = said[person].orEmpty()
                    val inRosterOrder = plan?.groups.orEmpty().filter { it in byGroup }
                    ConfederationSigningAnswer(
                        name = confederationRepository.nameOf(person),
                        approvedFor = inRosterOrder.filter { byGroup[it] == ConfederationSigningEvents.YES }.map(groupNames::getValue),
                        declinedFor = inRosterOrder.filter { byGroup[it] != ConfederationSigningEvents.YES }.map(groupNames::getValue),
                    )
                }
                val acting = (state.value as? ConfederationSigningUIState.Loaded)?.isActing == true
                state.value = ConfederationSigningUIState.Loaded(
                    attempt = attempt,
                    event = event,
                    answers = answers,
                    roleCount = plan?.seats?.size ?: 0,
                    groupCount = plan?.groups?.size ?: 0,
                    isActing = acting,
                )
            }
        }
    }

    fun approve() = act { confederationRepository.approveSigning(attemptId) }

    fun decline() = act { confederationRepository.declineSigning(attemptId) }

    private fun act(action: suspend () -> Unit) {
        val loaded = state.value as? ConfederationSigningUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationSigningUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { action() }.onFailure { logger.e("Signing action failed", it) }
            state.update { (it as? ConfederationSigningUIState.Loaded)?.copy(isActing = false) ?: it }
        }
    }

    companion object {
        fun factory(
            attemptId: String,
            initialConfederationSigningUIState: ConfederationSigningUIState = ConfederationSigningUIState.Loading,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer { ConfederationSigningViewModel(attemptId, initialConfederationSigningUIState, confederationRepository) }
        }
    }
}
