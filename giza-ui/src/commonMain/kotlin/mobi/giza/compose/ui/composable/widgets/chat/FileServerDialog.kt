package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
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
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.media.BlossomServerCheck
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.file_server_address
import mobi.giza.compose.resources.file_server_checking
import mobi.giza.compose.resources.file_server_explainer
import mobi.giza.compose.resources.file_server_from_your_list
import mobi.giza.compose.resources.file_server_needs_https
import mobi.giza.compose.resources.file_server_refuses_uploads
import mobi.giza.compose.resources.file_server_title
import mobi.giza.compose.resources.file_server_unreachable
import mobi.giza.compose.resources.peer_to_peer_files_ip
import mobi.giza.compose.resources.peer_to_peer_files_offline
import mobi.giza.compose.resources.remove
import mobi.giza.compose.resources.save
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * The chat's file server, chosen by this person for their own files. docs/p2p-media-webtorrent.md,
 * D8 and D12.
 *
 * Says what peer to peer costs, and what a server changes; suggests the servers the person's own
 * kind-10063 list names; and saves an address only once [check] finds it usable, as the base URL
 * it found. Removing it goes back to peer to peer only. Only files sent after the change are
 * affected, and nothing is uploaded later.
 */
@Composable
internal fun FileServerDialog(
    current: String?,
    suggestions: List<String>,
    check: suspend (String) -> BlossomServerCheck.Result,
    onSave: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(current.orEmpty()) }
    var checking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<BlossomServerCheck.Result?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.file_server_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                Text(stringResource(Res.string.peer_to_peer_files_ip), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(Res.string.peer_to_peer_files_offline), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(Res.string.file_server_explainer), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it
                        problem = null
                    },
                    label = { Text(stringResource(Res.string.file_server_address)) },
                    singleLine = true,
                    isError = problem != null,
                    supportingText = problem?.let { result ->
                        {
                            Text(
                                stringResource(
                                    when (result) {
                                        BlossomServerCheck.Result.NeedsHttps -> Res.string.file_server_needs_https
                                        BlossomServerCheck.Result.RefusesUploads -> Res.string.file_server_refuses_uploads
                                        else -> Res.string.file_server_unreachable
                                    }
                                )
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (suggestions.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.file_server_from_your_list),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    suggestions.forEach { suggestion ->
                        SuggestionChip(
                            onClick = {
                                address = suggestion
                                problem = null
                            },
                            label = { Text(suggestion) },
                        )
                    }
                }
                if (checking) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(MaterialTheme.spacing.space250),
                            strokeWidth = MaterialTheme.spacing.space25,
                        )
                        Text(stringResource(Res.string.file_server_checking), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !checking && address.isNotBlank(),
                onClick = {
                    checking = true
                    scope.launch {
                        val result = check(address)
                        checking = false
                        if (result is BlossomServerCheck.Result.Usable) onSave(result.baseUrl) else problem = result
                    }
                },
            ) { Text(stringResource(Res.string.save)) }
        },
        dismissButton = {
            Row {
                if (current != null) {
                    TextButton(enabled = !checking, onClick = { onSave(null) }) { Text(stringResource(Res.string.remove)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
            }
        },
    )
}
