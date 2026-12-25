package mobi.giza.compose.ui.composable.widgets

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.launch
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.bunker.GroupBunkerNostrConnectUri
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.group_bunker_connect_success
import mobi.giza.compose.resources.group_bunker_connected_apps
import mobi.giza.compose.resources.group_bunker_copy_uri
import mobi.giza.compose.resources.group_bunker_description
import mobi.giza.compose.resources.group_bunker_manual_show_uri
import mobi.giza.compose.resources.group_bunker_manual_toggle_hide
import mobi.giza.compose.resources.group_bunker_manual_toggle_show
import mobi.giza.compose.resources.group_bunker_paste_connect
import mobi.giza.compose.resources.group_bunker_paste_invalid
import mobi.giza.compose.resources.group_bunker_revoke_app
import mobi.giza.compose.resources.group_bunker_scan_qr
import mobi.giza.compose.resources.group_bunker_signing_as_label
import mobi.giza.compose.resources.group_bunker_stop
import mobi.giza.compose.resources.group_bunker_title
import mobi.giza.compose.resources.group_bunker_unnamed_app
import mobi.giza.compose.resources.group_bunker_uri_copied
import mobi.giza.compose.ui.composable.ClipboardExpiry
import mobi.giza.compose.ui.composable.formatStoredSecretNpub
import mobi.giza.compose.ui.composable.widgets.dialogs.NostrConnectApprovalDialog
import mobi.giza.compose.ui.composable.widgets.dialogs.PasteNostrConnectDialog
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Progressive-disclosure NIP-46 remote-signer control card shared by a group's
 * derived key ([signAs] == null) and held stored `nsec` secrets ([signAs] != null).
 *
 * Keeps QR scan and `nostrconnect://` paste prominent while idle, tucks manual
 * `bunker://` pairing behind a secondary toggle, and shows connected apps + revoke +
 * stop controls once listening or paired.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteSignerBunkerCard(
    chatRoomId: String,
    groupName: String?,
    groupBunkerManager: GroupBunkerManager,
    signAs: String? = null,
    identityLabel: String? = null,
    signingPubKeyHex: HexKey? = null,
    title: String = stringResource(Res.string.group_bunker_title),
    description: String = stringResource(Res.string.group_bunker_description, appName()),
    allowInsecureRelaysForTest: Boolean = false,
) {
    val bunkerScope = rememberCoroutineScope()
    val bunkerNotifier = rememberNotifier(bunkerScope)
    val bunkers by groupBunkerManager.activeBunkers.collectAsState()
    val bunkerKey = GroupBunkerManager.bunkerKey(chatRoomId, signAs)
    val activeBunker = bunkers[bunkerKey]
    val clipboard = LocalClipboardManager.current
    val copiedMsg = stringResource(Res.string.group_bunker_uri_copied)
    val connectedMsg = stringResource(Res.string.group_bunker_connect_success)
    val invalidUriMsg = stringResource(Res.string.group_bunker_paste_invalid)
    var bunkerError by remember(bunkerKey) { mutableStateOf<String?>(null) }
    var showQrScanner by remember(bunkerKey) { mutableStateOf(false) }
    var showPasteDialog by remember(bunkerKey) { mutableStateOf(false) }
    var pendingConnectUri by remember(bunkerKey) { mutableStateOf<GroupBunkerNostrConnectUri?>(null) }
    var showManualBunkerUri by remember(bunkerKey) { mutableStateOf(false) }

    val displaySigningPubKey = activeBunker?.groupSigningPubKey ?: signingPubKeyHex

    if (showQrScanner) {
        QrCodeScannerSheet(
            onScanned = { scanned ->
                showQrScanner = false
                GroupBunkerNostrConnectUri.parse(
                    rawUri = scanned,
                    allowInsecureRelaysForTest = allowInsecureRelaysForTest,
                )
                    .onSuccess { parsed ->
                        bunkerError = null
                        pendingConnectUri = parsed
                    }
                    .onFailure { err ->
                        bunkerError = err.message ?: invalidUriMsg
                    }
            },
            onDismiss = { showQrScanner = false },
        )
    }

    if (showPasteDialog) {
        PasteNostrConnectDialog(
            allowInsecureRelaysForTest = allowInsecureRelaysForTest,
            onParsed = { parsed ->
                showPasteDialog = false
                bunkerError = null
                pendingConnectUri = parsed
            },
            onDismiss = { showPasteDialog = false },
        )
    }

    pendingConnectUri?.let { parsed ->
        NostrConnectApprovalDialog(
            parsedUri = parsed,
            groupBunkerManager = groupBunkerManager,
            fixedChatRoomId = chatRoomId,
            fixedGroupName = groupName,
            fixedSignAs = signAs,
            fixedIdentityLabel = identityLabel,
            fixedSigningPubKey = displaySigningPubKey,
            onConnected = {
                pendingConnectUri = null
                bunkerNotifier(connectedMsg)
            },
            onDismiss = { pendingConnectUri = null },
        )
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.spacing.space200),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            bunkerError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (activeBunker == null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                ) {
                    if (isQrCodeScannerAvailable) {
                        FilledTonalButton(
                            onClick = {
                                bunkerError = null
                                showQrScanner = true
                            },
                        ) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                            Text(text = stringResource(Res.string.group_bunker_scan_qr))
                        }
                        OutlinedButton(
                            onClick = {
                                bunkerError = null
                                showPasteDialog = true
                            },
                        ) {
                            Icon(Icons.Default.ContentPaste, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                            Text(text = stringResource(Res.string.group_bunker_paste_connect))
                        }
                    } else {
                        FilledTonalButton(
                            onClick = {
                                bunkerError = null
                                showPasteDialog = true
                            },
                        ) {
                            Icon(Icons.Default.ContentPaste, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                            Text(text = stringResource(Res.string.group_bunker_paste_connect))
                        }
                    }
                }
                TextButton(
                    onClick = {
                        bunkerError = null
                        showManualBunkerUri = true
                        bunkerScope.launch {
                            groupBunkerManager.startBunker(chatRoomId, signAs = signAs)
                                .onFailure {
                                    showManualBunkerUri = false
                                    bunkerError = it.message
                                }
                        }
                    },
                ) {
                    Text(text = stringResource(Res.string.group_bunker_manual_toggle_show))
                }
            } else {
                Text(
                    text = listOfNotNull(
                        stringResource(Res.string.group_bunker_connected_apps, activeBunker.pairedClientCount),
                        activeBunker.lastStatus,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        Res.string.group_bunker_signing_as_label,
                        formatStoredSecretNpub(activeBunker.groupSigningPubKey),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                activeBunker.connectedClients.forEach { connected ->
                    val shortKey = "${connected.clientPubKey.take(12)}…"
                    val appLabel = connected.name ?: stringResource(Res.string.group_bunker_unnamed_app, shortKey)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = appLabel,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = shortKey,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = {
                                bunkerScope.launch {
                                    groupBunkerManager.revokeClient(chatRoomId, connected.clientPubKey, signAs = signAs)
                                }
                            },
                        ) {
                            Text(text = stringResource(Res.string.group_bunker_revoke_app))
                        }
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                ) {
                    if (isQrCodeScannerAvailable) {
                        FilledTonalButton(
                            onClick = {
                                bunkerError = null
                                showQrScanner = true
                            },
                        ) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                            Text(text = stringResource(Res.string.group_bunker_scan_qr))
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            bunkerError = null
                            showPasteDialog = true
                        },
                    ) {
                        Icon(Icons.Default.ContentPaste, contentDescription = Decorative)
                        Spacer(Modifier.width(MaterialTheme.spacing.space100))
                        Text(text = stringResource(Res.string.group_bunker_paste_connect))
                    }
                    TextButton(
                        onClick = {
                            showManualBunkerUri = false
                            bunkerScope.launch {
                                groupBunkerManager.stopBunker(chatRoomId, signAs = signAs)
                            }
                        },
                    ) {
                        Text(text = stringResource(Res.string.group_bunker_stop))
                    }
                }
                val uriVisible = showManualBunkerUri || activeBunker.pairedClientCount == 0
                if (uriVisible) {
                    Text(
                        text = activeBunker.bunkerUri,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                    ) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(activeBunker.bunkerUri))
                                ClipboardExpiry.clearLater(clipboard, activeBunker.bunkerUri)
                                bunkerNotifier(copiedMsg)
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                            Text(text = stringResource(Res.string.group_bunker_copy_uri))
                        }
                        if (activeBunker.pairedClientCount > 0) {
                            TextButton(onClick = { showManualBunkerUri = false }) {
                                Text(text = stringResource(Res.string.group_bunker_manual_toggle_hide))
                            }
                        }
                    }
                } else {
                    TextButton(onClick = { showManualBunkerUri = true }) {
                        Text(text = stringResource(Res.string.group_bunker_manual_show_uri))
                    }
                }
            }
        }
    }
}
