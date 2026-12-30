package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.abandon
import mobi.giza.compose.resources.abandon_rotation
import mobi.giza.compose.resources.abandon_rotation_body
import mobi.giza.compose.resources.abandon_rotation_question
import mobi.giza.compose.resources.approve
import mobi.giza.compose.resources.ask_the_group_to_sign_the_new_shares
import mobi.giza.compose.resources.ask_to_be_brought_back
import mobi.giza.compose.resources.ceremony_handled_on_another_device
import mobi.giza.compose.resources.ceremony_handled_on_device
import mobi.giza.compose.resources.group_shares_title
import mobi.giza.compose.resources.key_state_requested
import mobi.giza.compose.resources.not_now
import mobi.giza.compose.resources.pending_repair_help
import mobi.giza.compose.resources.pending_rotation_commits
import mobi.giza.compose.resources.pending_rotation_deal
import mobi.giza.compose.resources.pending_rotation_everyone
import mobi.giza.compose.resources.pending_rotation_without
import mobi.giza.compose.resources.rotate_shares
import mobi.giza.compose.resources.rotate_shares_confirm_title
import mobi.giza.compose.resources.rotation_abandon_explainer
import mobi.giza.compose.resources.rotation_cannot_start
import mobi.giza.compose.resources.rotation_ended
import mobi.giza.compose.resources.rotation_held_admin_change
import mobi.giza.compose.resources.rotation_held_awaiting_signatures
import mobi.giza.compose.resources.rotation_held_behind
import mobi.giza.compose.resources.rotation_held_enrolling
import mobi.giza.compose.resources.rotation_held_running
import mobi.giza.compose.resources.rotation_left_out_for_good
import mobi.giza.compose.resources.rotation_left_out_until_brought_back
import mobi.giza.compose.resources.rotation_no_key
import mobi.giza.compose.resources.rotation_proposing_is_taking_part
import mobi.giza.compose.resources.rotation_running
import mobi.giza.compose.resources.rotation_step_dealing
import mobi.giza.compose.resources.rotation_step_signing
import mobi.giza.compose.resources.rotation_step_storing
import mobi.giza.compose.resources.rotation_taking_away
import mobi.giza.compose.resources.rotation_taking_part
import mobi.giza.compose.resources.rotation_withheld_for_good
import mobi.giza.compose.resources.rotation_withheld_until_back
import mobi.giza.compose.resources.see_the_proposal
import mobi.giza.compose.resources.share_generation
import mobi.giza.compose.resources.share_rotation_requested
import mobi.giza.compose.resources.share_standing_live
import mobi.giza.compose.resources.share_standing_retired
import mobi.giza.compose.resources.share_standing_stale
import mobi.giza.compose.resources.share_standing_you
import mobi.giza.compose.resources.shares
import mobi.giza.compose.resources.shares_action_sent
import mobi.giza.compose.resources.shares_handled_on_another_device
import mobi.giza.compose.resources.shares_handled_on_device
import mobi.giza.compose.resources.shares_rotation_caveat
import mobi.giza.compose.resources.waiting_on_s_since_s
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.breakpoint
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ChatRoomDetailViewModel
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.repository.model.RotationPreview
import mobi.giza.compose.repository.model.SharesSummary
import org.jetbrains.compose.resources.stringResource

