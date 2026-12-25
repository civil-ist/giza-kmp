package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material3.Button
import mobi.giza.compose.resources.stored_secret_holders_changed_advice
import mobi.giza.compose.resources.stored_secret_new_admins
import mobi.giza.compose.resources.stored_secret_former_admins
import mobi.giza.compose.resources.stored_secret_holders_changed
import mobi.giza.compose.resources.stored_secret_retire_asked
import mobi.giza.compose.resources.stored_secret_retire_body
import mobi.giza.compose.resources.stored_secret_retire_question
import mobi.giza.compose.resources.stored_secret_retire
import mobi.giza.compose.resources.not_now
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.launch
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.managers.StoredSecretRecoveryManager
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.copy_npub
import mobi.giza.compose.resources.group_bunker_stored_secret_description
import mobi.giza.compose.resources.group_bunker_title_short
import mobi.giza.compose.resources.npub_copied
import mobi.giza.compose.resources.stored_secret_answer_sent
import mobi.giza.compose.resources.stored_secret_approve_request
import mobi.giza.compose.resources.stored_secret_bunker_missing_share
import mobi.giza.compose.resources.stored_secret_copied
import mobi.giza.compose.resources.stored_secret_copy
import mobi.giza.compose.resources.stored_secret_decline_request
import mobi.giza.compose.resources.stored_secret_forget_reminder
import mobi.giza.compose.resources.stored_secret_hide
import mobi.giza.compose.resources.stored_secret_history
import mobi.giza.compose.resources.stored_secret_holder_checked
import mobi.giza.compose.resources.stored_secret_holder_declined
import mobi.giza.compose.resources.stored_secret_holder_waiting
import mobi.giza.compose.resources.stored_secret_holders
import mobi.giza.compose.resources.stored_secret_kind_nsec
import mobi.giza.compose.resources.stored_secret_kind_opaque
import mobi.giza.compose.resources.stored_secret_new_post
import mobi.giza.compose.resources.stored_secret_proposals_empty
import mobi.giza.compose.resources.stored_secret_propose_event
import mobi.giza.compose.resources.stored_secret_recover
import mobi.giza.compose.resources.stored_secret_recover_ask
import mobi.giza.compose.resources.stored_secret_recover_asked
import mobi.giza.compose.resources.stored_secret_recover_declined
import mobi.giza.compose.resources.stored_secret_recover_progress
import mobi.giza.compose.resources.stored_secret_recover_reason
import mobi.giza.compose.resources.stored_secret_recovered_note
import mobi.giza.compose.resources.stored_secret_request_needs_you
import mobi.giza.compose.resources.stored_secret_requested_by
import mobi.giza.compose.resources.stored_secret_reveal
import mobi.giza.compose.resources.stored_secret_reveal_note
import mobi.giza.compose.resources.stored_secret_see_all_proposals
import mobi.giza.compose.resources.stored_secret_signed
import mobi.giza.compose.resources.stored_secret_stored_by
import mobi.giza.compose.resources.stored_secret_threshold
import mobi.giza.compose.resources.stored_secret_title
import mobi.giza.compose.resources.proposals
import mobi.giza.compose.resources.something_went_wrong
import mobi.giza.compose.ui.composable.navigation.routes.AddGroupPostRoute
import mobi.giza.compose.ui.composable.navigation.routes.BroadcastGroupSignedEventRoute
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposeGroupEventRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.GroupSecretViewModel
import mobi.giza.compose.ui.view.state.GroupSecretUIState
import mobi.giza.compose.ui.view.state.ProposalState
import org.jetbrains.compose.resources.stringResource

