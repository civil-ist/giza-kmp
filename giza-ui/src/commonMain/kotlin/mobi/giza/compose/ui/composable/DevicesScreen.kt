package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.utils.TimeUtils
import mobi.giza.compose.managers.DeviceChatSyncSummary
import mobi.giza.compose.managers.DeviceGroupHistoryStatus
import mobi.giza.compose.managers.DeviceLinkEndReason
import mobi.giza.compose.managers.DeviceRosterStatus
import mobi.giza.compose.managers.DeviceUnlinkReason
import mobi.giza.compose.managers.FrostRotationUrgency
import mobi.giza.compose.managers.FrostShareRotationObligation
import mobi.giza.compose.managers.IncomingLinkRequestItem
import mobi.giza.compose.managers.IncomingLinkRequestState
import mobi.giza.compose.managers.LinkedDeviceItem
import mobi.giza.compose.managers.NewDevicePairingPhase
import mobi.giza.compose.managers.PendingAnchorRemoteSigningItem
import mobi.giza.compose.managers.RemoteFrostSigningDecision
import mobi.giza.compose.managers.RemoteFrostSigningStatus
import mobi.giza.compose.managers.RemoteSigningRequestItem
import mobi.giza.compose.managers.UnsyncedChatReason
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.device_action_failed
import mobi.giza.compose.resources.device_auth_allow_remote_subtitle
import mobi.giza.compose.resources.device_auth_allow_remote_title
import mobi.giza.compose.resources.device_signer_rejected
import mobi.giza.compose.resources.device_signer_timed_out
import mobi.giza.compose.resources.device_signer_unavailable
import mobi.giza.compose.resources.device_auth_cancelled
import mobi.giza.compose.resources.device_auth_context_changed
import mobi.giza.compose.resources.device_auth_failed
import mobi.giza.compose.resources.device_auth_remove_subtitle
import mobi.giza.compose.resources.device_auth_remove_title
import mobi.giza.compose.resources.device_auth_unavailable
import mobi.giza.compose.resources.device_chat_sync_reason_closed
import mobi.giza.compose.resources.device_chat_sync_reason_legacy
import mobi.giza.compose.resources.device_chat_sync_reason_nip17
import mobi.giza.compose.resources.device_chat_sync_reason_not_enabled
import mobi.giza.compose.resources.device_chat_sync_remaining_many
import mobi.giza.compose.resources.device_chat_sync_remaining_one
import mobi.giza.compose.resources.device_chat_sync_synced_many
import mobi.giza.compose.resources.device_chat_sync_synced_one
import mobi.giza.compose.resources.device_chat_sync_synced_zero
import mobi.giza.compose.resources.device_chat_sync_title
import mobi.giza.compose.resources.device_chat_sync_unsynced_header
import mobi.giza.compose.resources.device_group_allow_remote_approval_supporting
import mobi.giza.compose.resources.device_group_allow_remote_approval_title
import mobi.giza.compose.resources.device_group_bring_history
import mobi.giza.compose.resources.device_group_bring_history_supporting
import mobi.giza.compose.resources.device_group_cancel
import mobi.giza.compose.resources.device_group_client_platform
import mobi.giza.compose.resources.device_group_close
import mobi.giza.compose.resources.device_group_complete_local_unlink
import mobi.giza.compose.resources.device_group_decline_request
import mobi.giza.compose.resources.device_group_device_details
import mobi.giza.compose.resources.device_group_empty_roster
import mobi.giza.compose.resources.device_group_frost_custody_badge_many
import mobi.giza.compose.resources.device_group_frost_custody_badge_one
import mobi.giza.compose.resources.device_group_keep_inactive_badge
import mobi.giza.compose.resources.device_group_keep_while_inactive
import mobi.giza.compose.resources.device_group_keep_while_inactive_supporting
import mobi.giza.compose.resources.device_group_last_activity
import mobi.giza.compose.resources.device_group_link_another_device
import mobi.giza.compose.resources.device_group_linked_at
import mobi.giza.compose.resources.device_group_local_unlinked_body
import mobi.giza.compose.resources.device_group_local_unlinked_title
import mobi.giza.compose.resources.device_group_outgoing_pairing
import mobi.giza.compose.resources.device_group_pending_requests
import mobi.giza.compose.resources.device_group_read_error_supporting
import mobi.giza.compose.resources.device_group_read_error_title
import mobi.giza.compose.resources.device_group_remove_confirm_action
import mobi.giza.compose.resources.device_group_remove_confirm_title
import mobi.giza.compose.resources.device_group_remove_custodian_warning_many
import mobi.giza.compose.resources.device_group_remove_custodian_warning_one
import mobi.giza.compose.resources.device_group_remove_device
import mobi.giza.compose.resources.device_group_remove_path_compromised_supporting
import mobi.giza.compose.resources.device_group_remove_path_compromised_title
import mobi.giza.compose.resources.device_group_remove_path_retired_supporting
import mobi.giza.compose.resources.device_group_remove_path_retired_title
import mobi.giza.compose.resources.device_group_remove_truthful_warning
import mobi.giza.compose.resources.device_group_rename_label
import mobi.giza.compose.resources.device_group_rename_save
import mobi.giza.compose.resources.device_group_retry
import mobi.giza.compose.resources.device_group_review_request
import mobi.giza.compose.resources.device_group_section_being_removed
import mobi.giza.compose.resources.device_group_section_other_devices
import mobi.giza.compose.resources.device_group_section_this_device
import mobi.giza.compose.resources.device_group_status_finishing_link
import mobi.giza.compose.resources.device_group_status_inactive
import mobi.giza.compose.resources.device_group_status_linked
import mobi.giza.compose.resources.device_group_status_moved
import mobi.giza.compose.resources.device_group_status_removing
import mobi.giza.compose.resources.device_group_time_days_ago
import mobi.giza.compose.resources.device_group_time_hours_ago
import mobi.giza.compose.resources.device_remote_signing_inspect_required
import mobi.giza.compose.resources.device_remote_signing_outbound_title
import mobi.giza.compose.resources.device_remote_signing_pending_approve
import mobi.giza.compose.resources.device_remote_signing_pending_decline
import mobi.giza.compose.resources.device_remote_signing_pending_title
import mobi.giza.compose.resources.device_remote_signing_reject
import mobi.giza.compose.resources.device_remote_signing_review_proposal
import mobi.giza.compose.resources.device_remote_signing_status_approved
import mobi.giza.compose.resources.device_remote_signing_status_awaiting_confirm
import mobi.giza.compose.resources.device_remote_signing_status_declined
import mobi.giza.compose.resources.device_remote_signing_status_expired
import mobi.giza.compose.resources.device_remote_signing_status_offline
import mobi.giza.compose.resources.device_remote_signing_status_rejected
import mobi.giza.compose.resources.device_remote_signing_status_sent
import mobi.giza.compose.resources.device_share_rotation_dismiss
import mobi.giza.compose.resources.device_share_rotation_queue_title
import mobi.giza.compose.resources.device_share_rotation_retired_body
import mobi.giza.compose.resources.device_share_rotation_rotate_now
import mobi.giza.compose.resources.device_share_rotation_rotate_optional
import mobi.giza.compose.resources.device_share_rotation_urgent_body
import mobi.giza.compose.resources.loading
import mobi.giza.compose.resources.device_group_time_just_now
import mobi.giza.compose.resources.device_group_time_minutes_ago
import mobi.giza.compose.resources.device_groups_ineligible_body
import mobi.giza.compose.resources.device_groups_opt_in_disabled_body
import mobi.giza.compose.resources.device_groups_opt_in_title
import mobi.giza.compose.resources.device_groups_opt_in_supporting
import mobi.giza.compose.resources.device_history_sync_idle
import mobi.giza.compose.resources.device_history_sync_in_progress
import mobi.giza.compose.resources.device_history_sync_incomplete_many
import mobi.giza.compose.resources.device_history_sync_incomplete_one
import mobi.giza.compose.resources.device_history_sync_incomplete_supporting
import mobi.giza.compose.resources.device_history_sync_kept_many
import mobi.giza.compose.resources.device_history_sync_kept_one
import mobi.giza.compose.resources.device_history_sync_outbound_many
import mobi.giza.compose.resources.device_history_sync_outbound_one
import mobi.giza.compose.resources.device_history_sync_owed_many
import mobi.giza.compose.resources.device_history_sync_owed_one
import mobi.giza.compose.resources.device_history_sync_recovery_error
import mobi.giza.compose.resources.device_history_sync_title
import mobi.giza.compose.resources.link_device_phase_competing_requests
import mobi.giza.compose.resources.notes_to_self
import mobi.giza.compose.resources.link_device_phase_finishing_commit
import mobi.giza.compose.resources.link_device_phase_linked
import mobi.giza.compose.resources.link_device_phase_preparing
import mobi.giza.compose.resources.link_device_phase_rate_limited
import mobi.giza.compose.resources.link_device_phase_waiting_first_commit
import mobi.giza.compose.resources.link_device_phase_waiting_for_answer
import mobi.giza.compose.resources.link_device_phase_waiting_for_other_device
import mobi.giza.compose.resources.link_device_phase_waiting_for_welcome
import mobi.giza.compose.resources.link_device_phase_waiting_new_confirm
import mobi.giza.compose.resources.link_device_resume_button
import mobi.giza.compose.resources.linked_devices
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.DevicesViewModel
import mobi.giza.compose.ui.view.state.DeviceActionFeedback
import mobi.giza.compose.ui.view.state.DevicesUIState
import org.jetbrains.compose.resources.stringResource

