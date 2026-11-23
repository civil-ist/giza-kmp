package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.confederation.ConfederationAnswer
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.accepting_discloses_admins
import mobi.giza.compose.resources.answer_accepted
import mobi.giza.compose.resources.answer_declined
import mobi.giza.compose.resources.answer_waiting
import mobi.giza.compose.resources.confederation_groups
import mobi.giza.compose.resources.confederation_groups_to_act
import mobi.giza.compose.resources.confederation_proposal
import mobi.giza.compose.resources.confederation_proposed_by
import mobi.giza.compose.resources.every_group_accepted_admins_across_groups
import mobi.giza.compose.resources.key_ceremony
import mobi.giza.compose.resources.join_the_key_ceremony
import mobi.giza.compose.resources.could_not_join_the_key_ceremony
import mobi.giza.compose.resources.could_not_ask_the_group_to_answer
import mobi.giza.compose.resources.open_the_signing_session
import mobi.giza.compose.resources.open_until
import mobi.giza.compose.resources.propose_accepting
import mobi.giza.compose.resources.propose_declining
import mobi.giza.compose.resources.propose_withdrawing
import mobi.giza.compose.resources.reason_optional
import mobi.giza.compose.resources.this_device_does_not_hold_that_proposal
import mobi.giza.compose.resources.waiting_for_the_group_to_sign_its_answer
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRitualRoute
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ConfederationProposalViewModel
import mobi.giza.compose.ui.view.state.ConfederationProposalUIState
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.managers.ConfederationName

