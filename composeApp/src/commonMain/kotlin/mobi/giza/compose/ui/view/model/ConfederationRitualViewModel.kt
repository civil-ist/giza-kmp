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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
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
                    if (ceremony == null) flowOf(Triple<ConfederationCeremony?, List<ConfederationCeremonyMessage>, List<Pair<HexKey, Int>>>(null, emptyList(), emptyList()))
                    else confederationRepository.observeCeremonyMessages(ceremony.id)
                        .combine(confederationRepository.observeWaitingToCross(proposalId)) { m, w -> Triple(ceremony, m, w) }
                        .map { (c, m, w) -> Triple<ConfederationCeremony?, List<ConfederationCeremonyMessage>, List<Pair<HexKey, Int>>>(c, m, w) }
                }
                .collectLatest { (ceremony, messages, toCross) ->
                    if (ceremony == null) {
                        // Nothing is made on a device until its owner joins, so a device that heard
                        // the others start holds no ceremony: offer the join here, where they look.
                        val joinable = runCatching { confederationRepository.joinablePlan(proposalId) }
                            .onFailure { logger.e("Could not check whether $proposalId can be joined", it) }
                            .getOrNull()
                        state.value = if (joinable == null) {
                            ConfederationRitualUIState.NotHeld
                        } else {
                            val names = namesOf(joinable)
                            ConfederationRitualUIState.Joinable(
                                name = joinable.proposal.name,
                                groups = rolesOf(joinable, names),
                                threshold = joinable.proposal.threshold,
                            )
                        }
                        return@collectLatest
                    }
                    val plan = confederationRepository.ceremonyPlan(ceremony) ?: run {
                        state.value = ConfederationRitualUIState.NotHeld
                        return@collectLatest
                    }
                    val names = namesOf(plan)
                    val sent = { kind: Int -> messages.filter { it.kind == kind }.map { it.senderPublicKey }.toSet() }
                    val waiting = { kind: Int -> plan.people.filterNot { it in sent(kind) }.map { names.getValue(it) } }
                    val crossing = { kind: Int -> toCross.filter { it.second == kind }.map { it.first }.distinct().map { names[it] ?: it.take(8) } }
                    val acting = (state.value as? ConfederationRitualUIState.Loaded)?.isActing == true
                    state.value = ConfederationRitualUIState.Loaded(
                        ceremony = ceremony,
                        name = plan.proposal.name,
                        groups = rolesOf(plan, names),
                        threshold = plan.proposal.threshold,
                        steps = listOf(
                            Step(StepKind.HOST_KEYS, waiting(ConfederationRitualEvents.HOST_KEYS), crossing(ConfederationRitualEvents.HOST_KEYS)),
                            Step(StepKind.CONTRIBUTIONS, waiting(ConfederationRitualEvents.DEALINGS), crossing(ConfederationRitualEvents.DEALINGS)),
                            Step(StepKind.AUTHORIZATIONS, waiting(ConfederationRitualEvents.AUTHORIZATIONS), crossing(ConfederationRitualEvents.AUTHORIZATIONS)),
                            Step(StepKind.SHARES_STORED, waiting(ConfederationRitualEvents.ACKNOWLEDGMENTS), crossing(ConfederationRitualEvents.ACKNOWLEDGMENTS)),
                        ),
                        awaitingJoin = ceremony.isRunning && ceremony.approvedAt == null,
                        isActing = acting,
                    )
                }
        }
    }

    private suspend fun namesOf(plan: ConfederationRosterBuilder.Plan): Map<HexKey, String> =
        (plan.people + plan.groups).associateWith { confederationRepository.nameOf(it) }

    private fun rolesOf(plan: ConfederationRosterBuilder.Plan, names: Map<HexKey, String>) = plan.groups.map { group ->
        val list = plan.adminLists.getValue(group)
        ConfederationRitualUIState.GroupRoles(names.getValue(group), list.threshold, list.admins.map { names[it] ?: it.take(8) })
    }

    /** Joins this attempt, or after a failed one joins the next: Try again (docs/confederation-without-coordinator.md, D10). */
    fun join() = act { confederationRepository.joinCeremony(it.proposalId) }

    /**
     * Joins from a device that holds no ceremony yet. The ceremony it makes arrives through
     * [initiate]'s flow and replaces this state, so only a failure is reported back.
     */
    fun joinFirst(onFailure: () -> Unit) {
        val joinable = state.value as? ConfederationRitualUIState.Joinable ?: return
        if (joinable.isActing) return
        state.update { (it as? ConfederationRitualUIState.Joinable)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            val joined = runCatching { confederationRepository.joinCeremony(proposalId) }
                .onFailure { logger.e("Could not join the key ceremony for $proposalId", it) }
                .isSuccess
            state.update { (it as? ConfederationRitualUIState.Joinable)?.copy(isActing = false) ?: it }
            if (!joined) viewModelScope.launch(Dispatchers.Main) { onFailure() }
        }
    }

    fun abandon() = act { confederationRepository.abandonCeremony(it.id) }

    private fun act(action: suspend (ConfederationCeremony) -> Unit) {
        val loaded = state.value as? ConfederationRitualUIState.Loaded ?: return
        if (loaded.isActing) return
        state.update { (it as? ConfederationRitualUIState.Loaded)?.copy(isActing = true) ?: it }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { action(loaded.ceremony) }.onFailure { logger.e("Ceremony action failed", it) }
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
