package mobi.giza.compose.ui.composable.nearby

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.People
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.MeshPreferences
import mobi.giza.compose.mesh.MeshSettingsStore
import mobi.giza.compose.mesh.MeshStatus
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.nearby_battery_note
import mobi.giza.compose.resources.nearby_bitchat_chat
import mobi.giza.compose.resources.nearby_bitchat_chat_supporting
import mobi.giza.compose.resources.nearby_bitchat_section
import mobi.giza.compose.resources.nearby_name
import mobi.giza.compose.resources.nearby_name_save
import mobi.giza.compose.resources.nearby_name_supporting
import mobi.giza.compose.resources.nearby_name_too_long
import mobi.giza.compose.resources.nearby_people
import mobi.giza.compose.resources.nearby_people_supporting
import mobi.giza.compose.resources.nearby_contacts_in_range
import mobi.giza.compose.resources.nearby_could_not_save
import mobi.giza.compose.resources.nearby_enabled
import mobi.giza.compose.resources.nearby_enabled_supporting
import mobi.giza.compose.resources.nearby_gateway
import mobi.giza.compose.resources.nearby_gateway_supporting
import mobi.giza.compose.resources.nearby_permission_denied
import mobi.giza.compose.resources.nearby_phones_in_range
import mobi.giza.compose.resources.nearby_remote_signer_note
import mobi.giza.compose.resources.nearby_settings
import mobi.giza.compose.resources.nearby_who
import mobi.giza.compose.resources.nearby_who_anyone
import mobi.giza.compose.resources.nearby_who_anyone_confirm
import mobi.giza.compose.resources.nearby_who_anyone_confirm_text
import mobi.giza.compose.resources.nearby_who_anyone_confirm_title
import mobi.giza.compose.resources.nearby_who_anyone_supporting
import mobi.giza.compose.resources.nearby_who_contacts
import mobi.giza.compose.resources.nearby_who_contacts_supporting
import mobi.giza.compose.resources.travelled_over_bluetooth
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.platform.rememberBluetoothPermission
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private sealed interface NearbySettingsUIState {
    data object Loading : NearbySettingsUIState
    data class Loaded(val preferences: MeshPreferences) : NearbySettingsUIState
}