/**
 * One confederation proposal, seen from one of the groups it names (docs/confederation.md,
 * Phase 7): what it is, who coordinates, every group's answer, and -- for a member who can put
 * one to the group -- this group's answer. Answering is a group signature, so each button opens
 * a signing session and the screen goes to it. One answer at a time: while one is being signed
 * the buttons give way to it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfederationProposalScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    proposalId: HexKey,
    initialConfederationProposalUIState: ConfederationProposalUIState = ConfederationProposalUIState.Loading,
    chatRepository: ChatRepository,
    confederationRepository: ConfederationRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: ConfederationProposalViewModel = viewModel(
        factory = ConfederationProposalViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            chatRoomId = chatRoomId,
            proposalId = proposalId,
            initialConfederationProposalUIState = initialConfederationProposalUIState,
            chatRepository = chatRepository,
            confederationRepository = confederationRepository,
        )
    )
    LaunchedEffect(true) {
        if (initialConfederationProposalUIState == ConfederationProposalUIState.Loading) viewModel.initiate()
    }

    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotAnswer = stringResource(Res.string.could_not_ask_the_group_to_answer)
    val couldNotJoinCeremony = stringResource(Res.string.could_not_join_the_key_ceremony)
    val identityCanSign = LocalCanSign.current
    val reasonField = rememberTextFieldState()
    val state by viewModel.uiState.collectAsState()
    val toSession: (String) -> Unit = { sessionId ->
        onNavigateToRoute(FrostSigningRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, sessionId = sessionId))
    }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(Res.string.confederation_proposal), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(state) { uiState ->
            when (val current = uiState) {
                is ConfederationProposalUIState.Error -> ErrorState(modifier = Modifier.padding(padding), message = current.message, onRetry = null)

                ConfederationProposalUIState.Loading -> LoadingDataIndicator(modifier = Modifier.padding(padding))

                ConfederationProposalUIState.NotHeld -> EmptyState(
                    modifier = Modifier.padding(padding),
                    message = stringResource(Res.string.this_device_does_not_hold_that_proposal),
                )

                is ConfederationProposalUIState.Loaded -> Column(
                    modifier = Modifier.padding(padding).readableContent().fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                ) {
                    val proposal = current.status.proposal
                    val nameOf = { key: HexKey -> current.names[key] ?: key.take(12) }

                    Text(text = ConfederationName.display(proposal.name), style = MaterialTheme.typography.headlineSmall)
                    Text(text = stateLabel(current.status.state), style = MaterialTheme.typography.labelLarge)
                    Text(text = stringResource(Res.string.confederation_proposed_by, nameOf(proposal.proposingGroup)))
                    Text(text = stringResource(Res.string.confederation_groups_to_act, proposal.threshold, proposal.groups.size))
                    Text(
                        text = stringResource(Res.string.open_until, Instant.fromEpochSeconds(proposal.expiresAt).toFormattedTimeAndDateString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider()
                    Text(text = stringResource(Res.string.confederation_groups), style = MaterialTheme.typography.titleSmall)
                    proposal.groupPublicKeys.forEach { group ->
                        val answer = current.status.answerOf(group)
                        ListItem(
                            leadingContent = {
                                Icon(
                                    imageVector = when (answer) {
                                        ConfederationAnswer.ACCEPTED -> Icons.Default.CheckCircle
                                        ConfederationAnswer.REJECTED -> Icons.Default.Block
                                        ConfederationAnswer.WAITING -> Icons.Default.HourglassEmpty
                                    },
                                    contentDescription = Decorative,
                                )
                            },
                            headlineContent = { Text(text = nameOf(group), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        when (answer) {
                                            ConfederationAnswer.ACCEPTED -> Res.string.answer_accepted
                                            ConfederationAnswer.REJECTED -> Res.string.answer_declined
                                            ConfederationAnswer.WAITING -> Res.string.answer_waiting
                                        }
                                    )
                                )
                            },
                        )
                    }

                    // Once every group has accepted: what every admin's device can say about
                    // forming it, and the join each of them is offered, nobody opening it first.
                    // docs/confederation-without-coordinator.md, D7 and D8.
                    current.outcome?.let { outcome ->
                        HorizontalDivider()
                        Text(
                            text = stringResource(Res.string.every_group_accepted_admins_across_groups, outcome.roleCount, proposal.groups.size),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        outcome.problems.forEach { problem ->
                            Text(text = problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        outcome.notes.forEach { note ->
                            Text(text = note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (outcome.ready && current.holdsRole && current.ceremony == null && identityCanSign) {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !current.isActing,
                                onClick = {
                                    viewModel.joinCeremony(
                                        onSuccess = { onNavigateToRoute(ConfederationRitualRoute(activeUserPublicKey, proposalId)) },
                                        onFailure = { notify(couldNotJoinCeremony) },
                                    )
                                },
                            ) { Text(stringResource(Res.string.join_the_key_ceremony)) }
                        }
                    }

                    // The ceremony itself, on every device that holds one. docs/confederation.md, Phase 11.
                    if (current.ceremony != null) {
                        TextButton(onClick = { onNavigateToRoute(ConfederationRitualRoute(activeUserPublicKey, proposalId)) }) {
                            Text(stringResource(Res.string.key_ceremony))
                        }
                    }

                    current.pendingSessionId?.let { sessionId ->
                        HorizontalDivider()
                        Text(text = stringResource(Res.string.waiting_for_the_group_to_sign_its_answer))
                        TextButton(onClick = { toSession(sessionId) }) {
                            Text(stringResource(Res.string.open_the_signing_session))
                        }
                    }

                    if (current.canAnswer && identityCanSign) {
                        HorizontalDivider()
                        Text(
                            text = stringResource(Res.string.accepting_discloses_admins),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = { viewModel.accept(onSuccess = toSession, onFailure = { notify(couldNotAnswer) }) },
                        ) { Text(stringResource(Res.string.propose_accepting)) }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            state = reasonField,
                            label = { Text(stringResource(Res.string.reason_optional)) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                        )
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = {
                                viewModel.reject(reasonField.text.toString(), onSuccess = toSession, onFailure = { notify(couldNotAnswer) })
                            },
                        ) { Text(stringResource(Res.string.propose_declining)) }
                    }

                    if (current.canWithdraw && identityCanSign) {
                        HorizontalDivider()
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = { viewModel.withdraw(onSuccess = toSession, onFailure = { notify(couldNotAnswer) }) },
                        ) { Text(stringResource(Res.string.propose_withdrawing)) }
                    }
                }
            }
        }
    }
}
