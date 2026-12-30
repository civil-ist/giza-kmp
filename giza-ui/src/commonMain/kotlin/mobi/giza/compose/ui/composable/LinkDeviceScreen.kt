package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.launch
import mobi.giza.compose.managers.DeviceLinkEndReason
import mobi.giza.compose.managers.IncomingLinkRequestState
import mobi.giza.compose.managers.NewDevicePairingPhase
import mobi.giza.compose.managers.SasEmojiSymbol
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.device_action_failed
import mobi.giza.compose.resources.device_signer_rejected
import mobi.giza.compose.resources.device_signer_timed_out
import mobi.giza.compose.resources.device_signer_unavailable
import mobi.giza.compose.resources.device_auth_approve_subtitle
import mobi.giza.compose.resources.device_auth_approve_title
import mobi.giza.compose.resources.device_auth_cancelled
import mobi.giza.compose.resources.device_auth_context_changed
import mobi.giza.compose.resources.device_auth_failed
import mobi.giza.compose.resources.device_auth_start_subtitle
import mobi.giza.compose.resources.device_auth_start_title
import mobi.giza.compose.resources.device_auth_unavailable
import mobi.giza.compose.resources.device_group_cancel
import mobi.giza.compose.resources.device_group_close
import mobi.giza.compose.resources.device_group_decline_request
import mobi.giza.compose.resources.device_group_read_error_supporting
import mobi.giza.compose.resources.device_group_read_error_title
import mobi.giza.compose.resources.device_groups_opt_in_disabled_body
import mobi.giza.compose.resources.link_device_approve_match
import mobi.giza.compose.resources.link_device_compare_body
import mobi.giza.compose.resources.link_device_compare_title
import mobi.giza.compose.resources.link_device_confirm_match
import mobi.giza.compose.resources.link_device_consent_checkbox
import mobi.giza.compose.resources.link_device_consent_warning
import mobi.giza.compose.resources.link_device_done
import mobi.giza.compose.resources.link_device_ended_cancelled
import mobi.giza.compose.resources.link_device_ended_competing
import mobi.giza.compose.resources.link_device_ended_declined
import mobi.giza.compose.resources.link_device_ended_failed
import mobi.giza.compose.resources.link_device_ended_mismatch
import mobi.giza.compose.resources.link_device_ended_rate_limited
import mobi.giza.compose.resources.link_device_ended_superseded
import mobi.giza.compose.resources.link_device_ended_timed_out
import mobi.giza.compose.resources.link_device_mismatch
import mobi.giza.compose.resources.link_device_new_device_label_hint
import mobi.giza.compose.resources.link_device_new_device_label_placeholder
import mobi.giza.compose.resources.link_device_phase_competing_requests
import mobi.giza.compose.resources.link_device_phase_finishing_commit
import mobi.giza.compose.resources.link_device_phase_linked
import mobi.giza.compose.resources.link_device_phase_linked_detail
import mobi.giza.compose.resources.link_device_phase_linked_existing_detail
import mobi.giza.compose.resources.link_device_phase_preparing
import mobi.giza.compose.resources.link_device_phase_rate_limited
import mobi.giza.compose.resources.link_device_phase_waiting_first_commit
import mobi.giza.compose.resources.link_device_phase_waiting_for_answer
import mobi.giza.compose.resources.link_device_phase_waiting_for_other_device
import mobi.giza.compose.resources.link_device_phase_waiting_for_welcome
import mobi.giza.compose.resources.link_device_phase_waiting_new_confirm
import mobi.giza.compose.resources.link_device_start_button
import mobi.giza.compose.resources.link_device_title
import mobi.giza.compose.resources.link_device_try_again
import mobi.giza.compose.resources.loading
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.emoji.EmojiFontFamily
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.DevicesViewModel
import mobi.giza.compose.ui.view.state.DeviceActionFeedback
import mobi.giza.compose.ui.view.state.DevicesUIState
import org.jetbrains.compose.resources.stringResource

