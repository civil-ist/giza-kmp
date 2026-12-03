package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.agent_approval_allow_always
import mobi.giza.compose.resources.agent_approval_allow_session
import mobi.giza.compose.resources.agent_approval_approve_once
import mobi.giza.compose.resources.agent_approval_command_copied
import mobi.giza.compose.resources.agent_approval_copy_command
import mobi.giza.compose.resources.agent_approval_decided_by
import mobi.giza.compose.resources.agent_approval_deny
import mobi.giza.compose.resources.agent_approval_open_thread
import mobi.giza.compose.resources.agent_approval_pending_more
import mobi.giza.compose.resources.agent_approval_pending_title
import mobi.giza.compose.resources.agent_approval_timed_out
import mobi.giza.compose.resources.agent_approval_view
import mobi.giza.compose.resources.agent_approval_wants_to_run
import mobi.giza.compose.resources.you
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Interactive Material 3 card for an agent command approval prompt (`TYPE_AGENT_APPROVAL`).
 *
 * Displays the requesting agent, full verbatim command (never truncated), reason, and
 * choice buttons strictly matching `request.allowedChoices`. Automatically transitions to a
 * settled or timed-out status row once answered or expired.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentApprovalCard(
    localChatMessage: LocalChatMessage,
    request: AgentApprovals.ApprovalRequest,
    resolution: AgentApprovals.ApprovalResolution,
    onDecide: (AgentApprovals.ApprovalChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = LocalSnackbarHostState.current
    val coroutineScope = rememberCoroutineScope()
    val copiedLabel = stringResource(Res.string.agent_approval_command_copied)

    val agentName = localChatMessage.profile?.humanReadableNameOrPubkey()
        ?: localChatMessage.chatMessage.senderPublicKey.shortened()
    val agentColor = ProfileColor.fromPublicKey(localChatMessage.chatMessage.senderPublicKey)
    var submitting by remember(request.requestId) { mutableStateOf(false) }

    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.spacing.space150),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = Decorative,
                    tint = if (resolution is AgentApprovals.ApprovalResolution.Pending) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        Text(
                            text = agentName,
                            style = MaterialTheme.typography.titleSmall,
                            color = agentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(Res.string.agent_approval_wants_to_run),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (request.reason.isNotBlank()) {
                        Text(
                            text = request.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = request.shortId,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            horizontal = MaterialTheme.spacing.space75,
                            vertical = MaterialTheme.spacing.space25,
                        ),
                    )
                }
                IconButton(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(request.command))
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(copiedLabel)
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = stringResource(Res.string.agent_approval_copy_command),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Full command shown verbatim inside a scrollable monospace container.
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                SelectionContainer {
                    Text(
                        text = request.command,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.space125),
                    )
                }
            }

            when (resolution) {
                AgentApprovals.ApprovalResolution.Pending -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        for (choice in request.allowedChoices) {
                            when (choice) {
                                AgentApprovals.ApprovalChoice.ONCE -> {
                                    FilledTonalButton(
                                        enabled = !submitting,
                                        onClick = {
                                            submitting = true
                                            onDecide(choice)
                                        },
                                    ) {
                                        Text(stringResource(Res.string.agent_approval_approve_once))
                                    }
                                }
                                AgentApprovals.ApprovalChoice.SESSION -> {
                                    OutlinedButton(
                                        enabled = !submitting,
                                        onClick = {
                                            submitting = true
                                            onDecide(choice)
                                        },
                                    ) {
                                        Text(stringResource(Res.string.agent_approval_allow_session))
                                    }
                                }
                                AgentApprovals.ApprovalChoice.ALWAYS -> {
                                    OutlinedButton(
                                        enabled = !submitting,
                                        onClick = {
                                            submitting = true
                                            onDecide(choice)
                                        },
                                    ) {
                                        Text(stringResource(Res.string.agent_approval_allow_always))
                                    }
                                }
                                AgentApprovals.ApprovalChoice.DENY -> {
                                    OutlinedButton(
                                        enabled = !submitting,
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error,
                                        ),
                                        onClick = {
                                            submitting = true
                                            onDecide(choice)
                                        },
                                    ) {
                                        Text(stringResource(Res.string.agent_approval_deny))
                                    }
                                }
                            }
                        }
                    }
                }
                is AgentApprovals.ApprovalResolution.Decided -> {
                    val isDenied = resolution.choice == AgentApprovals.ApprovalChoice.DENY
                    val actorLabel = if (resolution.deciderIsUser) {
                        stringResource(Res.string.you)
                    } else {
                        resolution.deciderDisplayName ?: resolution.deciderPubkey.shortened()
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        Icon(
                            imageVector = if (isDenied) Icons.Default.Block else Icons.Default.CheckCircle,
                            contentDescription = Decorative,
                            tint = if (isDenied) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(
                                Res.string.agent_approval_decided_by,
                                AgentApprovals.formatDecisionLabel(resolution.choice),
                                actorLabel,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isDenied) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                AgentApprovals.ApprovalResolution.Expired -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Schedule,
                            contentDescription = Decorative,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(Res.string.agent_approval_timed_out),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Text(
                text = localChatMessage.chatMessage.createdAt.toFormattedTimeAndDateString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Compact pinned bar shown directly above the composer whenever one or more agent command
 * approvals are waiting for an answer in the active room or thread.
 *
 * When [onOpenItem] is provided (for example, an approval waiting inside a thread while viewing
 * the main channel), the strip directs the user to inspect the full command first rather than
 * approving blindly without reading it.
 */
@Composable
fun PendingApprovalStrip(
    pending: List<AgentApprovals.PendingApprovalItem>,
    onOpenItem: ((AgentApprovals.PendingApprovalItem) -> Unit)? = null,
    onDeny: ((AgentApprovals.PendingApprovalItem) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val first = pending.firstOrNull() ?: return
    val agentName = first.message.profile?.humanReadableNameOrPubkey()
        ?: first.message.chatMessage.senderPublicKey.shortened()
    val inThread = first.message.chatMessage.threadRootEventId != null

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = MaterialTheme.spacing.space125,
                vertical = MaterialTheme.spacing.space50,
            ),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = MaterialTheme.spacing.space125,
                    vertical = MaterialTheme.spacing.space75,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
        ) {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = Decorative,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                ) {
                    Text(
                        text = stringResource(Res.string.agent_approval_pending_title, agentName),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (pending.size > 1) {
                        Text(
                            text = stringResource(Res.string.agent_approval_pending_more, pending.size - 1),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Text(
                    text = first.request.command.replace('\n', ' '),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onDeny != null) {
                TextButton(
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    onClick = { onDeny(first) },
                ) {
                    Text(stringResource(Res.string.agent_approval_deny))
                }
            }
            if (onOpenItem != null) {
                FilledTonalButton(onClick = { onOpenItem(first) }) {
                    Text(
                        stringResource(
                            if (inThread) Res.string.agent_approval_open_thread else Res.string.agent_approval_view
                        )
                    )
                }
            }
        }
    }
}