/**
 * One stored secret (docs/group-stored-secrets.md, Phase 9).
 *
 * For a stored nsec this is the key's home: its npub, the ways to propose in its name, every
 * proposal made with it and everything it has signed. For anything else it is where the secret
 * is recovered: a holder asks, the others answer, and the requester alone sees it, for as long
 * as this screen is open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupSecretScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    secretId: String,
    initialUIState: GroupSecretUIState = GroupSecretUIState.Loading,
    chatRepository: ChatRepository,
    nostrRepository: NostrRepository,
    frostSigningRepository: FrostSigningRepository,
    storedSecretRepository: StoredSecretRepository,
    groupBunkerManager: GroupBunkerManager? = null,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: GroupSecretViewModel = viewModel(
        factory = GroupSecretViewModel.factory(
            chatRoomId = chatRoomId,
            secretId = secretId,
            initialUIState = initialUIState,
            chatRepository = chatRepository,
            nostrRepository = nostrRepository,
            frostSigningRepository = frostSigningRepository,
            storedSecretRepository = storedSecretRepository,
        )
    )

    LaunchedEffect(true) {
        if (initialUIState == GroupSecretUIState.Loading) viewModel.initiate()
    }

    // Forget any revealed plaintext as soon as navigation covers or leaves this screen, or the app backgrounds.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.hide()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.hide()
        }
    }

    val title = (viewModel.uiState as? GroupSecretUIState.Loaded)?.secret?.label ?: stringResource(Res.string.stored_secret_title)
    val groupName by produceState<String?>(initialValue = null, chatRoomId) {
        value = runCatching {
            chatRepository.getChatRoomByIdentifier(chatRoomId)?.chatRoom?.subject
                ?.takeIf { it.isNotBlank() }
                ?.let(MarmotGroupName::display)
        }.getOrNull()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(viewModel.uiState) { uiState ->
            when (val state = uiState) {
                GroupSecretUIState.Loading -> LoadingDataIndicator(
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent()
                )

                is GroupSecretUIState.Error -> ErrorState(
                    message = state.message,
                    onRetry = null,
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                )

                is GroupSecretUIState.Loaded -> {
                    if (groupBunkerManager != null && state.secret.type == StoredSecretType.NSEC) {
                        val bunkerAllowed = state.secret.state == StoredSecretState.HELD && state.canPropose
                        LaunchedEffect(chatRoomId, secretId, bunkerAllowed) {
                            if (!bunkerAllowed) {
                                groupBunkerManager.stopBunker(chatRoomId, signAs = secretId)
                            }
                        }
                    }
                    LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                    contentPadding = PaddingValues(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
                ) {
                    item(key = "header") { Header(state) }

                    if (state.secret.type == StoredSecretType.NSEC) {
                        if (state.canPropose) {
                            item(key = "actions") {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                    FilledTonalButton(onClick = {
                                        onNavigateToRoute(AddGroupPostRoute(activeUserPublicKey, chatRoomId, relayHint = null, signAs = secretId))
                                    }) { Text(stringResource(Res.string.stored_secret_new_post)) }
                                    OutlinedButton(onClick = {
                                        onNavigateToRoute(ProposeGroupEventRoute(activeUserPublicKey, chatRoomId, relayHint = null, signAs = secretId))
                                    }) { Text(stringResource(Res.string.stored_secret_propose_event)) }
                                }
                            }
                            if (groupBunkerManager != null) {
                                item(key = "remote-signer-bunker") {
                                    mobi.giza.compose.ui.composable.widgets.RemoteSignerBunkerCard(
                                        chatRoomId = chatRoomId,
                                        groupName = groupName,
                                        groupBunkerManager = groupBunkerManager,
                                        signAs = secretId,
                                        identityLabel = state.secret.label,
                                        signingPubKeyHex = state.secret.npub,
                                        title = stringResource(Res.string.group_bunker_title_short),
                                        description = stringResource(
                                            Res.string.group_bunker_stored_secret_description,
                                            state.secret.label,
                                        appName(),
                                        ),
                                    )
                                }
                            }
                        } else if (state.secret.state == StoredSecretState.HELD) {
                            item(key = "remote-signer-missing-share") {
                                Card {
                                    Text(
                                        text = stringResource(Res.string.stored_secret_bunker_missing_share),
                                        modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        item(key = "proposals-title") { SectionTitle(stringResource(Res.string.proposals)) }
                        if (state.proposals.isEmpty()) {
                            item(key = "proposals-empty") {
                                Text(
                                    stringResource(Res.string.stored_secret_proposals_empty),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            items(state.proposals, key = { "proposal-${it.sessionId}" }) { row ->
                                ProposalRowCard(row) { onNavigateToRoute(FrostSigningRoute(activeUserPublicKey, chatRoomId, row.sessionId)) }
                            }
                            item(key = "proposals-all") {
                                TextButton(onClick = {
                                    onNavigateToRoute(ProposalListRoute(activeUserPublicKey, chatRoomId, keyId = secretId))
                                }) { Text(stringResource(Res.string.stored_secret_see_all_proposals)) }
                            }
                        }
                        if (state.signed.isNotEmpty()) {
                            item(key = "signed-title") { SectionTitle(stringResource(Res.string.stored_secret_signed)) }
                            items(state.signed, key = { "signed-${it.id}" }) { event ->
                                Card(onClick = {
                                    onNavigateToRoute(BroadcastGroupSignedEventRoute(activeUserPublicKey, chatRoomId, relayHint = null, signedEventId = event.id))
                                }) {
                                    ListItem(
                                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                        overlineContent = { Text(event.createdAt.toFormattedTimeAndDateString()) },
                                        headlineContent = { Text(event.content, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                                        trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
                                    )
                                }
                            }
                        }
                    } else if (state.secret.state == StoredSecretState.HELD) {
                        item(key = "recover") { RecoverSection(state, viewModel) }
                    }

                    if (state.secret.state == StoredSecretState.HELD && (state.formerAdmins.isNotEmpty() || state.adminsWithoutShare.isNotEmpty())) {
                        item(key = "holders-changed") { HoldersChanged(state) }
                    }

                    item(key = "holders-title") { SectionTitle(stringResource(Res.string.stored_secret_holders)) }
                    items(state.holders, key = { "holder-${it.row.participantId}" }) { holder ->
                        ListItem(
                            headlineContent = { Text(holder.name) },
                            supportingContent = {
                                Text(
                                    when {
                                        holder.row.declinedAt != null -> stringResource(Res.string.stored_secret_holder_declined, holder.row.declineReason.orEmpty())
                                        holder.row.ackedAt != null -> stringResource(Res.string.stored_secret_holder_checked)
                                        else -> stringResource(Res.string.stored_secret_holder_waiting)
                                    }
                                )
                            },
                        )
                    }

                    if (state.secret.state == StoredSecretState.HELD) {
                        item(key = "retire") {
                            var asking by remember { mutableStateOf(false) }
                            val retireScope = rememberCoroutineScope()
                            val notify = rememberNotifier(retireScope)
                            val asked = stringResource(Res.string.stored_secret_retire_asked)
                            val failed = stringResource(Res.string.something_went_wrong)
                            if (asking) {
                                AlertDialog(
                                    onDismissRequest = { asking = false },
                                    title = { Text(stringResource(Res.string.stored_secret_retire_question, state.secret.label)) },
                                    text = { Text(stringResource(Res.string.stored_secret_retire_body)) },
                                    confirmButton = {
                                        TextButton(
                                            onClick = {
                                                asking = false
                                                retireScope.launch {
                                                    groupBunkerManager?.stopBunker(chatRoomId, signAs = secretId)
                                                }
                                                viewModel.retire { session ->
                                                    notify(if (session != null) asked else failed)
                                                    session?.let { onNavigateToRoute(FrostSigningRoute(activeUserPublicKey, chatRoomId, it)) }
                                                }
                                            },
                                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                        ) { Text(stringResource(Res.string.stored_secret_retire)) }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { asking = false }) { Text(stringResource(Res.string.not_now)) }
                                    },
                                )
                            }
                            OutlinedButton(
                                enabled = !viewModel.isActionPending.value,
                                onClick = { asking = true },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text(stringResource(Res.string.stored_secret_retire)) }
                        }
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun HoldersChanged(state: GroupSecretUIState.Loaded) {
    Card {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(stringResource(Res.string.stored_secret_holders_changed), style = MaterialTheme.typography.titleSmall)
            if (state.formerAdmins.isNotEmpty()) {
                Text(stringResource(Res.string.stored_secret_former_admins, state.formerAdmins.joinToString(", ")))
            }
            if (state.adminsWithoutShare.isNotEmpty()) {
                Text(stringResource(Res.string.stored_secret_new_admins, state.adminsWithoutShare.joinToString(", ")))
            }
            Text(
                stringResource(Res.string.stored_secret_holders_changed_advice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Header(state: GroupSecretUIState.Loaded) {
    val secret = state.secret
    val clipboard = LocalClipboardManager.current
    val notify = rememberNotifier(rememberCoroutineScope())
    val copied = stringResource(Res.string.npub_copied)

    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        Text(
            stringResource(if (secret.type == StoredSecretType.NSEC) Res.string.stored_secret_kind_nsec else Res.string.stored_secret_kind_opaque),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stateText(secret), style = MaterialTheme.typography.titleSmall)
        secret.npub?.let { npub ->
            val displayNpub = formatStoredSecretNpub(npub)
            SelectionContainer {
                Text(displayNpub, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(displayNpub))
                notify(copied)
            }) {
                Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                Text(stringResource(Res.string.copy_npub), modifier = Modifier.padding(start = MaterialTheme.spacing.space100))
            }
        }
        Text(
            stringResource(Res.string.stored_secret_stored_by, state.dealerName, secret.createdAt.toFormattedTimeAndDateString()) +
                " · " + stringResource(Res.string.stored_secret_threshold, secret.threshold, state.holders.size),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (secret.state == StoredSecretState.FAILED) {
            Text(secret.failureReason ?: stringResource(Res.string.something_went_wrong), color = MaterialTheme.colorScheme.error)
        }
        if (state.isDealer && secret.state == StoredSecretState.HELD) {
            Card {
                Text(
                    stringResource(Res.string.stored_secret_forget_reminder, appName()),
                    modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun ProposalRowCard(row: GroupSecretUIState.ProposalRow, onClick: () -> Unit) {
    Card(onClick = onClick) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Icon(
                    imageVector = when (row.state) {
                        ProposalState.NEEDS_YOU -> Icons.Default.Draw
                        ProposalState.SIGNED -> Icons.Default.CheckCircle
                        ProposalState.ABANDONED -> Icons.Default.ErrorOutline
                        else -> Icons.Default.HourglassEmpty
                    },
                    // The only place the row says where it is.
                    contentDescription = when (row.state) {
                        ProposalState.NEEDS_YOU -> "Awaiting your signature"
                        ProposalState.SIGNED -> "Signed"
                        ProposalState.ABANDONED -> "Failed"
                        ProposalState.WAITING_ON_MEMBERS -> "Waiting on members"
                        ProposalState.BEING_SIGNED -> "Being signed"
                    },
                )
            },
            overlineContent = { row.summary?.let { Text(it.label) } },
            headlineContent = { Text(row.summary?.detail.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
        )
    }
}

@Composable
private fun RecoverSection(state: GroupSecretUIState.Loaded, viewModel: GroupSecretViewModel) {
    val notify = rememberNotifier(rememberCoroutineScope())
    val asked = stringResource(Res.string.stored_secret_recover_asked)
    val answered = stringResource(Res.string.stored_secret_answer_sent)
    val failed = stringResource(Res.string.something_went_wrong)
    val copiedText = stringResource(Res.string.stored_secret_copied)
    val clipboard = LocalClipboardManager.current
    var reason by remember { mutableStateOf("") }
    val pendingMine = state.recoveries.any { it.isMine && it.recovery.state == StoredSecretRecoveryState.REQUESTED }

    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
        SectionTitle(stringResource(Res.string.stored_secret_recover))
        if (!pendingMine) {
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it.take(StoredSecretRecoveryManager.MAX_REASON_LENGTH) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(Res.string.stored_secret_recover_reason)) },
            )
            Button(
                enabled = !viewModel.isActionPending.value,
                onClick = { viewModel.requestRecovery(reason) { ok -> notify(if (ok) asked else failed); if (ok) reason = "" } },
            ) { Text(stringResource(Res.string.stored_secret_recover_ask)) }
        }

        if (state.recoveries.isNotEmpty()) SectionTitle(stringResource(Res.string.stored_secret_history))
        state.recoveries.forEach { entry ->
            Card {
                Column(
                    modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                ) {
                    Text(
                        if (entry.awaitsMe) stringResource(Res.string.stored_secret_request_needs_you, entry.requesterName, entry.recovery.reason)
                        else stringResource(Res.string.stored_secret_requested_by, entry.requesterName, entry.recovery.reason),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        when (entry.recovery.state) {
                            StoredSecretRecoveryState.DECLINED -> stringResource(Res.string.stored_secret_recover_declined)
                            StoredSecretRecoveryState.OPENED, StoredSecretRecoveryState.CLOSED ->
                                stringResource(Res.string.stored_secret_recovered_note, entry.requesterName)
                            StoredSecretRecoveryState.REQUESTED ->
                                stringResource(Res.string.stored_secret_recover_progress, entry.approvals, state.secret.threshold)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (entry.awaitsMe) {
                        Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                            Button(
                                enabled = !viewModel.isActionPending.value,
                                onClick = { viewModel.approve(entry.recovery.id) { ok -> notify(if (ok) answered else failed) } },
                            ) { Text(stringResource(Res.string.stored_secret_approve_request)) }
                            OutlinedButton(
                                enabled = !viewModel.isActionPending.value,
                                onClick = { viewModel.decline(entry.recovery.id) { ok -> notify(if (ok) answered else failed) } },
                            ) { Text(stringResource(Res.string.stored_secret_decline_request)) }
                        }
                    }
                    val shown = viewModel.revealed?.takeIf { it.first == entry.recovery.id }?.second
                    if (state.secret.state == StoredSecretState.HELD && entry.isMine && (entry.recovery.state == StoredSecretRecoveryState.OPENED || shown != null)) {
                        if (shown == null) {
                            Button(onClick = { viewModel.reveal(entry.recovery.id) }) { Text(stringResource(Res.string.stored_secret_reveal)) }
                        } else {
                            // No SelectionContainer: selection/keyboard copy would bypass ClipboardExpiry.clearLater.
                            Text(shown, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
                            Text(
                                stringResource(Res.string.stored_secret_reveal_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                FilledTonalButton(onClick = {
                                    clipboard.setText(AnnotatedString(shown))
                                    notify(copiedText)
                                    // Cleared after a minute, if it still holds the secret -- even once this screen is gone.
                                    ClipboardExpiry.clearLater(clipboard, shown)
                                }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                                    Text(stringResource(Res.string.stored_secret_copy), modifier = Modifier.padding(start = MaterialTheme.spacing.space100))
                                }
                                TextButton(onClick = { viewModel.hide() }) { Text(stringResource(Res.string.stored_secret_hide)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