@Composable
fun LinkDeviceScreen(
    viewModel: DevicesViewModel,
    authorizer: LocalDeviceAuthorizer,
    incomingSessionId: HexKey?,
    onNavigateBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()

    LinkDeviceScreenContent(
        uiState = uiState,
        incomingSessionId = incomingSessionId,
        onStartLinking = { title, subtitle -> viewModel.launchStartLinking(authorizer, title, subtitle) },
        onConfirmNewDevice = { viewModel.launchConfirmNewDeviceSas() },
        onRejectNewDevice = { viewModel.launchRejectNewDeviceSas() },
        onCancelNewDevice = { viewModel.launchCancelNewDevicePairing() },
        onFinishNewDevice = {
            scope.launch {
                viewModel.resetNewDevicePairingUi()
                onNavigateBack()
            }
        },
        onApproveIncoming = { sessionId, label, title, subtitle ->
            viewModel.launchApproveIncomingLink(sessionId, label, authorizer, title, subtitle)
        },
        onRejectIncoming = { sessionId -> viewModel.launchRejectIncomingLink(sessionId) },
        onDeclineIncoming = { sessionId -> viewModel.launchDeclineIncomingLink(sessionId) },
        onFinishIncoming = { sessionId ->
            scope.launch {
                viewModel.dismissIncomingLink(sessionId)
                onNavigateBack()
            }
        },
        onClearFeedback = { viewModel.clearFeedback() },
        onNavigateBack = onNavigateBack,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkDeviceScreenContent(
    uiState: DevicesUIState,
    incomingSessionId: HexKey?,
    onStartLinking: (authTitle: String, authSubtitle: String) -> Unit,
    onConfirmNewDevice: () -> Unit,
    onRejectNewDevice: () -> Unit,
    onCancelNewDevice: () -> Unit,
    onFinishNewDevice: () -> Unit,
    onApproveIncoming: (sessionId: HexKey, label: String, authTitle: String, authSubtitle: String) -> Unit,
    onRejectIncoming: (HexKey) -> Unit,
    onDeclineIncoming: (HexKey) -> Unit,
    onFinishIncoming: (HexKey) -> Unit,
    onClearFeedback: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.link_device_title)) },
                navigationIcon = { NavigateBackButton(onNavigateBack = onNavigateBack) },
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier.fillMaxSize().padding(paddingValues),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .readableContent()
                    .verticalScroll(rememberScrollState())
                    .padding(MaterialTheme.spacing.screenMargin),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                if (uiState.feedback != null) {
                    LinkFeedbackBanner(
                        feedback = uiState.feedback,
                        onDismiss = onClearFeedback,
                    )
                }

                if (!uiState.isOptedIn) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(Res.string.device_groups_opt_in_disabled_body),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                        )
                    }
                    return@Column
                }

                if (incomingSessionId != null) {
                    IncomingLinkBody(
                        uiState = uiState,
                        sessionId = incomingSessionId,
                        onApproveIncoming = onApproveIncoming,
                        onRejectIncoming = onRejectIncoming,
                        onDeclineIncoming = onDeclineIncoming,
                        onFinishIncoming = onFinishIncoming,
                    )
                } else {
                    NewDeviceLinkBody(
                        uiState = uiState,
                        onStartLinking = onStartLinking,
                        onConfirmNewDevice = onConfirmNewDevice,
                        onRejectNewDevice = onRejectNewDevice,
                        onCancelNewDevice = onCancelNewDevice,
                        onFinishNewDevice = onFinishNewDevice,
                    )
                }
            }
        }
    }
}

