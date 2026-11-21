package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.ui.view.state.ConfederationRitualUIState
import mobi.giza.compose.ui.view.state.ConfederationRitualUIState.Step
import mobi.giza.compose.ui.view.state.ConfederationRitualUIState.StepKind

/**
 * A confederation's key ceremony, watched as its messages arrive (docs/confederation.md,
 * Phase 11): who is in it, and for each step whom it is still waiting on, named rather than
 * counted, because "17 of 21" does not say whose door to knock on.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ConfederationRitualViewModel(
    val activeUserPublicKey: HexKey,
    val proposalId: HexKey,
    initialConfederationRitualUIState: ConfederationRitualUIState,
    val confederationRepository: ConfederationRepository,
) : ViewModel() {
    private val logger = Logger.withTag("ConfederationRitualViewModel")

    private val state = MutableStateFlow(initialConfederationRitualUIState)
    val uiState: StateFlow<ConfederationRitualUIState> = state.asStateFlow()

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            confederationRepository.observeCeremony(proposalId)
                .flatMapLatest { ceremony ->
                    if (ceremony == null) flowOf(null to emptyList())
                    else confederationRepository.observeCeremonyMessages(ceremony.id).combine(flowOf(ceremony)) { m, c -> c to m }
                }
                .collectLatest { (ceremony, messages) ->
                    if (ceremony == null) {
                        state.value = ConfederationRitualUIState.NotHeld
                        return@collectLatest
                    }
                    val plan = confederationRepository.ceremonyPlan(ceremony) ?: run {
                        state.value = ConfederationRitualUIState.NotHeld
                        return@collectLatest
                    }
                    val names = (plan.people + plan.groups).associateWith { confederationRepository.nameOf(it) }
                    val sent = { kind: Int -> messages.filter { it.kind == kind }.map { it.senderPublicKey }.toSet() }
                    val waiting = { kind: Int -> plan.people.filterNot { it in sent(kind) }.map { names.getValue(it) } }
                    val combined = messages.any { it.kind == ConfederationRitualEvents.BROADCAST }
                    val acting = (state.value as? ConfederationRitualUIState.Loaded)?.isActing == true
                    state.value = ConfederationRitualUIState.Loaded(
                        ceremony = ceremony,
                        name = plan.proposal.name,
                        groups = plan.groups.map { group ->
                            val list = plan.adminLists.getValue(group)
                            ConfederationRitualUIState.GroupRoles(names.getValue(group), list.threshold, list.admins.map { names[it] ?: it.take(8) })
                        },
                        threshold = plan.proposal.threshold,
                        steps = listOf(
                            Step(StepKind.HOST_KEYS, waiting(ConfederationRitualEvents.HOST_KEYS)),
                            Step(StepKind.CONTRIBUTIONS, waiting(ConfederationRitualEvents.DEALINGS)),
                            Step(StepKind.COMBINED, if (combined) emptyList() else listOf(names[ceremony.coordinatorPublicKey] ?: ceremony.coordinatorPublicKey.take(8))),
                            Step(StepKind.AUTHORIZATIONS, waiting(ConfederationRitualEvents.AUTHORIZATIONS)),
                            Step(StepKind.SHARES_STORED, waiting(ConfederationRitualEvents.ACKNOWLEDGMENTS)),
                        ),
                        awaitingJoin = ceremony.isRunning && ceremony.approvedAt == null,
                        isActing = acting,
                    )
                }
        }
    }

    fun join() = act { confederationRepository.joinCeremony(it) }

    fun abandon() = act { confederationRepository.abandonCeremony(it) }

    private fun act(action: suspend (String) -> Unit) {
        val loaded = state.value as? ConfederationRitualUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationRitualUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { action(loaded.ceremony.id) }.onFailure { logger.e("Ceremony action failed", it) }
            state.update { (it as? ConfederationRitualUIState.Loaded)?.copy(isActing = false) ?: it }
        }
    }

    companion object {
        fun factory(
            activeUserPublicKey: HexKey,
            proposalId: HexKey,
            initialConfederationRitualUIState: ConfederationRitualUIState = ConfederationRitualUIState.Loading,
            confederationRepository: ConfederationRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ConfederationRitualViewModel(activeUserPublicKey, proposalId, initialConfederationRitualUIState, confederationRepository)
            }
        }
    }
}
