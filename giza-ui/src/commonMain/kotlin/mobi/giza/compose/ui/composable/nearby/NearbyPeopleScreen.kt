package mobi.giza.compose.ui.composable.nearby

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.MeshConversation
import mobi.giza.compose.mesh.MeshRuntime
import mobi.giza.compose.mesh.NearbyPeer
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.nearby_people
import mobi.giza.compose.resources.nearby_people_claims
import mobi.giza.compose.resources.nearby_people_connected
import mobi.giza.compose.resources.nearby_people_conversations
import mobi.giza.compose.resources.nearby_people_could_not_load
import mobi.giza.compose.resources.nearby_people_empty
import mobi.giza.compose.resources.nearby_people_in_range
import mobi.giza.compose.resources.nearby_people_uses_app
import mobi.giza.compose.resources.nearby_public_room
import mobi.giza.compose.resources.nearby_public_room_supporting
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.platform.appName
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private sealed interface NearbyPeopleUIState {
    data object Loading : NearbyPeopleUIState
    data object Failed : NearbyPeopleUIState
    data class Loaded(val conversations: List<MeshConversation>) : NearbyPeopleUIState
}

/**
 * Everyone on the mesh who is not a bound contact, and the conversations already had with them
 * (docs/bluetooth-mesh.md, D14). A Giza contact who is nearby is never listed: they talk through
 * their ordinary room. A `0x53` claim is shown as a claim and nothing more.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyPeopleScreen(
    activeUserPublicKey: String,
    mesh: MeshRuntime,
    onOpenConversation: (fingerprint: String) -> Unit,
    onOpenPublicRoom: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val conversationsFlow = remember(activeUserPublicKey, attempt) {
        mesh.conversations.observeConversations(activeUserPublicKey)
            .map<List<MeshConversation>, NearbyPeopleUIState> { NearbyPeopleUIState.Loaded(it) }
            .catch { emit(NearbyPeopleUIState.Failed) }
    }
    val uiState by conversationsFlow.collectAsState(initial = NearbyPeopleUIState.Loading)
    val inRange by mesh.nearbyPeers.collectAsState()
    val scope = rememberCoroutineScope()

    fun open(peer: NearbyPeer) {
        scope.launch {
            mesh.conversations.ensure(activeUserPublicKey, peer.keys())
            onOpenConversation(peer.fingerprint)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.nearby_people)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        ScreenStateTransition(uiState, modifier = Modifier.padding(innerPadding).readableContent()) { state ->
            when (state) {
                NearbyPeopleUIState.Loading -> LoadingDataIndicator()
                NearbyPeopleUIState.Failed -> ErrorState(
                    message = stringResource(Res.string.nearby_people_could_not_load),
                    onRetry = { attempt++ },
                )
                is NearbyPeopleUIState.Loaded -> {
                    val talkedWith = state.conversations.map { it.fingerprint }.toSet()
                    val strangers = inRange.filter { it.fingerprint !in talkedWith }
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        item {
                            ListItem(
                                modifier = Modifier.clickable(onClick = onOpenPublicRoom).minimumInteractiveComponentSize(),
                                leadingContent = { Icon(Icons.Default.Public, contentDescription = Decorative) },
                                headlineContent = { Text(stringResource(Res.string.nearby_public_room)) },
                                supportingContent = { Text(stringResource(Res.string.nearby_public_room_supporting)) },
                            )
                            HorizontalDivider()
                        }
                        if (state.conversations.isEmpty() && strangers.isEmpty()) {
                            item { EmptyState(message = stringResource(Res.string.nearby_people_empty), icon = Icons.Default.Bluetooth) }
                        }
                        if (state.conversations.isNotEmpty()) {
                            item { SectionHeader(stringResource(Res.string.nearby_people_conversations)) }
                            items(state.conversations, key = { "c" + it.fingerprint }) { conversation ->
                                val live = inRange.firstOrNull { it.fingerprint == conversation.fingerprint }
                                PersonRow(
                                    nickname = live?.nickname ?: conversation.nickname,
                                    claimedNpub = live?.claimedNpub ?: conversation.claimedNpub,
                                    giza = live?.giza == true,
                                    connected = live?.connected == true,
                                    onClick = { onOpenConversation(conversation.fingerprint) },
                                )
                            }
                        }
                        if (strangers.isNotEmpty()) {
                            item { SectionHeader(stringResource(Res.string.nearby_people_in_range)) }
                            items(strangers, key = { "p" + it.fingerprint }) { peer ->
                                PersonRow(peer.nickname, peer.claimedNpub, peer.giza, peer.connected) { open(peer) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PersonRow(nickname: String, claimedNpub: String?, giza: Boolean, connected: Boolean, onClick: () -> Unit) {
    val supporting = listOfNotNull(
        claimedNpub?.let { stringResource(Res.string.nearby_people_claims, shortNpub(it)) },
        if (giza) stringResource(Res.string.nearby_people_uses_app, appName()) else null,
        if (connected) stringResource(Res.string.nearby_people_connected) else null,
    ).joinToString(" · ")
    ListItem(
        modifier = Modifier.clickable(onClick = onClick).minimumInteractiveComponentSize(),
        leadingContent = { Icon(Icons.Default.Person, contentDescription = Decorative) },
        headlineContent = { Text(nickname) },
        supportingContent = if (supporting.isEmpty()) null else ({ Text(supporting) }),
    )
}

@Composable
internal fun SectionHeader(text: String) {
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