@Composable
private fun NewDeviceLinkBody(
    uiState: DevicesUIState,
    onStartLinking: (authTitle: String, authSubtitle: String) -> Unit,
    onConfirmNewDevice: () -> Unit,
    onRejectNewDevice: () -> Unit,
    onCancelNewDevice: () -> Unit,
    onFinishNewDevice: () -> Unit,
) {
    val phase = uiState.snapshot?.newDevicePairing ?: NewDevicePairingPhase.Idle
    var consentChecked by remember(uiState.profilePublicKey) { mutableStateOf(false) }
    val authStartTitle = stringResource(Res.string.device_auth_start_title)
    val authStartSubtitle = stringResource(Res.string.device_auth_start_subtitle)

    when (phase) {
        NewDevicePairingPhase.Idle -> {
            val snapshot = uiState.snapshot
            if (snapshot == null || !snapshot.hasLoadedSuccessfully || snapshot.readError != null) {
                val message = if (snapshot?.readError != null) {
                    stringResource(Res.string.device_group_read_error_supporting)
                } else {
                    stringResource(Res.string.loading)
                }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (snapshot?.readError != null) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                    ) {
                        if (snapshot?.readError != null) {
                            Text(
                                text = stringResource(Res.string.device_group_read_error_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (snapshot?.readError != null) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            } else {
                ConsentCard(
                    checked = consentChecked,
                    onCheckedChange = { consentChecked = it },
                    enabled = !uiState.actionInProgress,
                )
                Button(
                    onClick = { onStartLinking(authStartTitle, authStartSubtitle) },
                    enabled = consentChecked && !uiState.actionInProgress,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(UiTestTags.START_LINKING_BUTTON),
                ) {
                    Text(stringResource(Res.string.link_device_start_button))
                }
            }
        }

        is NewDevicePairingPhase.WaitingForAnswer -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_waiting_for_answer))
            OutlinedButton(
                onClick = onCancelNewDevice,
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_cancel))
            }
        }

        is NewDevicePairingPhase.Comparing -> {
            SasComparisonCard(emojis = phase.emojis)
            Button(
                onClick = onConfirmNewDevice,
                enabled = !uiState.actionInProgress && phase.emojis.size == 7,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.LINK_CONFIRM_BUTTON),
            ) {
                Text(stringResource(Res.string.link_device_confirm_match))
            }
            OutlinedButton(
                onClick = onRejectNewDevice,
                enabled = !uiState.actionInProgress,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.LINK_MISMATCH_BUTTON),
            ) {
                Text(stringResource(Res.string.link_device_mismatch))
            }
            TextButton(
                onClick = onCancelNewDevice,
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_cancel))
            }
        }

        is NewDevicePairingPhase.WaitingForOtherDevice -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_waiting_for_other_device))
            OutlinedButton(
                onClick = onCancelNewDevice,
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_cancel))
            }
        }

        is NewDevicePairingPhase.WaitingForWelcome -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_waiting_for_welcome))
            OutlinedButton(
                onClick = onCancelNewDevice,
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_cancel))
            }
        }

        is NewDevicePairingPhase.FinishingFirstCommit -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_finishing_commit))
        }

        is NewDevicePairingPhase.Linked -> {
            LinkedSuccessCard(
                detail = stringResource(Res.string.link_device_phase_linked_detail),
                onDone = onFinishNewDevice,
            )
        }

        is NewDevicePairingPhase.Ended -> {
            EndedPhaseCard(
                reason = phase.reason,
                onDone = onFinishNewDevice,
            )
        }
    }
}

@Composable
private fun IncomingLinkBody(
    uiState: DevicesUIState,
    sessionId: HexKey,
    onApproveIncoming: (sessionId: HexKey, label: String, authTitle: String, authSubtitle: String) -> Unit,
    onRejectIncoming: (HexKey) -> Unit,
    onDeclineIncoming: (HexKey) -> Unit,
    onFinishIncoming: (HexKey) -> Unit,
) {
    val item = uiState.snapshot?.incomingRequests?.firstOrNull { it.sessionId == sessionId }
    var consentChecked by remember(sessionId) { mutableStateOf(false) }
    var deviceLabel by remember(sessionId) { mutableStateOf("") }
    val authApproveTitle = stringResource(Res.string.device_auth_approve_title)
    val authApproveSubtitle = stringResource(Res.string.device_auth_approve_subtitle)

    if (item == null) {
        EndedPhaseCard(
            reason = DeviceLinkEndReason.CANCELLED,
            onDone = { onFinishIncoming(sessionId) },
        )
        return
    }

    when (val state = item.state) {
        IncomingLinkRequestState.Preparing -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_preparing))
            OutlinedButton(
                onClick = { onDeclineIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_decline_request))
            }
        }

        IncomingLinkRequestState.CompetingRequests -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_competing_requests))
            OutlinedButton(
                onClick = { onDeclineIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_decline_request))
            }
        }

        is IncomingLinkRequestState.RateLimited -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_rate_limited))
            OutlinedButton(
                onClick = { onDeclineIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_decline_request))
            }
        }

        is IncomingLinkRequestState.Comparing -> {
            ConsentCard(
                checked = consentChecked,
                onCheckedChange = { consentChecked = it },
                enabled = !uiState.actionInProgress,
            )
            OutlinedTextField(
                value = deviceLabel,
                onValueChange = { deviceLabel = it },
                label = { Text(stringResource(Res.string.link_device_new_device_label_hint)) },
                placeholder = { Text(stringResource(Res.string.link_device_new_device_label_placeholder)) },
                singleLine = true,
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth(),
            )
            SasComparisonCard(emojis = state.emojis)
            Button(
                onClick = { onApproveIncoming(sessionId, deviceLabel, authApproveTitle, authApproveSubtitle) },
                enabled = consentChecked && state.canApprove && !uiState.actionInProgress && state.emojis.size == 7,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.LINK_CONFIRM_BUTTON),
            ) {
                Text(stringResource(Res.string.link_device_approve_match))
            }
            OutlinedButton(
                onClick = { onRejectIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.LINK_MISMATCH_BUTTON),
            ) {
                Text(stringResource(Res.string.link_device_mismatch))
            }
            TextButton(
                onClick = { onDeclineIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_decline_request))
            }
        }

        is IncomingLinkRequestState.WaitingForNewDeviceConfirm -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_waiting_new_confirm))
            OutlinedButton(
                onClick = { onDeclineIncoming(sessionId) },
                enabled = !uiState.actionInProgress,
                modifier = Modifier.fillMaxWidth().testTag(UiTestTags.LINK_CANCEL_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_cancel))
            }
        }

        IncomingLinkRequestState.WaitingForFirstCommit -> {
            ProgressPhaseCard(message = stringResource(Res.string.link_device_phase_waiting_first_commit))
        }

        IncomingLinkRequestState.Linked -> {
            LinkedSuccessCard(
                detail = stringResource(Res.string.link_device_phase_linked_existing_detail),
                onDone = { onFinishIncoming(sessionId) },
            )
        }

        is IncomingLinkRequestState.Ended -> {
            EndedPhaseCard(
                reason = state.reason,
                onDone = { onFinishIncoming(sessionId) },
            )
        }
    }
}