@Composable
fun DevicesScreen(
    viewModel: DevicesViewModel,
    authorizer: LocalDeviceAuthorizer,
    onOpenLinkDevice: () -> Unit,
    onOpenIncomingRequest: (HexKey) -> Unit,
    onOpenRotateRoomShares: (chatRoomId: String) -> Unit = {},
    onOpenReviewRemoteSigning: (chatRoomId: String, sessionId: String) -> Unit = { _, _ -> },
    onNavigateBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()

    DevicesScreenContent(
        uiState = uiState,
        onToggleOptIn = { enabled -> viewModel.setOptIn(enabled) },
        onRetryRefresh = { viewModel.launchRetryRefresh() },
        onOpenLinkDevice = onOpenLinkDevice,
        onOpenIncomingRequest = onOpenIncomingRequest,
        onDeclineIncomingRequest = { sessionId -> viewModel.launchDeclineIncomingLink(sessionId) },
        onDismissIncomingRequest = { sessionId -> viewModel.launchDismissIncomingLink(sessionId) },
        onSelectDevice = { slot -> viewModel.selectDevice(slot) },
        onRenameDevice = { slot, label -> viewModel.launchRenameDevice(slot, label) },
        onSetKeepWhileInactive = { slot, keep -> viewModel.launchSetKeepWhileInactive(slot, keep) },
        onSetBringHistory = { slot, bring -> viewModel.launchSetBringHistory(slot, bring) },
        onRemoveDevice = { slot, title, subtitle ->
            viewModel.launchRemoveDevice(slot, authorizer, title, subtitle)
        },
        onRemoveDeviceWithReason = { slot, reason, title, subtitle ->
            viewModel.launchRemoveDevice(slot, reason, authorizer, title, subtitle)
        },
        onSetAllowRemoteFrostApproval = { slot, allowed, title, subtitle ->
            viewModel.launchSetAllowRemoteFrostApproval(slot, allowed, authorizer, title, subtitle)
        },
        onReviewPendingRemoteSigning = onOpenReviewRemoteSigning,
        onConfirmPendingRemoteSigning = { requestId, title, subtitle ->
            viewModel.launchConfirmPendingRemoteFrostSigning(requestId, authorizer, title, subtitle)
        },
        onRejectPendingRemoteSigning = { requestId ->
            viewModel.launchRejectPendingRemoteFrostSigning(requestId)
        },
        onOpenRotateRoomShares = onOpenRotateRoomShares,
        onDismissShareRotation = { dkgSessionId ->
            viewModel.launchDismissShareRotationObligation(dkgSessionId)
        },
        onCompleteLocalUnlink = { viewModel.launchCompleteLocalUnlink() },
        onClearFeedback = { viewModel.clearFeedback() },
        onNavigateBack = onNavigateBack,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreenContent(
    uiState: DevicesUIState,
    onToggleOptIn: (Boolean) -> Unit,
    onRetryRefresh: () -> Unit,
    onOpenLinkDevice: () -> Unit,
    onOpenIncomingRequest: (HexKey) -> Unit,
    onDeclineIncomingRequest: (HexKey) -> Unit,
    onDismissIncomingRequest: (HexKey) -> Unit,
    onSelectDevice: (HexKey?) -> Unit,
    onRenameDevice: (HexKey, String) -> Unit,
    onSetKeepWhileInactive: (HexKey, Boolean) -> Unit,
    onSetBringHistory: (HexKey, Boolean) -> Unit = { _, _ -> },
    onRemoveDevice: (slot: HexKey, authTitle: String, authSubtitle: String) -> Unit,
    onRemoveDeviceWithReason: ((slot: HexKey, reason: DeviceUnlinkReason, authTitle: String, authSubtitle: String) -> Unit)? = null,
    onSetAllowRemoteFrostApproval: (slot: HexKey, allowed: Boolean, authTitle: String, authSubtitle: String) -> Unit = { _, _, _, _ -> },
    onReviewPendingRemoteSigning: (chatRoomId: String, sessionId: String) -> Unit = { _, _ -> },
    onConfirmPendingRemoteSigning: (requestId: HexKey, authTitle: String, authSubtitle: String) -> Unit = { _, _, _ -> },
    onRejectPendingRemoteSigning: (requestId: HexKey) -> Unit = {},
    onOpenRotateRoomShares: (chatRoomId: String) -> Unit = {},
    onDismissShareRotation: (dkgSessionId: String) -> Unit = {},
    onCompleteLocalUnlink: () -> Unit,
    onClearFeedback: () -> Unit,
    onNavigateBack: () -> Unit,
    nowSeconds: () -> Long = { TimeUtils.now() },
) {
    val snapshot = uiState.snapshot
    val allDevices = remember(snapshot) {
        if (snapshot == null) {
            emptyList()
        } else {
            listOfNotNull(snapshot.thisDevice) + snapshot.otherDevices + snapshot.beingRemovedDevices
        }
    }
    val selectedDevice = allDevices.firstOrNull { it.slot == uiState.selectedDeviceSlot }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.linked_devices)) },
                navigationIcon = { NavigateBackButton(onNavigateBack = onNavigateBack) },
            )
        },
    ) { paddingValues ->
        Box(
            modifier = Modifier.fillMaxSize().padding(paddingValues),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().readableContent(),
                contentPadding = PaddingValues(MaterialTheme.spacing.screenMargin),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                if (uiState.feedback != null) {
                    item(key = "feedback") {
                        FeedbackBannerCard(
                            feedback = uiState.feedback,
                            onDismiss = onClearFeedback,
                        )
                    }
                }

                if (!uiState.isEligibleForDeviceGroups) {
                    item(key = "ineligible") {
                        InfoNoticeCard(
                            title = stringResource(Res.string.linked_devices),
                            body = stringResource(Res.string.device_groups_ineligible_body),
                        )
                    }
                    return@LazyColumn
                }

                item(key = "opt-in-card") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(modifier = Modifier.testTag(UiTestTags.DEVICE_OPT_IN_SWITCH)) {
                            SwitchRow(
                                headline = stringResource(Res.string.device_groups_opt_in_title),
                                supporting = stringResource(Res.string.device_groups_opt_in_supporting, appName()),
                                checked = uiState.isOptedIn,
                                enabled = !uiState.actionInProgress,
                                onCheckedChange = onToggleOptIn,
                            )
                        }
                    }
                }

                if (!uiState.isOptedIn) {
                    item(key = "opt-in-disabled") {
                        InfoNoticeCard(
                            title = stringResource(Res.string.device_groups_opt_in_title),
                            body = stringResource(Res.string.device_groups_opt_in_disabled_body),
                        )
                    }
                    return@LazyColumn
                }

                if (snapshot?.readError != null) {
                    item(key = "read-error") {
                        ReadErrorBannerCard(
                            enabled = !uiState.actionInProgress,
                            onRetry = onRetryRefresh,
                        )
                    }
                }

                if (snapshot?.isUnlinked == true) {
                    item(key = "local-unlinked") {
                        LocalUnlinkedCard(
                            enabled = !uiState.actionInProgress,
                            onCompleteLocalUnlink = onCompleteLocalUnlink,
                        )
                    }
                }

                val liveIncoming = snapshot?.incomingRequests.orEmpty()
                if (liveIncoming.isNotEmpty()) {
                    item(key = "incoming-header") {
                        SectionHeading(stringResource(Res.string.device_group_pending_requests))
                    }
                    items(liveIncoming, key = { "incoming-${it.sessionId}" }) { request ->
                        IncomingRequestCard(
                            request = request,
                            enabled = !uiState.actionInProgress,
                            onReview = { onOpenIncomingRequest(request.sessionId) },
                            onDecline = { onDeclineIncomingRequest(request.sessionId) },
                            onDismiss = { onDismissIncomingRequest(request.sessionId) },
                        )
                    }
                }

                val pendingRotations = snapshot?.pendingShareRotations.orEmpty()
                if (pendingRotations.isNotEmpty()) {
                    item(key = "share-rotation-queue") {
                        ShareRotationQueueCard(
                            obligations = pendingRotations,
                            enabled = !uiState.actionInProgress,
                            onRotateRoomShares = onOpenRotateRoomShares,
                            onDismissReminder = onDismissShareRotation,
                        )
                    }
                }

                val pendingRemoteApprovals = snapshot?.pendingAnchorRemoteApprovals.orEmpty()
                if (pendingRemoteApprovals.isNotEmpty()) {
                    item(key = "pending-remote-signing") {
                        PendingAnchorRemoteSigningCard(
                            items = pendingRemoteApprovals,
                            enabled = !uiState.actionInProgress,
                            onReviewProposal = onReviewPendingRemoteSigning,
                            onReject = onRejectPendingRemoteSigning,
                        )
                    }
                }

                val outboundRemoteRequests = snapshot?.outboundRemoteSigningRequests.orEmpty()
                if (outboundRemoteRequests.isNotEmpty()) {
                    item(key = "outbound-remote-signing") {
                        OutboundRemoteSigningCard(
                            items = outboundRemoteRequests,
                        )
                    }
                }

                val outgoingPhase = snapshot?.newDevicePairing
                if (outgoingPhase != null && outgoingPhase !is NewDevicePairingPhase.Idle) {
                    item(key = "outgoing-pairing") {
                        OutgoingPairingCard(
                            phase = outgoingPhase,
                            onOpen = onOpenLinkDevice,
                        )
                    }
                }

                val hasVerifiedSnapshot = snapshot != null && snapshot.hasLoadedSuccessfully
                val canStartOutgoingLink = hasVerifiedSnapshot &&
                    snapshot.readError == null &&
                    !snapshot.isLinked &&
                    !snapshot.isUnlinked &&
                    !snapshot.isFirstCommitPending
                if (canStartOutgoingLink) {
                    item(key = "start-linking") {
                        Button(
                            onClick = onOpenLinkDevice,
                            enabled = !uiState.actionInProgress,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(UiTestTags.START_LINKING_BUTTON),
                        ) {
                            Icon(Icons.Default.Link, contentDescription = Decorative)
                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.itemGap))
                            Text(stringResource(Res.string.device_group_link_another_device))
                        }
                    }
                }

                val thisDevice = snapshot?.thisDevice
                if (thisDevice != null) {
                    item(key = "header-this-device") {
                        SectionHeading(stringResource(Res.string.device_group_section_this_device))
                    }
                    item(key = "this-${thisDevice.slot}") {
                        DeviceRosterRowCard(
                            device = thisDevice,
                            nowSeconds = nowSeconds(),
                            onClick = { onSelectDevice(thisDevice.slot) },
                        )
                    }
                }

                if (snapshot != null && snapshot.otherDevices.isNotEmpty()) {
                    item(key = "header-other-devices") {
                        SectionHeading(stringResource(Res.string.device_group_section_other_devices))
                    }
                    items(snapshot.otherDevices, key = { "other-${it.slot}" }) { device ->
                        DeviceRosterRowCard(
                            device = device,
                            nowSeconds = nowSeconds(),
                            onClick = { onSelectDevice(device.slot) },
                        )
                    }
                }

                if (snapshot != null && snapshot.beingRemovedDevices.isNotEmpty()) {
                    item(key = "header-being-removed") {
                        SectionHeading(stringResource(Res.string.device_group_section_being_removed))
                    }
                    items(snapshot.beingRemovedDevices, key = { "removing-${it.slot}" }) { device ->
                        DeviceRosterRowCard(
                            device = device,
                            nowSeconds = nowSeconds(),
                            onClick = { onSelectDevice(device.slot) },
                        )
                    }
                }

                if (snapshot != null && snapshot.isLinked) {
                    item(key = "chat-sync-summary") {
                        ChatSyncSummaryCard(summary = snapshot.chatSyncSummary)
                    }
                }

                if (
                    snapshot != null &&
                    !snapshot.isUnlinked &&
                    (snapshot.isLinked || snapshot.historyStatus.hasPendingWork || snapshot.historyStatus.hasIncompleteHistory)
                ) {
                    item(key = "history-sync-status") {
                        HistorySyncStatusCard(
                            historyStatus = snapshot.historyStatus,
                            enabled = !uiState.actionInProgress,
                            onRetry = onRetryRefresh,
                        )
                    }
                }

                val hasRosterItems = snapshot != null &&
                    (snapshot.thisDevice != null || snapshot.otherDevices.isNotEmpty() || snapshot.beingRemovedDevices.isNotEmpty())
                if ((snapshot == null || !snapshot.hasLoadedSuccessfully) && snapshot?.readError == null) {
                    item(key = "loading-roster") {
                        InfoNoticeCard(
                            title = stringResource(Res.string.linked_devices),
                            body = stringResource(Res.string.loading),
                        )
                    }
                } else if (hasVerifiedSnapshot && !hasRosterItems && snapshot.readError == null && !snapshot.isUnlinked) {
                    item(key = "empty-roster") {
                        InfoNoticeCard(
                            title = stringResource(Res.string.linked_devices),
                            body = stringResource(Res.string.device_group_empty_roster, appName()),
                        )
                    }
                }
            }
        }
    }

    if (selectedDevice != null) {
        DeviceDetailBottomSheet(
            device = selectedDevice,
            thisDeviceHoldsFrostShares = snapshot?.thisDevice?.holdsFrostShares == true,
            supportsReasonedRemoval = onRemoveDeviceWithReason != null,
            actionInProgress = uiState.actionInProgress,
            nowSeconds = nowSeconds(),
            onRename = { newLabel -> onRenameDevice(selectedDevice.slot, newLabel) },
            onToggleKeepWhileInactive = { keep -> onSetKeepWhileInactive(selectedDevice.slot, keep) },
            onToggleBringHistory = { bring -> onSetBringHistory(selectedDevice.slot, bring) },
            onToggleAllowRemoteApproval = { allowed, authTitle, authSubtitle ->
                onSetAllowRemoteFrostApproval(selectedDevice.slot, allowed, authTitle, authSubtitle)
            },
            onRemoveConfirmed = { reason, authTitle, authSubtitle ->
                when {
                    onRemoveDeviceWithReason != null ->
                        onRemoveDeviceWithReason(selectedDevice.slot, reason, authTitle, authSubtitle)
                    reason == DeviceUnlinkReason.THIN_DEVICE ->
                        onRemoveDevice(selectedDevice.slot, authTitle, authSubtitle)
                    else -> Unit // Fail closed: never downgrade share-holding unlinks to thin removal.
                }
            },
            onDismiss = { onSelectDevice(null) },
        )
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = MaterialTheme.spacing.itemGap),
    )
}

