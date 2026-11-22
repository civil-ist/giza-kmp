package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.managers.ConfederationSigningManager
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.answer_approved_for
import mobi.giza.compose.resources.answer_declined_for
import mobi.giza.compose.resources.answer_no
import mobi.giza.compose.resources.answer_not_yet_endorsed_by
import mobi.giza.compose.resources.answer_waiting
import mobi.giza.compose.resources.answer_yes
import mobi.giza.compose.resources.approve_for_the_confederation
import mobi.giza.compose.resources.confederation_signing
import mobi.giza.compose.resources.decline_for_the_confederation
import mobi.giza.compose.resources.signed_by_admins_of_groups
import mobi.giza.compose.resources.the_confederation_did_not_sign_it
import mobi.giza.compose.resources.the_confederation_signed_it
import mobi.giza.compose.resources.this_device_holds_no_such_request
import mobi.giza.compose.resources.you_declined_this
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ConfederationSigningViewModel
import mobi.giza.compose.ui.view.state.ConfederationSigningAnswer
import mobi.giza.compose.ui.view.state.ConfederationSigningUIState
import org.jetbrains.compose.resources.stringResource

/**
 * A confederation's request to sign one event (docs/confederation.md, Phase 15): what it would
 * sign, said the way a group's signing screen says it, who has approved, and -- for a member not
 * yet asked -- approve or decline, which counts for every group they are an admin of.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfederationSigningScreen(
    attemptId: String,
    initialConfederationSigningUIState: ConfederationSigningUIState = ConfederationSigningUIState.Loading,
    confederationRepository: ConfederationRepository,
    onNavigateBack: () -> Unit,
) {
    val viewModel: ConfederationSigningViewModel = viewModel(
        factory = ConfederationSigningViewModel.factory(attemptId, initialConfederationSigningUIState, confederationRepository)
    )
    LaunchedEffect(true) {
        if (initialConfederationSigningUIState == ConfederationSigningUIState.Loading) viewModel.initiate()
    }
    val state by viewModel.uiState.collectAsState()
    val identityCanSign = LocalCanSign.current

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(Res.string.confederation_signing), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(state) { uiState ->
            when (val current = uiState) {
                ConfederationSigningUIState.Loading -> LoadingDataIndicator(modifier = Modifier.padding(padding))

                ConfederationSigningUIState.NotHeld -> EmptyState(
                    modifier = Modifier.padding(padding),
                    message = stringResource(Res.string.this_device_holds_no_such_request),
                )

                is ConfederationSigningUIState.Loaded -> Column(
                    modifier = Modifier.padding(padding).readableContent().fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                ) {
                    val attempt = current.attempt
                    val summary = ProposedEvent.summarize(current.event)
                    Text(text = summary.label, style = MaterialTheme.typography.labelMedium)
                    Text(text = summary.detail, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = stringResource(Res.string.signed_by_admins_of_groups, current.roleCount, current.groupCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    when {
                        attempt.stage == ConfederationSigningStage.COMPLETE ->
                            Text(text = stringResource(Res.string.the_confederation_signed_it), style = MaterialTheme.typography.titleSmall)
                        attempt.stage == ConfederationSigningStage.FAILED ->
                            Text(
                                text = stringResource(Res.string.the_confederation_did_not_sign_it, attempt.failureReason.orEmpty()),
                                color = MaterialTheme.colorScheme.error,
                            )
                        attempt.declinedAt != null ->
                            Text(text = stringResource(Res.string.you_declined_this))
                    }

                    if (ConfederationSigningManager.isAwaitingApproval(attempt) && identityCanSign) {
                        Button(modifier = Modifier.fillMaxWidth(), enabled = !current.isActing, onClick = viewModel::approve) {
                            Text(stringResource(Res.string.approve_for_the_confederation))
                        }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !current.isActing, onClick = viewModel::decline) {
                            Text(stringResource(Res.string.decline_for_the_confederation))
                        }
                    }

                    HorizontalDivider()
                    val isProfile = current.event.kind == MetadataEvent.KIND
                    current.answers.forEach { answer -> AnswerItem(answer, isProfile) }
                }
            }
        }
    }
}

/**
 * One role holder's answer. Somebody seated in several groups answers for each, so a yes for one
 * group and a no for another is said group by group, not folded into either. On a profile the no
 * is no one's refusal: the seat's group had not endorsed it when the signing began.
 */
@Composable
private fun AnswerItem(answer: ConfederationSigningAnswer, isProfile: Boolean) {
    val approved = answer.approvedFor.isNotEmpty()
    val declined = answer.declinedFor.isNotEmpty()
    ListItem(
        leadingContent = {
            Icon(
                imageVector = when {
                    !answer.hasSaid -> Icons.Default.HourglassEmpty
                    approved -> Icons.Default.CheckCircle
                    else -> Icons.Default.Block
                },
                contentDescription = Decorative,
            )
        },
        headlineContent = { Text(answer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            when {
                !answer.hasSaid -> Text(stringResource(Res.string.answer_waiting))
                !declined -> Text(stringResource(Res.string.answer_yes))
                !approved && !isProfile -> Text(stringResource(Res.string.answer_no))
                else -> Column {
                    if (approved) Text(stringResource(Res.string.answer_approved_for, answer.approvedFor.joinToString()))
                    Text(
                        stringResource(
                            if (isProfile) Res.string.answer_not_yet_endorsed_by else Res.string.answer_declined_for,
                            answer.declinedFor.joinToString(),
                        )
                    )
                }
            }
        },
    )
}