@Composable
private fun ConsentCard(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.link_device_consent_warning),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = checked,
                        enabled = enabled,
                        role = Role.Checkbox,
                        onValueChange = onCheckedChange,
                    )
                    .testTag(UiTestTags.LINK_CONSENT_CHECKBOX),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = enabled,
                )
                Text(
                    text = stringResource(Res.string.link_device_consent_checkbox),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SasComparisonCard(emojis: List<SasEmojiSymbol>) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.link_device_compare_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(Res.string.link_device_compare_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                emojis.forEach { symbol ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Column(
                            modifier = Modifier.padding(MaterialTheme.spacing.compactPadding),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = symbol.emoji,
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontFamily = EmojiFontFamily,
                                ),
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = symbol.description,
                                style = MaterialTheme.typography.labelMedium,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressPhaseCard(message: String) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator()
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun LinkedSuccessCard(
    detail: String,
    onDone: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = Decorative,
                    tint = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = stringResource(Res.string.link_device_phase_linked),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(Res.string.link_device_done))
            }
        }
    }
}

@Composable
private fun EndedPhaseCard(
    reason: DeviceLinkEndReason,
    onDone: () -> Unit,
) {
    val message = when (reason) {
        DeviceLinkEndReason.DECLINED -> stringResource(Res.string.link_device_ended_declined)
        DeviceLinkEndReason.CANCELLED,
        DeviceLinkEndReason.CANCELLED_ELSEWHERE,
        -> stringResource(Res.string.link_device_ended_cancelled)
        DeviceLinkEndReason.CODES_DIFFER -> stringResource(Res.string.link_device_ended_mismatch)
        DeviceLinkEndReason.TIMED_OUT -> stringResource(Res.string.link_device_ended_timed_out)
        DeviceLinkEndReason.ANSWERED_ELSEWHERE -> stringResource(Res.string.link_device_ended_superseded)
        DeviceLinkEndReason.CANNOT_LINK -> stringResource(Res.string.link_device_ended_competing)
        DeviceLinkEndReason.PUBLISH_FAILED -> stringResource(Res.string.link_device_ended_rate_limited)
        DeviceLinkEndReason.VERIFICATION_FAILED,
        DeviceLinkEndReason.LINK_FAILED,
        -> stringResource(Res.string.link_device_ended_failed)
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(Res.string.link_device_try_again))
            }
        }
    }
}

@Composable
private fun LinkFeedbackBanner(
    feedback: DeviceActionFeedback,
    onDismiss: () -> Unit,
) {
    val message = when (feedback) {
        DeviceActionFeedback.AUTH_CANCELLED -> stringResource(Res.string.device_auth_cancelled)
        DeviceActionFeedback.AUTH_UNAVAILABLE -> stringResource(Res.string.device_auth_unavailable)
        DeviceActionFeedback.AUTH_CONTEXT_CHANGED -> stringResource(Res.string.device_auth_context_changed)
        DeviceActionFeedback.AUTH_FAILED -> stringResource(Res.string.device_auth_failed)
        DeviceActionFeedback.SIGNER_TIMED_OUT -> stringResource(Res.string.device_signer_timed_out)
        DeviceActionFeedback.SIGNER_REJECTED -> stringResource(Res.string.device_signer_rejected)
        DeviceActionFeedback.SIGNER_UNAVAILABLE -> stringResource(Res.string.device_signer_unavailable)
        DeviceActionFeedback.ACTION_FAILED -> stringResource(Res.string.device_action_failed)
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.ErrorOutline,
                contentDescription = Decorative,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.device_group_close))
            }
        }
    }
}