/**
 * An identity's nearby-messaging settings (docs/bluetooth-mesh.md, Phase 7): whether its phone uses
 * Bluetooth at all, who can find it, what is nearby now, and what it costs. Turning it on asks for the
 * permission first. *Anyone nearby* asks before it is chosen, because it is the one choice that puts
 * the public key on the air (D13). No error state of its own: the setting is one local row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbySettingsScreen(
    activeUserPublicKey: String,
    store: MeshSettingsStore,
    status: StateFlow<MeshStatus>,
    /** True for a profile whose key is behind a remote signer: groupmates only (D4). */
    remoteSigner: Boolean,
    onNavigateBack: () -> Unit,
    /** Opens the Nearby people list (D14), shown while talking with bitchat users is on. */
    onOpenPeople: () -> Unit = {},
    persistenceScope: CoroutineScope? = null,
) {
    val preferences by remember(activeUserPublicKey) { store.observe(activeUserPublicKey) }.collectAsState(initial = null)
    val meshStatus by status.collectAsState()
    val uiState = preferences?.let { NearbySettingsUIState.Loaded(it) } ?: NearbySettingsUIState.Loading
    val compositionScope = rememberCoroutineScope()
    val writeScope = persistenceScope ?: compositionScope
    val notify = rememberNotifier(writeScope)
    val saveFailed = stringResource(Res.string.nearby_could_not_save)
    val permissionDenied = stringResource(Res.string.nearby_permission_denied)
    val nameTooLong = stringResource(Res.string.nearby_name_too_long, MeshSettingsStore.MAX_NEARBY_NAME_BYTES)
    val permission = rememberBluetoothPermission()
    var confirmAnyone by remember { mutableStateOf(false) }

    fun save(block: suspend () -> Unit) {
        writeScope.launch(Dispatchers.IO + NonCancellable) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                notify(saveFailed)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.nearby_settings)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).readableContent().verticalScroll(rememberScrollState())) {
            ScreenStateTransition(uiState) { state ->
                when (state) {
                    NearbySettingsUIState.Loading -> LoadingDataIndicator()
                    is NearbySettingsUIState.Loaded -> Column {
                        val prefs = state.preferences
                        ListItem(
                            modifier = Modifier.toggleable(value = prefs.enabled, role = Role.Switch) { on ->
                                if (!on) {
                                    save { store.setEnabled(activeUserPublicKey, false) }
                                } else {
                                    permission.request { granted ->
                                        if (granted) save { store.setEnabled(activeUserPublicKey, true) }
                                        else writeScope.launch { notify(permissionDenied) }
                                    }
                                }
                            },
                            headlineContent = { Text(stringResource(Res.string.nearby_enabled)) },
                            supportingContent = { Text(stringResource(Res.string.nearby_enabled_supporting)) },
                            trailingContent = { Switch(checked = prefs.enabled, onCheckedChange = null) },
                        )
                        if (prefs.enabled) {
                            (meshStatus as? MeshStatus.Running)?.let { running ->
                                ListItem(
                                    headlineContent = { Text(stringResource(Res.string.nearby_contacts_in_range, running.contactsNearby)) },
                                    supportingContent = { Text(stringResource(Res.string.nearby_phones_in_range, running.peersInRange)) },
                                )
                            }
                        }
                        SectionTitle(stringResource(Res.string.nearby_who))
                        Column(modifier = Modifier.selectableGroup()) {
                            WhoRow(
                                headline = stringResource(Res.string.nearby_who_contacts),
                                supporting = stringResource(Res.string.nearby_who_contacts_supporting),
                                selected = prefs.visibility != MeshPreferences.VISIBLE_TO_ANYONE,
                            ) { save { store.setVisibility(activeUserPublicKey, MeshPreferences.VISIBLE_TO_CONTACTS) } }
                            WhoRow(
                                headline = stringResource(Res.string.nearby_who_anyone),
                                supporting = stringResource(Res.string.nearby_who_anyone_supporting),
                                selected = prefs.visibility == MeshPreferences.VISIBLE_TO_ANYONE,
                            ) { if (prefs.visibility != MeshPreferences.VISIBLE_TO_ANYONE) confirmAnyone = true }
                        }
                        ListItem(
                            modifier = Modifier.toggleable(value = prefs.gateway, role = Role.Switch) { on ->
                                save { store.setGateway(activeUserPublicKey, on) }
                            },
                            headlineContent = { Text(stringResource(Res.string.nearby_gateway)) },
                            supportingContent = { Text(stringResource(Res.string.nearby_gateway_supporting)) },
                            trailingContent = { Switch(checked = prefs.gateway, onCheckedChange = null) },
                        )
                        SectionTitle(stringResource(Res.string.nearby_bitchat_section))
                        ListItem(
                            modifier = Modifier.toggleable(value = prefs.bitchatChat, role = Role.Switch) { on ->
                                save { store.setBitchatChat(activeUserPublicKey, on) }
                            },
                            headlineContent = { Text(stringResource(Res.string.nearby_bitchat_chat)) },
                            supportingContent = { Text(stringResource(Res.string.nearby_bitchat_chat_supporting)) },
                            trailingContent = { Switch(checked = prefs.bitchatChat, onCheckedChange = null) },
                        )
                        if (prefs.bitchatChat) {
                            NearbyNameField(prefs.nearbyName) { name ->
                                if ((name?.trim()?.encodeToByteArray()?.size ?: 0) > MeshSettingsStore.MAX_NEARBY_NAME_BYTES) {
                                    writeScope.launch { notify(nameTooLong) }
                                } else {
                                    save { store.setNearbyName(activeUserPublicKey, name) }
                                }
                            }
                            ListItem(
                                modifier = Modifier.clickable(onClick = onOpenPeople).minimumInteractiveComponentSize(),
                                leadingContent = { Icon(Icons.Default.People, contentDescription = Decorative) },
                                headlineContent = { Text(stringResource(Res.string.nearby_people)) },
                                supportingContent = { Text(stringResource(Res.string.nearby_people_supporting)) },
                            )
                        }
                        if (remoteSigner) Note(stringResource(Res.string.nearby_remote_signer_note))
                        Note(stringResource(Res.string.nearby_battery_note))
                    }
                }
            }
        }
    }

    if (confirmAnyone) {
        AlertDialog(
            onDismissRequest = { confirmAnyone = false },
            title = { Text(stringResource(Res.string.nearby_who_anyone_confirm_title)) },
            text = { Text(stringResource(Res.string.nearby_who_anyone_confirm_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmAnyone = false
                    save { store.setVisibility(activeUserPublicKey, MeshPreferences.VISIBLE_TO_ANYONE) }
                }) { Text(stringResource(Res.string.nearby_who_anyone_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmAnyone = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(
            start = MaterialTheme.spacing.screenMargin,
            end = MaterialTheme.spacing.screenMargin,
            top = MaterialTheme.spacing.sectionGap,
            bottom = MaterialTheme.spacing.relatedGap,
        ),
    )
}

/** The announce nickname while talking with bitchat users is on; blank goes back to the random label. */
@Composable
private fun NearbyNameField(saved: String?, onSave: (String?) -> Unit) {
    var name by remember(saved) { mutableStateOf(saved.orEmpty()) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.screenMargin, vertical = MaterialTheme.spacing.relatedGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.weight(1f),
            singleLine = true,
            label = { Text(stringResource(Res.string.nearby_name)) },
            supportingText = { Text(stringResource(Res.string.nearby_name_supporting)) },
            isError = name.trim().encodeToByteArray().size > MeshSettingsStore.MAX_NEARBY_NAME_BYTES,
        )
        TextButton(onClick = { onSave(name.ifBlank { null }) }, enabled = name != saved.orEmpty()) {
            Text(stringResource(Res.string.nearby_name_save))
        }
    }
}

@Composable
private fun WhoRow(headline: String, supporting: String, selected: Boolean, onSelect: () -> Unit) {
    ListItem(
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        headlineContent = { Text(headline) },
        supportingContent = { Text(supporting) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = MaterialTheme.spacing.screenMargin, vertical = MaterialTheme.spacing.relatedGap),
    )
}

/** The mark beside a line's time when it travelled over Bluetooth (D12): state the text does not repeat. */
@Composable
fun TravelledNearbyIcon() {
    Icon(
        Icons.Default.Bluetooth,
        contentDescription = stringResource(Res.string.travelled_over_bluetooth),
        modifier = Modifier.size(MaterialTheme.typography.labelSmall.lineHeight.value.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