@Composable
private fun InfoNoticeCard(
    title: String,
    body: String,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FeedbackBannerCard(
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

@Composable
private fun ReadErrorBannerCard(
    enabled: Boolean,
    onRetry: () -> Unit,
) {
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
                text = stringResource(Res.string.device_group_read_error_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = stringResource(Res.string.device_group_read_error_supporting),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            OutlinedButton(
                onClick = onRetry,
                enabled = enabled,
                modifier = Modifier.testTag(UiTestTags.RETRY_DEVICES_BUTTON),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = Decorative)
                Spacer(modifier = Modifier.width(MaterialTheme.spacing.itemGap))
                Text(stringResource(Res.string.device_group_retry))
            }
        }
    }
}

@Composable
private fun LocalUnlinkedCard(
    enabled: Boolean,
    onCompleteLocalUnlink: () -> Unit,
) {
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
                text = stringResource(Res.string.device_group_local_unlinked_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = stringResource(Res.string.device_group_local_unlinked_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(
                onClick = onCompleteLocalUnlink,
                enabled = enabled,
                modifier = Modifier.testTag(UiTestTags.COMPLETE_LOCAL_UNLINK_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_complete_local_unlink))
            }
        }
    }
}

@Composable
private fun OutgoingPairingCard(
    phase: NewDevicePairingPhase,
    onOpen: () -> Unit,
) {
    val label = when (phase) {
        NewDevicePairingPhase.Idle -> return
        is NewDevicePairingPhase.WaitingForAnswer -> stringResource(Res.string.link_device_phase_waiting_for_answer)
        is NewDevicePairingPhase.Comparing -> stringResource(Res.string.device_group_outgoing_pairing)
        is NewDevicePairingPhase.WaitingForOtherDevice -> stringResource(Res.string.link_device_phase_waiting_for_other_device)
        is NewDevicePairingPhase.WaitingForWelcome -> stringResource(Res.string.link_device_phase_waiting_for_welcome)
        is NewDevicePairingPhase.FinishingFirstCommit -> stringResource(Res.string.link_device_phase_finishing_commit)
        is NewDevicePairingPhase.Linked -> stringResource(Res.string.link_device_phase_linked)
        is NewDevicePairingPhase.Ended -> stringResource(Res.string.device_group_outgoing_pairing)
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
            ) {
                Text(
                    text = stringResource(Res.string.device_group_outgoing_pairing),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Button(onClick = onOpen) {
                Text(stringResource(Res.string.link_device_resume_button))
            }
        }
    }
}

