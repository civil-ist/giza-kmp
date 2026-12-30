package mobi.giza.compose.ui.composable.nearby

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.MeshBroadcast
import mobi.giza.compose.mesh.MeshRuntime
import mobi.giza.compose.mesh.NearbyPeer
import mobi.giza.compose.mesh.bitchat.BitchatChat
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.bitchat_block_confirm
import mobi.giza.compose.resources.bitchat_block_sender
import mobi.giza.compose.resources.bitchat_block_text
import mobi.giza.compose.resources.bitchat_block_title
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.nearby_public_room
import mobi.giza.compose.resources.nearby_room_bytes_left
import mobi.giza.compose.resources.nearby_room_could_not_load
import mobi.giza.compose.resources.nearby_room_empty
import mobi.giza.compose.resources.nearby_room_hint
import mobi.giza.compose.resources.nearby_room_no_one_in_range
import mobi.giza.compose.resources.nearby_room_off
import mobi.giza.compose.resources.nearby_room_public_note
import mobi.giza.compose.resources.nearby_room_send
import mobi.giza.compose.resources.nearby_room_you
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private sealed interface NearbyRoomUIState {
    data object Loading : NearbyRoomUIState
    data object Failed : NearbyRoomUIState
    data class Loaded(val posts: List<MeshBroadcast>) : NearbyRoomUIState
}

/**
 * bitchat's public mesh channel (docs/bluetooth-mesh.md, D15): read by everyone nearby, relayed by
 * strangers, never encrypted, and labelled so above the posts and in the composer. Posts are kept a
 * day. The composer counts down to bitchat's compression threshold, since a longer post is
 * compressed and a stock iPhone may then fail to verify it (check 10).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyRoomScreen(
    activeUserPublicKey: String,
    mesh: MeshRuntime,
    onNavigateBack: () -> Unit,
    persistenceScope: CoroutineScope? = null,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val postsFlow = remember(activeUserPublicKey, attempt) {
        mesh.conversations.observeBroadcasts(activeUserPublicKey)
            .map<List<MeshBroadcast>, NearbyRoomUIState> { NearbyRoomUIState.Loaded(it) }
            .catch { emit(NearbyRoomUIState.Failed) }
    }
    val uiState by postsFlow.collectAsState(initial = NearbyRoomUIState.Loading)
    val chat by mesh.bitchat.collectAsState()
    val inRange by mesh.nearbyPeers.collectAsState()
    val compositionScope = rememberCoroutineScope()
    val writeScope = persistenceScope ?: compositionScope
    val notify = rememberNotifier(writeScope)
    val noOne = stringResource(Res.string.nearby_room_no_one_in_range)
    var blocking by remember { mutableStateOf<NearbyPeer?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.nearby_public_room)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        ScreenStateTransition(uiState, modifier = Modifier.padding(innerPadding).readableContent().imePadding()) { state ->
            when (state) {
                NearbyRoomUIState.Loading -> LoadingDataIndicator()
                NearbyRoomUIState.Failed -> ErrorState(
                    message = stringResource(Res.string.nearby_room_could_not_load),
                    onRetry = { attempt++ },
                )
                is NearbyRoomUIState.Loaded -> Column(modifier = Modifier.fillMaxSize()) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
                        ListItem(
                            leadingContent = { Icon(Icons.Default.Public, contentDescription = Decorative) },
                            headlineContent = { Text(stringResource(Res.string.nearby_room_public_note)) },
                        )
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (state.posts.isEmpty()) {
                            EmptyState(message = stringResource(Res.string.nearby_room_empty), icon = Icons.Default.Public)
                        } else {
                            val listState = rememberLazyListState()
                            LaunchedEffect(state.posts.size) { listState.animateScrollToItem(state.posts.lastIndex) }
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.compactPadding)) {
                                items(state.posts, key = { it.id }) { post ->
                                    val sender = inRange.firstOrNull { it.fingerprint == post.senderFingerprint }
                                    ListItem(
                                        overlineContent = { Text(if (post.isMine) stringResource(Res.string.nearby_room_you) else post.nickname) },
                                        headlineContent = { Text(post.content) },
                                        trailingContent = if (sender == null || post.isMine) null else ({
                                            IconButton(onClick = { blocking = sender }) {
                                                Icon(Icons.Default.Block, contentDescription = stringResource(Res.string.bitchat_block_sender, post.nickname))
                                            }
                                        }),
                                    )
                                }
                            }
                        }
                    }
                    if (chat == null) {
                        Text(
                            text = stringResource(Res.string.nearby_room_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.screenMargin),
                        )
                    }
                    Composer(
                        hint = stringResource(Res.string.nearby_room_hint),
                        sendDescription = stringResource(Res.string.nearby_room_send),
                        maxBytes = BitchatChat.MAX_POST_BYTES,
                        enabled = chat != null,
                        countdown = { left -> stringResource(Res.string.nearby_room_bytes_left, left) },
                    ) { text, done ->
                        val current = chat ?: return@Composer done(false)
                        writeScope.launch {
                            val posted = runCatching { current.post(text) }.getOrDefault(false)
                            if (!posted) notify(noOne)
                            done(posted)
                        }
                    }
                }
            }
        }
    }

    blocking?.let { peer ->
        AlertDialog(
            onDismissRequest = { blocking = null },
            title = { Text(stringResource(Res.string.bitchat_block_title, peer.nickname)) },
            text = { Text(stringResource(Res.string.bitchat_block_text)) },
            confirmButton = {
                TextButton(onClick = {
                    blocking = null
                    writeScope.launch { runCatching { mesh.conversations.setBlocked(activeUserPublicKey, peer.keys(), true) } }
                }) { Text(stringResource(Res.string.bitchat_block_confirm)) }
            },
            dismissButton = { TextButton(onClick = { blocking = null }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}
