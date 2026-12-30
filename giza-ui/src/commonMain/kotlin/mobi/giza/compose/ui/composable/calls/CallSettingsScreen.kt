package mobi.giza.compose.ui.composable.calls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import mobi.giza.compose.calls.CallSettings
import mobi.giza.compose.calls.CallSettingsStore
import mobi.giza.compose.calls.IceServer
import mobi.giza.compose.database.model.CallPreferences
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.call_settings
import mobi.giza.compose.resources.call_settings_could_not_save
import mobi.giza.compose.resources.call_settings_group_ring
import mobi.giza.compose.resources.call_settings_group_ring_supporting
import mobi.giza.compose.resources.call_settings_problem_credentials
import mobi.giza.compose.resources.call_settings_problem_stun
import mobi.giza.compose.resources.call_settings_problem_turn
import mobi.giza.compose.resources.call_settings_save
import mobi.giza.compose.resources.call_settings_saved
import mobi.giza.compose.resources.call_settings_servers
import mobi.giza.compose.resources.call_settings_servers_supporting
import mobi.giza.compose.resources.call_settings_stun
import mobi.giza.compose.resources.call_settings_stun_default
import mobi.giza.compose.resources.call_settings_turn
import mobi.giza.compose.resources.call_settings_turn_password
import mobi.giza.compose.resources.call_settings_turn_username
import mobi.giza.compose.resources.call_settings_who
import mobi.giza.compose.resources.call_settings_who_chats
import mobi.giza.compose.resources.call_settings_who_chats_supporting
import mobi.giza.compose.resources.call_settings_who_nobody
import mobi.giza.compose.resources.call_settings_who_nobody_supporting
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private sealed interface CallSettingsUIState {
    data object Loading : CallSettingsUIState
    data class Loaded(val preferences: CallPreferences) : CallSettingsUIState
}

/**
 * An identity's call settings (docs/p2p-voice-calls.md, D1 and D4): who can call it, and the STUN
 * and TURN servers its calls use. A choice of who is saved as it is made; the servers together,
 * once checked, with what is wrong said beside the field. No error state of its own: the setting
 * is one row in the local database, and a read that fails there fails for every screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallSettingsScreen(
    activeUserPublicKey: String,
    store: CallSettingsStore,
    onNavigateBack: () -> Unit,
    persistenceScope: CoroutineScope? = null,
) {
    val preferences by remember(activeUserPublicKey) { store.observe(activeUserPublicKey) }.collectAsState(initial = null)
    val uiState = preferences?.let { CallSettingsUIState.Loaded(it) } ?: CallSettingsUIState.Loading
    val compositionScope = rememberCoroutineScope()
    val writeScope = persistenceScope ?: compositionScope
    val notify = rememberNotifier(writeScope)
    val saveFailed = stringResource(Res.string.call_settings_could_not_save)
    val saved = stringResource(Res.string.call_settings_saved)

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
                title = { Text(stringResource(Res.string.call_settings)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).readableContent().verticalScroll(rememberScrollState())) {
            ScreenStateTransition(uiState) { state ->
                when (state) {
                    CallSettingsUIState.Loading -> LoadingDataIndicator()
                    is CallSettingsUIState.Loaded -> Column {
                        SectionTitle(stringResource(Res.string.call_settings_who))
                        Column(modifier = Modifier.selectableGroup()) {
                            WhoRow(
                                headline = stringResource(Res.string.call_settings_who_chats),
                                supporting = stringResource(Res.string.call_settings_who_chats_supporting),
                                selected = state.preferences.whoCanCall != CallPreferences.WHO_NOBODY,
                            ) { save { store.setWhoCanCall(activeUserPublicKey, CallPreferences.WHO_CHATS) } }
                            WhoRow(
                                headline = stringResource(Res.string.call_settings_who_nobody),
                                supporting = stringResource(Res.string.call_settings_who_nobody_supporting),
                                selected = state.preferences.whoCanCall == CallPreferences.WHO_NOBODY,
                            ) { save { store.setWhoCanCall(activeUserPublicKey, CallPreferences.WHO_NOBODY) } }
                        }
                        // A group call rings, or is shown quietly (docs/p2p-group-calls.md, G6).
                        val ringsAtAll = state.preferences.whoCanCall != CallPreferences.WHO_NOBODY
                        ListItem(
                            modifier = Modifier.toggleable(
                                value = state.preferences.ringForGroupCalls,
                                enabled = ringsAtAll,
                                role = Role.Switch,
                                onValueChange = { ring -> save { store.setRingForGroupCalls(activeUserPublicKey, ring) } },
                            ),
                            headlineContent = { Text(stringResource(Res.string.call_settings_group_ring)) },
                            supportingContent = { Text(stringResource(Res.string.call_settings_group_ring_supporting)) },
                            trailingContent = { Switch(checked = state.preferences.ringForGroupCalls, onCheckedChange = null, enabled = ringsAtAll) },
                        )
                        ServerFields(state.preferences) { stun, turn, username, password, onProblem ->
                            save {
                                val problem = store.setServers(activeUserPublicKey, stun, turn, username, password)
                                onProblem(problem)
                                if (problem == null) notify(saved)
                            }
                        }
                    }
                }
            }
        }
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
private fun ServerFields(
    preferences: CallPreferences,
    onSave: (stun: String, turn: String, username: String, password: String, onProblem: (CallSettings.Problem?) -> Unit) -> Unit,
) {
    var stun by remember { mutableStateOf(preferences.stunServer.orEmpty()) }
    var turn by remember { mutableStateOf(preferences.turnServer.orEmpty()) }
    var username by remember { mutableStateOf(preferences.turnUsername.orEmpty()) }
    var password by remember { mutableStateOf(preferences.turnCredential.orEmpty()) }
    var problem by remember { mutableStateOf<CallSettings.Problem?>(null) }
    // A problem belongs to what was saved: editing a field clears it.
    LaunchedEffect(stun, turn, username, password) { problem = null }

    SectionTitle(stringResource(Res.string.call_settings_servers))
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.screenMargin),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        Text(
            text = stringResource(Res.string.call_settings_servers_supporting),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = stun,
            onValueChange = { stun = it },
            label = { Text(stringResource(Res.string.call_settings_stun)) },
            placeholder = { Text(IceServer.DEFAULT_STUN.first().url) },
            supportingText = {
                Text(
                    if (problem == CallSettings.Problem.STUN_URL) {
                        stringResource(Res.string.call_settings_problem_stun)
                    } else {
                        stringResource(Res.string.call_settings_stun_default, IceServer.DEFAULT_STUN.first().url)
                    },
                )
            },
            isError = problem == CallSettings.Problem.STUN_URL,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = turn,
            onValueChange = { turn = it },
            label = { Text(stringResource(Res.string.call_settings_turn)) },
            supportingText = if (problem == CallSettings.Problem.TURN_URL) {
                { Text(stringResource(Res.string.call_settings_problem_turn)) }
            } else {
                null
            },
            isError = problem == CallSettings.Problem.TURN_URL,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text(stringResource(Res.string.call_settings_turn_username)) },
            isError = problem == CallSettings.Problem.TURN_CREDENTIALS,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text(stringResource(Res.string.call_settings_turn_password)) },
            supportingText = if (problem == CallSettings.Problem.TURN_CREDENTIALS) {
                { Text(stringResource(Res.string.call_settings_problem_credentials)) }
            } else {
                null
            },
            isError = problem == CallSettings.Problem.TURN_CREDENTIALS,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onSave(stun, turn, username, password) { problem = it } }) {
            Text(stringResource(Res.string.call_settings_save))
        }
    }
}