/**
 * Dedicated screen for managing a governed group's FROST key shares,
 * rotations, and repair requests.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupSharesScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    initialChatRoomDetailUIState: ChatRoomDetailUIState = ChatRoomDetailUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val chatRoomDetailViewModel: ChatRoomDetailViewModel = viewModel(
        factory = ChatRoomDetailViewModel.factory(
            chatRoomId = chatRoomId,
            relayHint = relayHint,
            initialChatRoomDetailUIState = initialChatRoomDetailUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            activeUserPublicKey = activeUserPublicKey,
        )
    )

    val notify = rememberNotifier(rememberCoroutineScope())
    val rotationRequested = stringResource(Res.string.share_rotation_requested)
    val sharesActionSent = stringResource(Res.string.shares_action_sent)
    val noKeyToRotate = stringResource(Res.string.rotation_no_key)
    val keyStateRequested = stringResource(Res.string.key_state_requested)

    var abandoningRotation by remember { mutableStateOf<String?>(null) }
    abandoningRotation?.let { sessionId ->
        AlertDialog(
            onDismissRequest = { abandoningRotation = null },
            title = { Text(stringResource(Res.string.abandon_rotation_question)) },
            text = { Text(stringResource(Res.string.abandon_rotation_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        abandoningRotation = null
                        (chatRoomDetailViewModel.chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded)?.let { loaded ->
                            chatRoomDetailViewModel.abandonRotation(loaded.localChatRoom, sessionId) { failure ->
                                notify(failure ?: sharesActionSent)
                            }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(Res.string.abandon_rotation))
                }
            },
            dismissButton = {
                TextButton(onClick = { abandoningRotation = null }) {
                    Text(stringResource(Res.string.not_now))
                }
            },
        )
    }

    chatRoomDetailViewModel.rotationProposal?.let { proposal ->
        AlertDialog(
            onDismissRequest = { chatRoomDetailViewModel.dismissRotationProposal() },
            title = { Text(stringResource(Res.string.rotate_shares_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(stringResource(Res.string.shares_rotation_caveat))
                    Text(stringResource(Res.string.rotation_taking_part, proposal.preview.takingPart.joinToString(", ")))
                    RotationLeftOut(proposal.preview)
                    val refusal = proposal.preview.refusal
                    if (refusal != null) {
                        Text(stringResource(Res.string.rotation_cannot_start, refusal), color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(stringResource(Res.string.rotation_proposing_is_taking_part))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = proposal.preview.refusal == null,
                    onClick = {
                        chatRoomDetailViewModel.rotateShares(proposal) { failure ->
                            notify(failure ?: rotationRequested)
                        }
                    }
                ) {
                    Text(stringResource(Res.string.rotate_shares))
                }
            },
            dismissButton = {
                TextButton(onClick = { chatRoomDetailViewModel.dismissRotationProposal() }) {
                    Text(stringResource(Res.string.not_now))
                }
            },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.group_shares_title)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        }
    ) { innerPadding ->
        ScreenStateTransition(chatRoomDetailViewModel.chatRoomDetailUIState) { uiState ->
            when (uiState) {
                is ChatRoomDetailUIState.Error -> {
                    Box(
                        modifier = Modifier.padding(innerPadding).fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(uiState.message)
                    }
                }
                ChatRoomDetailUIState.Loading -> {
                    Box(
                        modifier = Modifier.padding(innerPadding).fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        LoadingDataIndicator(fillScreen = false)
                    }
                }
                is ChatRoomDetailUIState.Loaded -> {
                    val shares = uiState.shares
                    if (shares == null) {
                        Box(
                            modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize().padding(MaterialTheme.spacing.space250),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = noKeyToRotate,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        val actionPending = chatRoomDetailViewModel.isActionPending.value
                        val onAbandonPending: (String) -> Unit = { sessionId ->
                            chatRoomDetailViewModel.abandonRotation(uiState.localChatRoom, sessionId) { failure ->
                                notify(failure ?: sharesActionSent)
                            }
                        }
                        val onApprovePending: (SharesSummary.PendingApproval) -> Unit = { approval ->
                            chatRoomDetailViewModel.approveShares(uiState.localChatRoom, approval) { failure ->
                                notify(failure ?: sharesActionSent)
                            }
                        }
                        val onRotate: () -> Unit = {
                            chatRoomDetailViewModel.previewRotation(uiState.localChatRoom) {
                                notify(noKeyToRotate)
                            }
                        }
                        val onProposeKeyState: () -> Unit = {
                            chatRoomDetailViewModel.proposeKeyState(uiState.localChatRoom) { failure ->
                                notify(failure ?: keyStateRequested)
                            }
                        }
                        val onSeeProposal: () -> Unit = {
                            onNavigateToRoute.invoke(
                                ProposalListRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                )
                            )
                        }
                        val onAskRepair: () -> Unit = {
                            chatRoomDetailViewModel.askToBeRepaired(uiState.localChatRoom) { failure ->
                                notify(failure ?: sharesActionSent)
                            }
                        }

                        if (MaterialTheme.breakpoint.isAtLeast(Breakpoint.Expanded)) {
                            Box(
                                modifier = Modifier
                                    .padding(innerPadding)
                                    .fillMaxSize()
                                    .wrapContentWidth(Alignment.CenterHorizontally)
                                    .widthIn(max = 1200.dp)
                                    .padding(horizontal = MaterialTheme.spacing.space300)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space300),
                                ) {
                                    LazyColumn(
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space250),
                                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150),
                                    ) {
                                        item(key = "generation") {
                                            SharesGenerationCard(shares = shares)
                                        }
                                        if (shares.isPassiveDevice) {
                                            item(key = "passive-device-notice") {
                                                PassiveSharesDeviceNotice(leaderLabel = shares.handledOnDeviceLabel)
                                            }
                                        }
                                        shares.running?.let { running ->
                                            item(key = "rotation-running") {
                                                RotationRunningCard(
                                                    running = running,
                                                    onAbandon = { abandoningRotation = running.sessionId },
                                                )
                                            }
                                        }
                                        if (shares.running == null) {
                                            shares.lastFailure?.let { reason ->
                                                item(key = "rotation-ended") {
                                                    RotationEndedNotice(reason = reason)
                                                }
                                            }
                                        }
                                        items(
                                            items = shares.pending,
                                            key = { approval -> "pending-${approval.sessionId}-${approval.kind}" },
                                        ) { approval ->
                                            PendingShareApprovalCard(
                                                approval = approval,
                                                actionPending = actionPending,
                                                onAbandon = { onAbandonPending(approval.sessionId) },
                                                onApprove = { onApprovePending(approval) },
                                            )
                                        }
                                        if (shares.rotation != SharesSummary.Rotation.Unavailable || shares.canAskToBeRepaired) {
                                            item(key = "rotation-controls") {
                                                RotationControlsCard(
                                                    shares = shares,
                                                    actionPending = actionPending,
                                                    onRotate = onRotate,
                                                    onProposeKeyState = onProposeKeyState,
                                                    onSeeProposal = onSeeProposal,
                                                    onAskRepair = onAskRepair,
                                                )
                                            }
                                        }
                                    }

                                    LazyColumn(
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space250),
                                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                    ) {
                                        item(key = "holders-header") {
                                            Text(
                                                text = stringResource(Res.string.shares),
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        item(key = "holders-card") {
                                            ShareMembersCard(members = shares.members)
                                        }
                                    }
                                }
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .padding(innerPadding)
                                    .readableContent()
                                    .fillMaxSize()
                                    .padding(horizontal = MaterialTheme.spacing.space250),
                                contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space250),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150),
                            ) {
                                item(key = "generation") {
                                    SharesGenerationCard(shares = shares)
                                }
                                if (shares.isPassiveDevice) {
                                    item(key = "passive-device-notice") {
                                        PassiveSharesDeviceNotice(leaderLabel = shares.handledOnDeviceLabel)
                                    }
                                }
                                shares.running?.let { running ->
                                    item(key = "rotation-running") {
                                        RotationRunningCard(
                                            running = running,
                                            onAbandon = { abandoningRotation = running.sessionId },
                                        )
                                    }
                                }
                                if (shares.running == null) {
                                    shares.lastFailure?.let { reason ->
                                        item(key = "rotation-ended") {
                                            RotationEndedNotice(reason = reason)
                                        }
                                    }
                                }
                                items(
                                    items = shares.pending,
                                    key = { approval -> "pending-${approval.sessionId}-${approval.kind}" },
                                ) { approval ->
                                    PendingShareApprovalCard(
                                        approval = approval,
                                        actionPending = actionPending,
                                        onAbandon = { onAbandonPending(approval.sessionId) },
                                        onApprove = { onApprovePending(approval) },
                                    )
                                }
                                item(key = "holders-header") {
                                    Text(
                                        text = stringResource(Res.string.shares),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                item(key = "holders-card") {
                                    ShareMembersCard(members = shares.members)
                                }
                                if (shares.rotation != SharesSummary.Rotation.Unavailable || shares.canAskToBeRepaired) {
                                    item(key = "rotation-controls") {
                                        RotationControlsCard(
                                            shares = shares,
                                            actionPending = actionPending,
                                            onRotate = onRotate,
                                            onProposeKeyState = onProposeKeyState,
                                            onSeeProposal = onSeeProposal,
                                            onAskRepair = onAskRepair,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(true) {
        if (initialChatRoomDetailUIState == ChatRoomDetailUIState.Loading) {
            chatRoomDetailViewModel.initiateChatRoomDetail()
        }
    }
}

@Composable
private fun PassiveSharesDeviceNotice(leaderLabel: String?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
        ) {
            Text(
                text = leaderLabel?.takeIf { it.isNotBlank() }?.let {
                    stringResource(Res.string.ceremony_handled_on_device, it)
                } ?: stringResource(Res.string.ceremony_handled_on_another_device),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = leaderLabel?.takeIf { it.isNotBlank() }?.let {
                    stringResource(Res.string.shares_handled_on_device, it)
                } ?: stringResource(Res.string.shares_handled_on_another_device),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun SharesGenerationCard(shares: SharesSummary) {
    val liveCount = shares.members.count { it.standing == ShareStanding.LIVE }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
        ) {
            Text(
                text = stringResource(Res.string.share_generation, shares.generation),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "${liveCount} of ${shares.members.size} live",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ShareMembersCard(members: List<SharesSummary.Member>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            members.forEachIndexed { index, member ->
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = {
                        Text(if (member.isSelf) stringResource(Res.string.share_standing_you, member.name) else member.name)
                    },
                    supportingContent = {
                        Text(
                            stringResource(
                                when (member.standing) {
                                    ShareStanding.LIVE -> Res.string.share_standing_live
                                    ShareStanding.STALE -> Res.string.share_standing_stale
                                    ShareStanding.RETIRED -> Res.string.share_standing_retired
                                }
                            )
                        )
                    },
                )
                if (index < members.lastIndex) {
                    HorizontalDivider(modifier = Modifier.padding(horizontal = MaterialTheme.spacing.containerPadding))
                }
            }
        }
    }
}

@Composable
private fun RotationEndedNotice(reason: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Text(
            text = stringResource(Res.string.rotation_ended, reason),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
        )
    }
}

@Composable
private fun RotationControlsCard(
    shares: SharesSummary,
    actionPending: Boolean,
    onRotate: () -> Unit,
    onProposeKeyState: () -> Unit,
    onSeeProposal: () -> Unit,
    onAskRepair: () -> Unit,
) {
    val rotation = shares.rotation
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(Res.string.shares_rotation_caveat),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (rotation != SharesSummary.Rotation.Unavailable) {
                FilledTonalButton(
                    enabled = rotation == SharesSummary.Rotation.Available && !actionPending,
                    onClick = onRotate,
                ) {
                    Text(stringResource(Res.string.rotate_shares))
                }
            }
            if (rotation is SharesSummary.Rotation.Held) {
                Text(
                    text = when (rotation.reason) {
                        SharesSummary.Rotation.Reason.ROTATION_RUNNING -> stringResource(Res.string.rotation_held_running)
                        SharesSummary.Rotation.Reason.AWAITING_SIGNATURES -> stringResource(Res.string.rotation_held_awaiting_signatures)
                        SharesSummary.Rotation.Reason.BEHIND -> stringResource(Res.string.rotation_held_behind)
                        SharesSummary.Rotation.Reason.ADMIN_CHANGE -> stringResource(Res.string.rotation_held_admin_change)
                        SharesSummary.Rotation.Reason.ENROLLING -> stringResource(Res.string.rotation_held_enrolling, rotation.who.orEmpty())
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (rotation.canAskForSignature) {
                    TextButton(
                        enabled = !actionPending,
                        onClick = onProposeKeyState,
                    ) {
                        Text(stringResource(Res.string.ask_the_group_to_sign_the_new_shares))
                    }
                } else if (rotation.reason == SharesSummary.Rotation.Reason.AWAITING_SIGNATURES) {
                    TextButton(onClick = onSeeProposal) {
                        Text(stringResource(Res.string.see_the_proposal))
                    }
                }
            }
            if (shares.canAskToBeRepaired) {
                TextButton(
                    enabled = !actionPending,
                    onClick = onAskRepair,
                ) {
                    Text(stringResource(Res.string.ask_to_be_brought_back))
                }
            }
        }
    }
}

@Composable
internal fun PendingShareApprovalCard(
    approval: SharesSummary.PendingApproval,
    actionPending: Boolean,
    onAbandon: () -> Unit,
    onApprove: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(
                    when (approval.kind) {
                        SharesSummary.PendingApproval.Kind.REFRESH_DEAL -> Res.string.pending_rotation_deal
                        SharesSummary.PendingApproval.Kind.REPAIR_HELP -> Res.string.pending_repair_help
                    }
                ),
                style = MaterialTheme.typography.titleSmall,
            )
            if (approval.kind == SharesSummary.PendingApproval.Kind.REFRESH_DEAL) {
                RotationTakingPart(approval.withheld)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (approval.kind != SharesSummary.PendingApproval.Kind.REPAIR_HELP) {
                    TextButton(
                        enabled = !actionPending,
                        onClick = onAbandon,
                    ) {
                        Text(stringResource(Res.string.abandon))
                    }
                }
                FilledTonalButton(
                    enabled = !actionPending,
                    onClick = onApprove,
                ) {
                    Text(stringResource(Res.string.approve))
                }
            }
        }
    }
}

/** Who a rotation leaves out, a line per standing, nothing when it leaves out nobody. */
@Composable
internal fun RotationLeftOut(preview: RotationPreview) {
    if (preview.untilBroughtBack.isNotEmpty()) {
        Text(stringResource(Res.string.rotation_left_out_until_brought_back, preview.untilBroughtBack.joinToString(", ")))
    }
    if (preview.forGood.isNotEmpty()) {
        Text(stringResource(Res.string.rotation_left_out_for_good, preview.forGood.joinToString(", ")))
    }
}