@Composable
private fun IncomingRequestCard(
    request: IncomingLinkRequestItem,
    enabled: Boolean,
    onReview: () -> Unit,
    onDecline: () -> Unit,
    onDismiss: () -> Unit,
) {
    val summary = when (val state = request.state) {
        IncomingLinkRequestState.Preparing -> stringResource(Res.string.link_device_phase_preparing)
        is IncomingLinkRequestState.Comparing -> stringResource(Res.string.device_group_pending_requests)
        IncomingLinkRequestState.CompetingRequests -> stringResource(Res.string.link_device_phase_competing_requests)
        is IncomingLinkRequestState.RateLimited -> stringResource(Res.string.link_device_phase_rate_limited)
        is IncomingLinkRequestState.WaitingForNewDeviceConfirm -> stringResource(Res.string.link_device_phase_waiting_new_confirm)
        IncomingLinkRequestState.WaitingForFirstCommit -> stringResource(Res.string.link_device_phase_waiting_first_commit)
        IncomingLinkRequestState.Linked -> stringResource(Res.string.link_device_phase_linked)
        is IncomingLinkRequestState.Ended -> when (state.reason) {
            DeviceLinkEndReason.DECLINED -> stringResource(Res.string.device_group_decline_request)
            else -> stringResource(Res.string.device_group_close)
        }
    }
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
                text = summary,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = request.sessionId.take(12),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                if (request.isLive) {
                    Button(
                        onClick = onReview,
                        enabled = enabled,
                    ) {
                        Text(stringResource(Res.string.device_group_review_request))
                    }
                    OutlinedButton(
                        onClick = onDecline,
                        enabled = enabled,
                    ) {
                        Text(stringResource(Res.string.device_group_decline_request))
                    }
                } else {
                    TextButton(
                        onClick = onDismiss,
                        enabled = enabled,
                    ) {
                        Text(stringResource(Res.string.device_group_close))
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRosterRowCard(
    device: LinkedDeviceItem,
    nowSeconds: Long,
    onClick: () -> Unit,
) {
    val statusText = when (device.status) {
        DeviceRosterStatus.ACTIVE -> stringResource(Res.string.device_group_status_linked)
        DeviceRosterStatus.INACTIVE -> stringResource(Res.string.device_group_status_inactive)
        DeviceRosterStatus.FINISHING_LINK -> stringResource(Res.string.device_group_status_finishing_link)
        DeviceRosterStatus.BEING_REMOVED -> stringResource(Res.string.device_group_status_removing)
        DeviceRosterStatus.MOVED -> stringResource(Res.string.device_group_status_moved)
    }
    val activityText = device.lastActiveAt?.let { last ->
        stringResource(Res.string.device_group_last_activity, formatRelativeTime(last, nowSeconds))
    } ?: stringResource(Res.string.device_group_linked_at, formatRelativeTime(device.linkedAt, nowSeconds))

    Card(
        onClick = onClick,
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
            Icon(
                imageVector = Icons.Default.Devices,
                contentDescription = Decorative,
                modifier = Modifier.size(MaterialTheme.spacing.space300),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
            ) {
                Text(
                    text = device.label,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(
                        Res.string.device_group_client_platform,
                        device.client,
                        device.platform,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = activityText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (device.keepWhileInactive) {
                    Text(
                        text = stringResource(Res.string.device_group_keep_inactive_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (device.holdsFrostShares) {
                    val count = device.frostCustodyRooms.size
                    val custodyText = if (count == 1) {
                        stringResource(Res.string.device_group_frost_custody_badge_one)
                    } else {
                        stringResource(Res.string.device_group_frost_custody_badge_many, count)
                    }
                    Text(
                        text = custodyText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.spacing.compactPadding,
                        vertical = MaterialTheme.spacing.relatedGap,
                    ),
                )
            }
        }
    }
}

@Composable
private fun DeviceDetailBottomSheet(
    device: LinkedDeviceItem,
    thisDeviceHoldsFrostShares: Boolean,
    supportsReasonedRemoval: Boolean,
    actionInProgress: Boolean,
    nowSeconds: Long,
    onRename: (String) -> Unit,
    onToggleKeepWhileInactive: (Boolean) -> Unit,
    onToggleBringHistory: (Boolean) -> Unit = {},
    onToggleAllowRemoteApproval: (allowed: Boolean, authTitle: String, authSubtitle: String) -> Unit = { _, _, _ -> },
    onRemoveConfirmed: (reason: DeviceUnlinkReason, authTitle: String, authSubtitle: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draftLabel by remember(device.slot, device.label) { mutableStateOf(device.label) }
    var showRemoveConfirmation by remember(device.slot) { mutableStateOf(false) }

    val labelChanged = draftLabel.trim().isNotEmpty() &&
        draftLabel.trim() != device.label &&
        draftLabel.trim().encodeToByteArray().size <= DeviceRosterV1.TEXT_MAX_BYTES

    val authRemoveTitle = stringResource(Res.string.device_auth_remove_title)
    val authRemoveSubtitle = stringResource(Res.string.device_auth_remove_subtitle, device.label)
    val authAllowRemoteTitle = stringResource(Res.string.device_auth_allow_remote_title)
    val authAllowRemoteSubtitle = stringResource(Res.string.device_auth_allow_remote_subtitle, device.label)

    ModalBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.device_group_device_details),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = stringResource(
                    Res.string.device_group_client_platform,
                    device.client,
                    device.platform,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    Res.string.device_group_linked_at,
                    formatRelativeTime(device.linkedAt, nowSeconds),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = draftLabel,
                onValueChange = { draftLabel = it },
                label = { Text(stringResource(Res.string.device_group_rename_label)) },
                singleLine = true,
                enabled = !actionInProgress && device.status != DeviceRosterStatus.BEING_REMOVED,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.DEVICE_RENAME_INPUT),
            )
            Button(
                onClick = { onRename(draftLabel) },
                enabled = !actionInProgress && labelChanged && device.status != DeviceRosterStatus.BEING_REMOVED,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(UiTestTags.DEVICE_RENAME_SAVE_BUTTON),
            ) {
                Text(stringResource(Res.string.device_group_rename_save))
            }

            Box(modifier = Modifier.testTag(UiTestTags.DEVICE_KEEP_INACTIVE_SWITCH)) {
                SwitchRow(
                    headline = stringResource(Res.string.device_group_keep_while_inactive),
                    supporting = stringResource(Res.string.device_group_keep_while_inactive_supporting),
                    checked = device.keepWhileInactive,
                    enabled = !actionInProgress &&
                        device.status != DeviceRosterStatus.BEING_REMOVED &&
                        device.status != DeviceRosterStatus.FINISHING_LINK,
                    onCheckedChange = onToggleKeepWhileInactive,
                )
            }

            Box(modifier = Modifier.testTag(UiTestTags.DEVICE_BRING_HISTORY_SWITCH)) {
                SwitchRow(
                    headline = stringResource(Res.string.device_group_bring_history),
                    supporting = stringResource(Res.string.device_group_bring_history_supporting),
                    checked = device.bringHistory,
                    enabled = !actionInProgress &&
                        device.status != DeviceRosterStatus.BEING_REMOVED &&
                        device.status != DeviceRosterStatus.FINISHING_LINK,
                    onCheckedChange = onToggleBringHistory,
                )
            }

            if (!device.isThisDevice && thisDeviceHoldsFrostShares && device.status == DeviceRosterStatus.ACTIVE) {
                Box(modifier = Modifier.testTag(UiTestTags.DEVICE_ALLOW_REMOTE_APPROVAL_SWITCH)) {
                    SwitchRow(
                        headline = stringResource(Res.string.device_group_allow_remote_approval_title),
                        supporting = stringResource(Res.string.device_group_allow_remote_approval_supporting),
                        checked = device.allowRemoteFrostApproval,
                        enabled = !actionInProgress,
                        onCheckedChange = { enabled ->
                            onToggleAllowRemoteApproval(enabled, authAllowRemoteTitle, authAllowRemoteSubtitle)
                        },
                    )
                }
            }

            if (device.canRemove) {
                OutlinedButton(
                    onClick = { showRemoveConfirmation = true },
                    enabled = !actionInProgress && (!device.holdsFrostShares || supportsReasonedRemoval),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(UiTestTags.DEVICE_REMOVE_BUTTON),
                ) {
                    Text(stringResource(Res.string.device_group_remove_device))
                }
            }
        }
    }

    if (showRemoveConfirmation) {
        if (!device.holdsFrostShares) {
            AlertDialog(
                onDismissRequest = { if (!actionInProgress) showRemoveConfirmation = false },
                title = {
                    Text(stringResource(Res.string.device_group_remove_confirm_title, device.label))
                },
                text = {
                    Text(stringResource(Res.string.device_group_remove_truthful_warning))
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showRemoveConfirmation = false
                            onRemoveConfirmed(DeviceUnlinkReason.THIN_DEVICE, authRemoveTitle, authRemoveSubtitle)
                        },
                        enabled = !actionInProgress,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.testTag(UiTestTags.DEVICE_REMOVE_CONFIRM_BUTTON),
                    ) {
                        Text(stringResource(Res.string.device_group_remove_confirm_action))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showRemoveConfirmation = false },
                        enabled = !actionInProgress,
                    ) {
                        Text(stringResource(Res.string.device_group_cancel))
                    }
                },
            )
        } else {
            val roomNames = device.frostCustodyRooms.joinToString(", ") { it.roomName }
            val custodianWarning = if (device.frostCustodyRooms.size == 1) {
                stringResource(Res.string.device_group_remove_custodian_warning_one, device.label, roomNames)
            } else {
                stringResource(
                    Res.string.device_group_remove_custodian_warning_many,
                    device.label,
                    device.frostCustodyRooms.size,
                    roomNames,
                )
            }
            AlertDialog(
                onDismissRequest = { if (!actionInProgress) showRemoveConfirmation = false },
                title = {
                    Text(stringResource(Res.string.device_group_remove_confirm_title, device.label))
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                        Text(text = custodianWarning, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(
                            onClick = {
                                showRemoveConfirmation = false
                                onRemoveConfirmed(
                                    DeviceUnlinkReason.RETIRED_AND_WIPED,
                                    authRemoveTitle,
                                    authRemoveSubtitle,
                                )
                            },
                            enabled = !actionInProgress,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(UiTestTags.DEVICE_REMOVE_RETIRED_BUTTON),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                            ) {
                                Text(
                                    text = stringResource(Res.string.device_group_remove_path_retired_title),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Text(
                                    text = stringResource(Res.string.device_group_remove_path_retired_supporting),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        Button(
                            onClick = {
                                showRemoveConfirmation = false
                                onRemoveConfirmed(
                                    DeviceUnlinkReason.LOST_OR_COMPROMISED,
                                    authRemoveTitle,
                                    authRemoveSubtitle,
                                )
                            },
                            enabled = !actionInProgress,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(UiTestTags.DEVICE_REMOVE_COMPROMISED_BUTTON),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                            ) {
                                Text(
                                    text = stringResource(Res.string.device_group_remove_path_compromised_title),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Text(
                                    text = stringResource(Res.string.device_group_remove_path_compromised_supporting),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(
                        onClick = { showRemoveConfirmation = false },
                        enabled = !actionInProgress,
                    ) {
                        Text(stringResource(Res.string.device_group_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun ShareRotationQueueCard(
    obligations: List<FrostShareRotationObligation>,
    enabled: Boolean,
    onRotateRoomShares: (chatRoomId: String) -> Unit,
    onDismissReminder: (dkgSessionId: String) -> Unit,
) {
    val hasUrgent = obligations.any { it.urgency == FrostRotationUrgency.URGENT_COMPROMISED }
    val containerColor = if (hasUrgent) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val textColor = if (hasUrgent) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiTestTags.DEVICE_SHARE_ROTATION_QUEUE_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.device_share_rotation_queue_title),
                style = MaterialTheme.typography.titleMedium,
                color = textColor,
            )
            obligations.forEach { obligation ->
                val isUrgent = obligation.urgency == FrostRotationUrgency.URGENT_COMPROMISED
                val body = if (isUrgent) {
                    stringResource(
                        Res.string.device_share_rotation_urgent_body,
                        obligation.removedDeviceLabel,
                        obligation.roomName,
                    )
                } else {
                    stringResource(
                        Res.string.device_share_rotation_retired_body,
                        obligation.removedDeviceLabel,
                        obligation.roomName,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                        Button(
                            onClick = { onRotateRoomShares(obligation.chatRoomId) },
                            enabled = enabled,
                            colors = if (isUrgent) {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                )
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                            modifier = Modifier.testTag(UiTestTags.deviceRotateRoomSharesButton(obligation.chatRoomId)),
                        ) {
                            Text(
                                text = if (isUrgent) {
                                    stringResource(Res.string.device_share_rotation_rotate_now)
                                } else {
                                    stringResource(Res.string.device_share_rotation_rotate_optional)
                                },
                            )
                        }
                        if (!isUrgent) {
                            TextButton(
                                onClick = { onDismissReminder(obligation.dkgSessionId) },
                                enabled = enabled,
                                modifier = Modifier.testTag(
                                    UiTestTags.deviceDismissRotationButton(obligation.dkgSessionId),
                                ),
                            ) {
                                Text(stringResource(Res.string.device_share_rotation_dismiss))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingAnchorRemoteSigningCard(
    items: List<PendingAnchorRemoteSigningItem>,
    enabled: Boolean,
    onReviewProposal: (chatRoomId: String, sessionId: String) -> Unit,
    onReject: (requestId: HexKey) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiTestTags.DEVICE_PENDING_REMOTE_SIGNING_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.device_remote_signing_pending_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = stringResource(Res.string.device_remote_signing_inspect_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            items.forEach { item ->
                val summary = when (item.decision) {
                    RemoteFrostSigningDecision.APPROVE -> stringResource(
                        Res.string.device_remote_signing_pending_approve,
                        item.senderLabel,
                        item.roomName,
                        item.itemCount,
                    )
                    RemoteFrostSigningDecision.DECLINE -> stringResource(
                        Res.string.device_remote_signing_pending_decline,
                        item.senderLabel,
                        item.roomName,
                        item.itemCount,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                        Button(
                            onClick = { onReviewProposal(item.chatRoomId, item.sessionId) },
                            enabled = enabled,
                            modifier = Modifier.testTag(UiTestTags.deviceReviewRemoteSigningButton(item.requestId)),
                        ) {
                            Text(stringResource(Res.string.device_remote_signing_review_proposal))
                        }
                        OutlinedButton(
                            onClick = { onReject(item.requestId) },
                            enabled = enabled,
                            modifier = Modifier.testTag(UiTestTags.deviceRejectRemoteSigningButton(item.requestId)),
                        ) {
                            Text(stringResource(Res.string.device_remote_signing_reject))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OutboundRemoteSigningCard(
    items: List<RemoteSigningRequestItem>,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiTestTags.DEVICE_OUTBOUND_REMOTE_SIGNING_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(Res.string.device_remote_signing_outbound_title),
                style = MaterialTheme.typography.titleMedium,
            )
            items.forEach { item ->
                val statusText = when (item.status) {
                    RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR ->
                        stringResource(Res.string.device_remote_signing_status_sent, item.targetDeviceLabel)
                    RemoteFrostSigningStatus.ANCHOR_OFFLINE ->
                        stringResource(Res.string.device_remote_signing_status_offline, item.targetDeviceLabel)
                    RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION ->
                        stringResource(Res.string.device_remote_signing_status_awaiting_confirm, item.targetDeviceLabel)
                    RemoteFrostSigningStatus.EXECUTED_APPROVED ->
                        stringResource(Res.string.device_remote_signing_status_approved, item.targetDeviceLabel)
                    RemoteFrostSigningStatus.EXECUTED_DECLINED ->
                        stringResource(Res.string.device_remote_signing_status_declined, item.targetDeviceLabel)
                    RemoteFrostSigningStatus.EXPIRED ->
                        stringResource(Res.string.device_remote_signing_status_expired, item.targetDeviceLabel)
                    else ->
                        stringResource(Res.string.device_remote_signing_status_rejected, item.targetDeviceLabel)
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ChatSyncSummaryCard(
    summary: DeviceChatSyncSummary,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiTestTags.DEVICE_CHAT_SYNC_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(Res.string.device_chat_sync_title),
                style = MaterialTheme.typography.titleMedium,
            )
            val syncedText = when (summary.syncedChatCount) {
                0 -> stringResource(Res.string.device_chat_sync_synced_zero)
                1 -> stringResource(Res.string.device_chat_sync_synced_one)
                else -> stringResource(Res.string.device_chat_sync_synced_many, summary.syncedChatCount)
            }
            Text(
                text = syncedText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val remaining = summary.remainingExpectedChats
            if (remaining != null && remaining > 0L) {
                val remainingText = if (remaining == 1L) {
                    stringResource(Res.string.device_chat_sync_remaining_one)
                } else {
                    stringResource(
                        Res.string.device_chat_sync_remaining_many,
                        remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    )
                }
                Text(
                    text = remainingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (summary.unsyncedChats.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.device_chat_sync_unsynced_header),
                    style = MaterialTheme.typography.labelLarge,
                )
                summary.unsyncedChats.forEach { item ->
                    val displayName = if (item.isNotesToSelf && item.name.isBlank()) {
                        stringResource(Res.string.notes_to_self)
                    } else {
                        item.name
                    }
                    val reasonText = when (item.reason) {
                        UnsyncedChatReason.LEGACY_PROFILE ->
                            stringResource(Res.string.device_chat_sync_reason_legacy, displayName)
                        UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED ->
                            stringResource(Res.string.device_chat_sync_reason_not_enabled, displayName)
                        UnsyncedChatReason.CLOSED_OR_LEFT ->
                            stringResource(Res.string.device_chat_sync_reason_closed, displayName)
                        UnsyncedChatReason.NON_MLS_NIP17 ->
                            stringResource(Res.string.device_chat_sync_reason_nip17, displayName)
                    }
                    Text(
                        text = reasonText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun HistorySyncStatusCard(
    historyStatus: DeviceGroupHistoryStatus,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    val containerColor = if (historyStatus.hasRecoveryError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val titleColor = if (historyStatus.hasRecoveryError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val bodyColor = if (historyStatus.hasRecoveryError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(Res.string.device_history_sync_title),
                style = MaterialTheme.typography.titleMedium,
                color = titleColor,
            )

            if (historyStatus.hasRecoveryError) {
                Text(
                    text = stringResource(Res.string.device_history_sync_recovery_error),
                    style = MaterialTheme.typography.bodyMedium,
                    color = bodyColor,
                )
                TextButton(
                    onClick = onRetry,
                    enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.testTag(UiTestTags.DEVICE_HISTORY_SYNC_RETRY_BUTTON),
                ) {
                    Text(stringResource(Res.string.device_group_retry))
                }
            }

            if (historyStatus.isSyncing) {
                Text(
                    text = stringResource(Res.string.device_history_sync_in_progress),
                    style = MaterialTheme.typography.bodyMedium,
                    color = bodyColor,
                )
                if (historyStatus.owedHistoryCount > 0) {
                    val owedText = if (historyStatus.owedHistoryCount == 1) {
                        stringResource(Res.string.device_history_sync_owed_one)
                    } else {
                        stringResource(Res.string.device_history_sync_owed_many, historyStatus.owedHistoryCount)
                    }
                    Text(
                        text = owedText,
                        style = MaterialTheme.typography.bodySmall,
                        color = bodyColor,
                    )
                }
                if (historyStatus.pendingOutboundDeliveryCount > 0) {
                    val outboundText = if (historyStatus.pendingOutboundDeliveryCount == 1) {
                        stringResource(Res.string.device_history_sync_outbound_one)
                    } else {
                        stringResource(
                            Res.string.device_history_sync_outbound_many,
                            historyStatus.pendingOutboundDeliveryCount,
                        )
                    }
                    Text(
                        text = outboundText,
                        style = MaterialTheme.typography.bodySmall,
                        color = bodyColor,
                    )
                }
                if (historyStatus.keptDeliveryCount > 0) {
                    val keptText = if (historyStatus.keptDeliveryCount == 1) {
                        stringResource(Res.string.device_history_sync_kept_one)
                    } else {
                        stringResource(Res.string.device_history_sync_kept_many, historyStatus.keptDeliveryCount)
                    }
                    Text(
                        text = keptText,
                        style = MaterialTheme.typography.bodySmall,
                        color = bodyColor,
                    )
                }
            }

            if (historyStatus.hasIncompleteHistory) {
                val incompleteCount = historyStatus.incompleteHistoryChatIds.size
                val incompleteText = if (incompleteCount == 1) {
                    stringResource(Res.string.device_history_sync_incomplete_one)
                } else {
                    stringResource(Res.string.device_history_sync_incomplete_many, incompleteCount)
                }
                Text(
                    text = incompleteText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = bodyColor,
                )
                Text(
                    text = stringResource(Res.string.device_history_sync_incomplete_supporting),
                    style = MaterialTheme.typography.bodySmall,
                    color = bodyColor,
                )
            }

            if (!historyStatus.isSyncing && !historyStatus.hasIncompleteHistory && !historyStatus.hasRecoveryError) {
                Text(
                    text = stringResource(Res.string.device_history_sync_idle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = bodyColor,
                )
            }
        }
    }
}

@Composable
private fun formatRelativeTime(timestampSeconds: Long, nowSeconds: Long): String {
    val diff = (nowSeconds - timestampSeconds).coerceAtLeast(0L)
    return when {
        diff < 60L -> stringResource(Res.string.device_group_time_just_now)
        diff < 3600L -> stringResource(Res.string.device_group_time_minutes_ago, (diff / 60L).toInt())
        diff < 86_400L -> stringResource(Res.string.device_group_time_hours_ago, (diff / 3600L).toInt())
        else -> stringResource(Res.string.device_group_time_days_ago, (diff / 86_400L).toInt())
    }
}
