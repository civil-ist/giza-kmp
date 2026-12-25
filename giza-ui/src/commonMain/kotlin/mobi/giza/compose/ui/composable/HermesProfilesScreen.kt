package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import mobi.giza.compose.hermes.HermesProfile
import mobi.giza.compose.hermes.HermesStartResult
import mobi.giza.compose.hermes.HermesStatusResult
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.hermes_agent_created
import mobi.giza.compose.resources.hermes_agent_started
import mobi.giza.compose.resources.hermes_agents_empty
import mobi.giza.compose.resources.hermes_agents_title
import mobi.giza.compose.resources.hermes_allowed_groups_hint
import mobi.giza.compose.resources.hermes_allowed_groups_label
import mobi.giza.compose.resources.hermes_allowed_users_hint
import mobi.giza.compose.resources.hermes_allowed_users_label
import mobi.giza.compose.resources.hermes_api_key_label
import mobi.giza.compose.resources.hermes_api_key_optional_shared
import mobi.giza.compose.resources.hermes_api_key_required
import mobi.giza.compose.resources.hermes_bridge_not_connected
import mobi.giza.compose.resources.hermes_check_status
import mobi.giza.compose.resources.hermes_copy_npub
import mobi.giza.compose.resources.hermes_create_agent
import mobi.giza.compose.resources.hermes_create_section
import mobi.giza.compose.resources.hermes_creating
import mobi.giza.compose.resources.hermes_endpoint_label
import mobi.giza.compose.resources.hermes_endpoint_saved
import mobi.giza.compose.resources.hermes_endpoint_section
import mobi.giza.compose.resources.hermes_inventory_section
import mobi.giza.compose.resources.hermes_invite_to_group
import mobi.giza.compose.resources.hermes_model_label
import mobi.giza.compose.resources.hermes_models_stale
import mobi.giza.compose.resources.hermes_name_hint
import mobi.giza.compose.resources.hermes_name_label
import mobi.giza.compose.resources.hermes_npub_copied
import mobi.giza.compose.resources.hermes_provider_label
import mobi.giza.compose.resources.hermes_refresh
import mobi.giza.compose.resources.hermes_relays_hint
import mobi.giza.compose.resources.hermes_relays_label
import mobi.giza.compose.resources.hermes_require_mention_label
import mobi.giza.compose.resources.hermes_save_endpoint
import mobi.giza.compose.resources.hermes_start_agent
import mobi.giza.compose.resources.hermes_start_dm
import mobi.giza.compose.resources.try_again
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.HermesProfilesViewModel
import mobi.giza.compose.ui.view.state.HermesInventoryState
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun HermesProfilesScreen(
    viewModel: HermesProfilesViewModel,
    groupChatRoomId: String?,
    onStartDirectMessage: (String) -> Unit,
    onInviteToGroup: ((String) -> Unit)?,
    onNavigateBack: () -> Unit,
) {
    val state = viewModel.uiState
    val notify = rememberNotifier(rememberCoroutineScope())
    val clipboard = LocalClipboardManager.current

    // Kept strictly in local transient composable state; cleared on submit and provider change.
    var apiKeyDraft by remember { mutableStateOf("") }
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }

    val endpointSavedMessage = stringResource(Res.string.hermes_endpoint_saved)
    val npubCopiedMessage = stringResource(Res.string.hermes_npub_copied)
    val agentCreatedTemplate = stringResource(Res.string.hermes_agent_created)
    val agentStartedTemplate = stringResource(Res.string.hermes_agent_started)

    LaunchedEffect(Unit) {
        viewModel.loadInitial()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.hermes_agents_title)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
                actions = {
                    IconButton(
                        onClick = { viewModel.loadInitial() },
                        enabled = !state.isSubmitting && state.pendingProfileAction == null,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(Res.string.hermes_refresh),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.padding(innerPadding).readableContent(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = MaterialTheme.spacing.screenMargin,
                vertical = MaterialTheme.spacing.sectionGap,
            ),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
        ) {
            item(key = "endpoint") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        Text(
                            text = stringResource(Res.string.hermes_endpoint_section),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        OutlinedTextField(
                            value = state.endpointDraft,
                            onValueChange = viewModel::updateEndpointDraft,
                            label = { Text(stringResource(Res.string.hermes_endpoint_label)) },
                            isError = state.endpointError != null,
                            supportingText = state.endpointError?.let { err -> { Text(err) } },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            onClick = { viewModel.saveEndpointUrl { notify(endpointSavedMessage) } },
                            enabled = state.endpointDraft.trim() != state.endpointUrl && !state.isSubmitting,
                        ) {
                            Text(stringResource(Res.string.hermes_save_endpoint))
                        }
                    }
                }
            }

            item(key = "create") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        Text(
                            text = stringResource(Res.string.hermes_create_section),
                            style = MaterialTheme.typography.titleMedium,
                        )

                        OutlinedTextField(
                            value = state.nameDraft,
                            onValueChange = viewModel::updateName,
                            label = { Text(stringResource(Res.string.hermes_name_label)) },
                            supportingText = {
                                Text(state.fieldErrors.name ?: stringResource(Res.string.hermes_name_hint))
                            },
                            isError = state.fieldErrors.name != null,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        if (state.providersError != null) {
                            ErrorState(
                                message = state.providersError,
                                onRetry = { viewModel.loadProviders() },
                            )
                        } else {
                            ExposedDropdownMenuBox(
                                expanded = providerMenuExpanded,
                                onExpandedChange = {
                                    if (!state.providersLoading && state.providers.isNotEmpty()) {
                                        providerMenuExpanded = it
                                    }
                                },
                            ) {
                                OutlinedTextField(
                                    value = state.selectedProvider?.label.orEmpty(),
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(Res.string.hermes_provider_label)) },
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = providerMenuExpanded) },
                                    modifier = Modifier
                                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                        .fillMaxWidth(),
                                )
                                ExposedDropdownMenu(
                                    expanded = providerMenuExpanded,
                                    onDismissRequest = { providerMenuExpanded = false },
                                ) {
                                    state.providers.forEach { provider ->
                                        DropdownMenuItem(
                                            text = { Text(provider.label) },
                                            onClick = {
                                                providerMenuExpanded = false
                                                apiKeyDraft = ""
                                                viewModel.selectProvider(provider.id)
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        state.selectedProvider?.quotaWarning?.takeIf { it.isNotBlank() }?.let { warning ->
                            Text(
                                text = warning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (state.modelsError != null) {
                            ErrorState(
                                message = state.modelsError,
                                onRetry = { viewModel.loadModels() },
                            )
                        } else {
                            val selectedModelLabel = state.models
                                .firstOrNull { it.id == state.selectedModelId }
                                ?.label
                                ?: state.selectedModelId
                            ExposedDropdownMenuBox(
                                expanded = modelMenuExpanded,
                                onExpandedChange = {
                                    if (!state.modelsLoading && state.models.isNotEmpty()) {
                                        modelMenuExpanded = it
                                    }
                                },
                            ) {
                                OutlinedTextField(
                                    value = selectedModelLabel,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(Res.string.hermes_model_label)) },
                                    supportingText = when {
                                        state.fieldErrors.model != null -> state.fieldErrors.model?.let { model -> { Text(model) } }
                                        state.modelsStale -> ({ Text(stringResource(Res.string.hermes_models_stale)) })
                                        else -> null
                                    },
                                    isError = state.fieldErrors.model != null,
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modelMenuExpanded) },
                                    modifier = Modifier
                                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                        .fillMaxWidth(),
                                )
                                ExposedDropdownMenu(
                                    expanded = modelMenuExpanded,
                                    onDismissRequest = { modelMenuExpanded = false },
                                ) {
                                    state.models.forEach { model ->
                                        DropdownMenuItem(
                                            text = { Text(model.label) },
                                            onClick = {
                                                modelMenuExpanded = false
                                                viewModel.selectModel(model.id)
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        val sharedAvailable = state.selectedProvider?.sharedCredentialAvailable == true
                        OutlinedTextField(
                            value = apiKeyDraft,
                            onValueChange = {
                                apiKeyDraft = it
                                viewModel.clearApiKeyError()
                            },
                            label = { Text(stringResource(Res.string.hermes_api_key_label)) },
                            supportingText = {
                                Text(
                                    state.fieldErrors.apiKey ?: if (sharedAvailable) {
                                        stringResource(Res.string.hermes_api_key_optional_shared)
                                    } else {
                                        stringResource(Res.string.hermes_api_key_required)
                                    }
                                )
                            },
                            isError = state.fieldErrors.apiKey != null,
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = state.relaysDraft,
                            onValueChange = viewModel::updateRelays,
                            label = { Text(stringResource(Res.string.hermes_relays_label)) },
                            supportingText = {
                                Text(state.fieldErrors.relays ?: stringResource(Res.string.hermes_relays_hint))
                            },
                            isError = state.fieldErrors.relays != null,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = state.allowedUsersDraft,
                            onValueChange = viewModel::updateAllowedUsers,
                            label = { Text(stringResource(Res.string.hermes_allowed_users_label)) },
                            supportingText = {
                                Text(state.fieldErrors.allowedUsers ?: stringResource(Res.string.hermes_allowed_users_hint))
                            },
                            isError = state.fieldErrors.allowedUsers != null,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = state.allowedGroupsDraft,
                            onValueChange = viewModel::updateAllowedGroups,
                            label = { Text(stringResource(Res.string.hermes_allowed_groups_label)) },
                            supportingText = {
                                Text(state.fieldErrors.allowedGroups ?: stringResource(Res.string.hermes_allowed_groups_hint))
                            },
                            isError = state.fieldErrors.allowedGroups != null,
                            minLines = 1,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(Res.string.hermes_require_mention_label),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = state.requireMention,
                                onCheckedChange = viewModel::updateRequireMention,
                            )
                        }

                        state.actionError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        state.actionMessage?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }

                        Button(
                            onClick = {
                                viewModel.createProfile(
                                    apiKey = apiKeyDraft,
                                    onClearApiKey = { apiKeyDraft = "" },
                                    onCreated = { createdName ->
                                        notify(agentCreatedTemplate.replace("%1\$s", createdName))
                                    },
                                )
                            },
                            enabled = state.canCreate,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (state.isSubmitting) {
                                    stringResource(Res.string.hermes_creating)
                                } else {
                                    stringResource(Res.string.hermes_create_agent)
                                }
                            )
                        }
                    }
                }
            }

            item(key = "inventory-heading") {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(
                        text = stringResource(Res.string.hermes_inventory_section),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    state.refreshError?.let { err ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { viewModel.refreshProfiles() }) {
                                Text(stringResource(Res.string.try_again))
                            }
                        }
                    }
                }
            }

            when (val inventory = state.inventory) {
                HermesInventoryState.Loading -> {
                    item(key = "loading") {
                        LoadingDataIndicator()
                    }
                }
                is HermesInventoryState.Error -> {
                    item(key = "error") {
                        ErrorState(
                            message = inventory.message,
                            onRetry = { viewModel.refreshProfiles() },
                        )
                    }
                }
                is HermesInventoryState.Loaded -> {
                    if (inventory.profiles.isEmpty()) {
                        item(key = "empty") {
                            EmptyState(
                                message = stringResource(Res.string.hermes_agents_empty),
                                icon = Icons.Default.SmartToy,
                            )
                        }
                    } else {
                        items(inventory.profiles, key = { it.name }) { profile ->
                            HermesProfileCard(
                                profile = profile,
                                status = state.profileStatuses[profile.name],
                                startResult = state.profileStarts[profile.name],
                                busy = state.isSubmitting || state.pendingProfileAction != null,
                                showGroupInvite = groupChatRoomId != null && onInviteToGroup != null,
                                onStart = {
                                    viewModel.startProfile(profile.name) { startedName ->
                                        notify(agentStartedTemplate.replace("%1\$s", startedName))
                                    }
                                },
                                onCheckStatus = { viewModel.checkStatus(profile.name) },
                                onCopyIdentity = {
                                    clipboard.setText(AnnotatedString(profile.npub ?: profile.pubkey))
                                    notify(npubCopiedMessage)
                                },
                                onStartDm = { onStartDirectMessage(profile.pubkey) },
                                onInviteToGroup = { onInviteToGroup?.invoke(profile.pubkey) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HermesProfileCard(
    profile: HermesProfile,
    status: HermesStatusResult?,
    startResult: HermesStartResult?,
    busy: Boolean,
    showGroupInvite: Boolean,
    onStart: () -> Unit,
    onCheckStatus: () -> Unit,
    onCopyIdentity: () -> Unit,
    onStartDm: () -> Unit,
    onInviteToGroup: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = profile.platform,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = profile.npub ?: profile.pubkey,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = listOfNotNull(profile.modelPreset, profile.modelId).distinct().joinToString(" / "),
                style = MaterialTheme.typography.bodySmall,
            )

            status?.let {
                Text(
                    text = if (it.platform == "giza" && !it.bridgeConnected) {
                        "${it.status} — ${stringResource(Res.string.hermes_bridge_not_connected, appName())}"
                    } else {
                        it.status
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            startResult?.let {
                if (it.platform == "giza" && !it.bridgeConnected) {
                    Text(
                        text = stringResource(Res.string.hermes_bridge_not_connected, appName()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider()

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
            ) {
                FilledTonalButton(onClick = onStart, enabled = !busy) {
                    Icon(Icons.Default.PlayArrow, contentDescription = Decorative)
                    Spacer(Modifier.width(MaterialTheme.spacing.relatedGap))
                    Text(stringResource(Res.string.hermes_start_agent))
                }
                OutlinedButton(onClick = onCheckStatus, enabled = !busy) {
                    Text(stringResource(Res.string.hermes_check_status))
                }
                OutlinedButton(onClick = onCopyIdentity) {
                    Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                    Spacer(Modifier.width(MaterialTheme.spacing.relatedGap))
                    Text(stringResource(Res.string.hermes_copy_npub))
                }
                if (profile.platform == "giza") {
                    OutlinedButton(onClick = onStartDm) {
                        Icon(Icons.Default.ChatBubbleOutline, contentDescription = Decorative)
                        Spacer(Modifier.width(MaterialTheme.spacing.relatedGap))
                        Text(stringResource(Res.string.hermes_start_dm))
                    }
                    if (showGroupInvite) {
                        FilledTonalButton(onClick = onInviteToGroup) {
                            Icon(Icons.Default.GroupAdd, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.relatedGap))
                            Text(stringResource(Res.string.hermes_invite_to_group))
                        }
                    }
                }
            }
        }
    }
}