/** What taking part in a rotation agrees to: who it leaves out, and that nothing more will be asked. */
@Composable
internal fun RotationTakingPart(withheld: List<SharesSummary.Withheld>) {
    val leftOut = withheld.map { entry ->
        stringResource(
            if (entry.standing == ShareStanding.RETIRED) Res.string.rotation_withheld_for_good else Res.string.rotation_withheld_until_back,
            entry.name
        )
    }
    Column {
        Text(
            if (leftOut.isEmpty()) stringResource(Res.string.pending_rotation_everyone)
            else stringResource(Res.string.pending_rotation_without, leftOut.joinToString(", ")),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = stringResource(Res.string.pending_rotation_commits),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * A rotation past its one approval: the step it is on, who it waits on and since
 * when, and abandon for a member taking part. Shown whether or not it has
 * stalled -- unlike a ceremony, a rotation has no screen of its own to show it.
 */
@Composable
internal fun RotationRunningCard(running: SharesSummary.Running, onAbandon: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)
        ) {
            Text(stringResource(Res.string.rotation_running), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(
                    when (running.step) {
                        SharesSummary.Running.Step.DEALING -> Res.string.rotation_step_dealing
                        SharesSummary.Running.Step.STORING -> Res.string.rotation_step_storing
                        SharesSummary.Running.Step.SIGNING -> Res.string.rotation_step_signing
                    }
                ),
                style = MaterialTheme.typography.bodyMedium
            )
            if (running.takingAway.isNotEmpty()) {
                Text(
                    stringResource(Res.string.rotation_taking_away, running.takingAway.values.sorted().joinToString(", ")),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (running.waitingOn.isNotEmpty()) {
                Text(
                    stringResource(Res.string.waiting_on_s_since_s, running.waitingOn.joinToString(", "), running.since.toFormattedTimeAndDateString()),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (running.canAbandon) {
                Text(stringResource(Res.string.rotation_abandon_explainer), style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    onClick = onAbandon,
                    modifier = Modifier.align(Alignment.End),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(Res.string.abandon_rotation))
                }
            }
        }
    }
}
