package mobi.giza.compose.ui.composable.widgets.dialogs

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.text.font.FontFamily
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.launch
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.bunker.GroupBunkerNostrConnectUri
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.an_unnamed_group
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.close
import mobi.giza.compose.resources.group_bunker_connect_app_label
import mobi.giza.compose.resources.group_bunker_connect_client_key_label
import mobi.giza.compose.resources.group_bunker_connect_confirm
import mobi.giza.compose.resources.group_bunker_connect_group_key
import mobi.giza.compose.resources.group_bunker_connect_group_label
import mobi.giza.compose.resources.group_bunker_connect_identity_label
import mobi.giza.compose.resources.group_bunker_connect_no_identities
import mobi.giza.compose.resources.group_bunker_connect_permissions_label
import mobi.giza.compose.resources.group_bunker_connect_relays_label
import mobi.giza.compose.resources.group_bunker_connect_retry
import mobi.giza.compose.resources.group_bunker_connect_select_prompt
import mobi.giza.compose.resources.group_bunker_connect_signing_notice
import mobi.giza.compose.resources.group_bunker_connect_stored_key
import mobi.giza.compose.resources.group_bunker_connect_subtitle
import mobi.giza.compose.resources.group_bunker_connect_subtitle_any
import mobi.giza.compose.resources.group_bunker_connect_title
import mobi.giza.compose.resources.group_bunker_connect_unsupported_perms
import mobi.giza.compose.resources.group_bunker_paste_invalid
import mobi.giza.compose.resources.group_bunker_paste_label
import mobi.giza.compose.resources.group_bunker_paste_title
import mobi.giza.compose.resources.group_bunker_unnamed_app
import mobi.giza.compose.resources.next
import mobi.giza.compose.resources.paste
import mobi.giza.compose.ui.composable.formatStoredSecretNpub
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private data class SigningIdentityChoice(
    val chatRoomId: String,
    val signAs: String?,
    val groupName: String,
    val identityLabel: String,
    val signingPubKey: HexKey? = null,
) {
    val choiceKey: String get() = GroupBunkerManager.bunkerKey(chatRoomId, signAs)
}

/**
 * Confirmation dialog for a parsed client-initiated `nostrconnect://` pairing request.
 *
 * When [fixedChatRoomId] is supplied (opened from a group's detail screen or a stored secret
 * screen), pairs into that identity directly; when null (opened from an OS deep link), lists
 * the active identity's signable group keys and held stored `nsec` keys so the user picks
 * which identity will sign for the app (without preselection when multiple exist).
 */
@Composable
fun NostrConnectApprovalDialog(
    parsedUri: GroupBunkerNostrConnectUri,
    groupBunkerManager: GroupBunkerManager,
    fixedChatRoomId: String? = null,
    fixedGroupName: String? = null,
    fixedSignAs: String? = null,
    fixedIdentityLabel: String? = null,
    fixedSigningPubKey: HexKey? = null,
    activeUserPublicKey: HexKey? = null,
    chatRepository: ChatRepository? = null,
    frostSigningRepository: FrostSigningRepository? = null,
    onConnected: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val unnamedGroup = stringResource(Res.string.an_unnamed_group)
    val groupKeyLabel = stringResource(Res.string.group_bunker_connect_group_key)
    val storedKeyLabel = stringResource(Res.string.group_bunker_connect_stored_key)
    val fixedKey = fixedChatRoomId?.let { GroupBunkerManager.bunkerKey(it, fixedSignAs) }

    var choices by remember(fixedChatRoomId, fixedSignAs, activeUserPublicKey) {
        mutableStateOf(
            if (fixedChatRoomId != null) {
                listOf(
                    SigningIdentityChoice(
                        chatRoomId = fixedChatRoomId,
                        signAs = fixedSignAs,
                        groupName = fixedGroupName?.takeIf { it.isNotBlank() } ?: unnamedGroup,
                        identityLabel = fixedIdentityLabel?.takeIf { it.isNotBlank() } ?: groupKeyLabel,
                        signingPubKey = fixedSigningPubKey ?: if (fixedSignAs == null) fixedChatRoomId else null,
                    ),
                )
            } else {
                emptyList()
            },
        )
    }
    var loadingGroups by remember(fixedChatRoomId, fixedSignAs, activeUserPublicKey) {
        mutableStateOf(fixedChatRoomId == null)
    }
    var selectedChoiceKey by remember(fixedKey, parsedUri) { mutableStateOf(fixedKey) }
    var isConnecting by remember { mutableStateOf(false) }
    var errorMessage by remember(parsedUri) { mutableStateOf<String?>(null) }

    if (fixedChatRoomId == null && activeUserPublicKey != null && chatRepository != null && frostSigningRepository != null) {
        LaunchedEffect(activeUserPublicKey, parsedUri) {
            loadingGroups = true
            val builtChoices = runCatching {
                buildList {
                    chatRepository.getChatRoomListByPublicKey(activeUserPublicKey).forEach { local ->
                        val roomId = local.chatRoom.id
                        val groupTitle = local.chatRoom.subject?.takeIf { it.isNotBlank() }
                            ?.let(MarmotGroupName::display)
                            ?: unnamedGroup
                        if (frostSigningRepository.canSign(roomId)) {
                            add(
                                SigningIdentityChoice(
                                    chatRoomId = roomId,
                                    signAs = null,
                                    groupName = groupTitle,
                                    identityLabel = groupKeyLabel,
                                    signingPubKey = roomId,
                                ),
                            )
                        }
                        frostSigningRepository.storedKeyIdentities(roomId).forEach { (secretId, identity) ->
                            if (frostSigningRepository.canSignAs(roomId, secretId)) {
                                val secretLabel = identity.label.takeIf { it.isNotBlank() }
                                    ?.let { "$it · $storedKeyLabel" }
                                    ?: storedKeyLabel
                                add(
                                    SigningIdentityChoice(
                                        chatRoomId = roomId,
                                        signAs = secretId,
                                        groupName = groupTitle,
                                        identityLabel = secretLabel,
                                        signingPubKey = identity.npub,
                                    ),
                                )
                            }
                        }
                    }
                }
            }.getOrDefault(emptyList())
            choices = builtChoices
            selectedChoiceKey = if (builtChoices.size == 1) builtChoices.single().choiceKey else null
            loadingGroups = false
        }
    }

    val selectedChoice = choices.firstOrNull { it.choiceKey == selectedChoiceKey }
    val shortKey = "${parsedUri.clientPubKey.take(12)}…"
    val appTitle = parsedUri.name ?: stringResource(Res.string.group_bunker_unnamed_app, shortKey)
    val relaySummary = parsedUri.relays.joinToString("\n") { it.url }
    val unsupportedPerms = parsedUri.requestedPermissions.filterNot { it.supportedByGroupBunker }
    val permissionSummary = parsedUri.requestedPermissions.joinToString(", ") { perm ->
        if (perm.kind != null) "${perm.method}:${perm.kind}" else perm.method
    }

    AlertDialog(
        onDismissRequest = { if (!isConnecting) onDismiss() },
        title = { Text(text = stringResource(Res.string.group_bunker_connect_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                Text(
                    text = stringResource(
                        if (fixedChatRoomId != null) {
                            Res.string.group_bunker_connect_subtitle
                        } else {
                            Res.string.group_bunker_connect_subtitle_any
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DetailLine(
                    label = stringResource(Res.string.group_bunker_connect_app_label),
                    value = appTitle,
                )
                parsedUri.url?.let { appUrl ->
                    Text(
                        text = appUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DetailLine(
                    label = stringResource(Res.string.group_bunker_connect_client_key_label),
                    value = shortKey,
                    monospace = true,
                )
                DetailLine(
                    label = stringResource(Res.string.group_bunker_connect_relays_label),
                    value = relaySummary,
                    monospace = true,
                )

                if (parsedUri.requestedPermissions.isNotEmpty()) {
                    DetailLine(
                        label = stringResource(Res.string.group_bunker_connect_permissions_label),
                        value = permissionSummary,
                    )
                    if (unsupportedPerms.isNotEmpty()) {
                        Text(
                            text = stringResource(Res.string.group_bunker_connect_unsupported_perms),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Text(
                    text = stringResource(Res.string.group_bunker_connect_signing_notice, appName()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    text = stringResource(
                        if (fixedChatRoomId != null) {
                            Res.string.group_bunker_connect_group_label
                        } else {
                            Res.string.group_bunker_connect_identity_label
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                )

                when {
                    loadingGroups -> {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    choices.isEmpty() -> {
                        Text(
                            text = stringResource(Res.string.group_bunker_connect_no_identities),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    choices.size == 1 && fixedChatRoomId != null -> {
                        val locked = choices.single()
                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                            Text(
                                text = "${locked.groupName} · ${locked.identityLabel}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            locked.signingPubKey?.takeIf { it.isNotBlank() }?.let { pubHex ->
                                Text(
                                    text = formatStoredSecretNpub(pubHex),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                            if (choices.size > 1 && selectedChoice == null) {
                                Text(
                                    text = stringResource(Res.string.group_bunker_connect_select_prompt),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            choices.groupBy { it.chatRoomId }.forEach { (_, groupChoices) ->
                                val groupHeader = groupChoices.first().groupName
                                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                    Text(
                                        text = groupHeader,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    groupChoices.forEach { choice ->
                                        val selected = choice.choiceKey == selectedChoiceKey
                                        val shortNpub = choice.signingPubKey
                                            ?.takeIf { it.isNotBlank() }
                                            ?.let { formatStoredSecretNpub(it) }
                                            ?.let { npub -> "${npub.take(14)}…${npub.takeLast(8)}" }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .minimumInteractiveComponentSize()
                                                .clickable(enabled = !isConnecting) {
                                                    selectedChoiceKey = choice.choiceKey
                                                },
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                                        ) {
                                            RadioButton(
                                                selected = selected,
                                                onClick = if (!isConnecting) {
                                                    { selectedChoiceKey = choice.choiceKey }
                                                } else {
                                                    null
                                                },
                                            )
                                            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                                Text(
                                                    text = choice.identityLabel,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                if (shortNpub != null) {
                                                    Text(
                                                        text = shortNpub,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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

                errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isConnecting && !loadingGroups && selectedChoice != null,
                onClick = {
                    val target = selectedChoice ?: return@Button
                    errorMessage = null
                    isConnecting = true
                    scope.launch {
                        groupBunkerManager.connectNostrConnect(
                            chatRoomId = target.chatRoomId,
                            uri = parsedUri,
                            signAs = target.signAs,
                        )
                            .onSuccess {
                                isConnecting = false
                                onConnected()
                            }
                            .onFailure { err ->
                                isConnecting = false
                                errorMessage = err.message
                            }
                    }
                },
            ) {
                Text(
                    text = stringResource(
                        if (errorMessage != null) Res.string.group_bunker_connect_retry else Res.string.group_bunker_connect_confirm,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isConnecting,
                onClick = onDismiss,
            ) {
                Text(text = stringResource(Res.string.cancel))
            }
        },
    )
}

/** Dialog allowing desktop or mobile users to paste and validate a `nostrconnect://` URI. */
@Composable
fun PasteNostrConnectDialog(
    allowInsecureRelaysForTest: Boolean = false,
    onParsed: (GroupBunkerNostrConnectUri) -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val invalidFallback = stringResource(Res.string.group_bunker_paste_invalid)
    var uriText by remember { mutableStateOf("") }
    var parseError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(Res.string.group_bunker_paste_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = uriText,
                    onValueChange = {
                        uriText = it
                        parseError = null
                    },
                    label = { Text(text = stringResource(Res.string.group_bunker_paste_label)) },
                    isError = parseError != null,
                    maxLines = 4,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                parseError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(
                    onClick = {
                        clipboard.getText()?.text?.let { pasted ->
                            uriText = pasted
                            parseError = null
                        }
                    },
                ) {
                    Icon(Icons.Default.ContentPaste, contentDescription = Decorative)
                    Spacer(Modifier.width(MaterialTheme.spacing.itemGap))
                    Text(text = stringResource(Res.string.paste))
                }
            }
        },
        confirmButton = {
            Button(
                enabled = uriText.isNotBlank(),
                onClick = {
                    GroupBunkerNostrConnectUri.parse(
                        rawUri = uriText,
                        allowInsecureRelaysForTest = allowInsecureRelaysForTest,
                    ).onSuccess(onParsed)
                        .onFailure { err -> parseError = err.message ?: invalidFallback }
                },
            ) {
                Text(text = stringResource(Res.string.next))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(Res.string.cancel))
            }
        },
    )
}

/** Shown when an external `nostrconnect://` deep link fails validation. */
@Composable
fun InvalidNostrConnectDialog(
    reason: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(Res.string.group_bunker_connect_title)) },
        text = { Text(text = reason) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(Res.string.close))
            }
        },
    )
}

@Composable
private fun DetailLine(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = if (monospace) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodySmall
            },
        )
    }
}
