package mobi.giza.compose.ui.composable.nearby

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.MeshConversation
import mobi.giza.compose.database.model.MeshConversationMessage
import mobi.giza.compose.mesh.MeshRuntime
import mobi.giza.compose.mesh.bitchat.BitchatChat
import mobi.giza.compose.mesh.bitchat.BitchatPeerKeys
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.bitchat_block
import mobi.giza.compose.resources.bitchat_block_confirm
import mobi.giza.compose.resources.bitchat_block_text
import mobi.giza.compose.resources.bitchat_block_title
import mobi.giza.compose.resources.bitchat_claim_note
import mobi.giza.compose.resources.bitchat_conversation_empty
import mobi.giza.compose.resources.bitchat_could_not_load
import mobi.giza.compose.resources.bitchat_disappearing_note
import mobi.giza.compose.resources.bitchat_favourite
import mobi.giza.compose.resources.bitchat_favourited_you
import mobi.giza.compose.resources.bitchat_message_hint
import mobi.giza.compose.resources.bitchat_outbox_full
import mobi.giza.compose.resources.bitchat_send
import mobi.giza.compose.resources.bitchat_state_delivered
import mobi.giza.compose.resources.bitchat_state_failed
import mobi.giza.compose.resources.bitchat_state_read
import mobi.giza.compose.resources.bitchat_state_sent
import mobi.giza.compose.resources.bitchat_state_waiting
import mobi.giza.compose.resources.bitchat_transport_internet
import mobi.giza.compose.resources.bitchat_transport_nearby
import mobi.giza.compose.resources.bitchat_transport_waiting
import mobi.giza.compose.resources.bitchat_unfavourite
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.nearby_could_not_send
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

private sealed interface BitchatConversationUIState {
    data object Loading : BitchatConversationUIState
    data object Failed : BitchatConversationUIState
    data class Loaded(val conversation: MeshConversation, val messages: List<MeshConversationMessage>) : BitchatConversationUIState
}

/**
 * A conversation with a bitchat user (docs/bluetooth-mesh.md, D14). Its header says how a line will
 * travel now -- nearby, over the internet for a mutual favourite, or waiting until the two meet -- and
 * its actions favourite and block. Lines are text only, and the person's timer applies to this
 * phone's copies alone, which the screen says once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BitchatConversationScreen(
    activeUserPublicKey: String,
    fingerprint: String,
    mesh: MeshRuntime,
    onNavigateBack: () -> Unit,
    persistenceScope: CoroutineScope? = null,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val stateFlow = remember(activeUserPublicKey, fingerprint, attempt) {
        combine(
            mesh.conversations.observeConversation(activeUserPublicKey, fingerprint),
            mesh.conversations.observeMessages(activeUserPublicKey, fingerprint),
        ) { conversation, messages ->
            if (conversation == null) BitchatConversationUIState.Failed
            else BitchatConversationUIState.Loaded(conversation, messages)
        }.catch { emit(BitchatConversationUIState.Failed) }
    }
    val uiState by stateFlow.collectAsState(initial = BitchatConversationUIState.Loading)
    val chat by mesh.bitchat.collectAsState()
    val inRange by mesh.nearbyPeers.collectAsState()
    val compositionScope = rememberCoroutineScope()
    val writeScope = persistenceScope ?: compositionScope
    val notify = rememberNotifier(writeScope)
    val outboxFull = stringResource(Res.string.bitchat_outbox_full)
    val couldNotSend = stringResource(Res.string.nearby_could_not_send)
    var confirmBlock by remember { mutableStateOf(false) }
    val loaded = uiState as? BitchatConversationUIState.Loaded
    val nearby = inRange.any { it.fingerprint == fingerprint }

    // The person has seen what is on screen: theirs are read, and read receipts go where a leg is open.
    val newestTheirs = loaded?.messages?.lastOrNull { !it.isMine }?.id
    LaunchedEffect(newestTheirs, chat) {
        val upTo = newestTheirs ?: return@LaunchedEffect
        runCatching { chat?.markRead(fingerprint, upTo) ?: mesh.conversations.markRead(activeUserPublicKey, fingerprint, upTo) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(loaded?.conversation?.nickname.orEmpty())
                        loaded?.conversation?.let { conversation ->
                            Text(
                                text = stringResource(
                                    when {
                                        nearby -> Res.string.bitchat_transport_nearby
                                        conversation.mutualFavourite -> Res.string.bitchat_transport_internet
                                        else -> Res.string.bitchat_transport_waiting
                                    },
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
                actions = {
                    loaded?.conversation?.let { conversation ->
                        IconButton(onClick = {
                            writeScope.launch {
                                val on = !conversation.favouritedByMe
                                runCatching { chat?.setFavourite(fingerprint, on) ?: mesh.conversations.setFavourite(activeUserPublicKey, fingerprint, on) }
                            }
                        }) {
                            Icon(
                                if (conversation.favouritedByMe) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = stringResource(
                                    if (conversation.favouritedByMe) Res.string.bitchat_unfavourite else Res.string.bitchat_favourite,
                                ),
                            )
                        }
                        IconButton(onClick = { confirmBlock = true }) {
                            Icon(Icons.Default.Block, contentDescription = stringResource(Res.string.bitchat_block))
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        ScreenStateTransition(uiState, modifier = Modifier.padding(innerPadding).readableContent().imePadding()) { state ->
            when (state) {
                BitchatConversationUIState.Loading -> LoadingDataIndicator()
                BitchatConversationUIState.Failed -> ErrorState(
                    message = stringResource(Res.string.bitchat_could_not_load),
                    onRetry = { attempt++ },
                )
                is BitchatConversationUIState.Loaded -> Column(modifier = Modifier.fillMaxSize()) {
                    Notes(state.conversation)
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (state.messages.isEmpty()) {
                            EmptyState(message = stringResource(Res.string.bitchat_conversation_empty))
                        } else {
                            val listState = rememberLazyListState()
                            LaunchedEffect(state.messages.size) { listState.animateScrollToItem(state.messages.lastIndex) }
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                            ) {
                                items(state.messages, key = { it.id }) { Line(it) }
                            }
                        }
                    }
                    Composer(
                        hint = stringResource(Res.string.bitchat_message_hint),
                        sendDescription = stringResource(Res.string.bitchat_send),
                        maxBytes = null,
                    ) { text, done ->
                        writeScope.launch {
                            val result = runCatching {
                                chat?.send(fingerprint, text)
                                    ?: if (mesh.conversations.queue(activeUserPublicKey, fingerprint, text) != null) BitchatChat.Sent.QUEUED else BitchatChat.Sent.OUTBOX_FULL
                            }
                            when (result.getOrNull()) {
                                null -> notify(couldNotSend)
                                BitchatChat.Sent.OUTBOX_FULL -> notify(outboxFull)
                                else -> Unit
                            }
                            // Kept in the field unless it is now a line, queued or sent.
                            done(result.getOrNull().let { it != null && it != BitchatChat.Sent.OUTBOX_FULL })
                        }
                    }
                }
            }
        }
    }

    val conversation = loaded?.conversation
    if (confirmBlock && conversation != null) {
        AlertDialog(
            onDismissRequest = { confirmBlock = false },
            title = { Text(stringResource(Res.string.bitchat_block_title, conversation.nickname)) },
            text = { Text(stringResource(Res.string.bitchat_block_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmBlock = false
                    writeScope.launch {
                        runCatching { mesh.conversations.setBlocked(activeUserPublicKey, conversation.keys(), true) }
                    }
                    onNavigateBack()
                }) { Text(stringResource(Res.string.bitchat_block_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmBlock = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

private fun MeshConversation.keys() = BitchatPeerKeys.fromHex(noisePublicKey, signingPublicKey, nickname)

@Composable
private fun Notes(conversation: MeshConversation) {
    val notes = listOfNotNull(
        conversation.claimedNpub?.let { stringResource(Res.string.bitchat_claim_note, shortNpub(it)) },
        if (conversation.favouritedMe) stringResource(Res.string.bitchat_favourited_you) else null,
        stringResource(Res.string.bitchat_disappearing_note),
    )
    for (note in notes) {
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.screenMargin, vertical = MaterialTheme.spacing.compactPadding),
        )
    }
}

@Composable
private fun Line(message: MeshConversationMessage) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.screenMargin),
        horizontalArrangement = if (message.isMine) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = if (message.isMine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (message.isMine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        ) {
            Column(modifier = Modifier.padding(MaterialTheme.spacing.containerPadding)) {
                Text(message.content, style = MaterialTheme.typography.bodyLarge)
                if (message.isMine) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.compactPadding)) {
                        // A waiting line may already be committed to the mesh; it has not travelled yet.
                        val went = message.state != MeshConversationMessage.QUEUED && message.state != MeshConversationMessage.FAILED
                        if (went && message.transport == MeshConversationMessage.TRANSPORT_MESH) TravelledNearbyIcon()
                        Text(
                            text = stringResource(
                                when (message.state) {
                                    MeshConversationMessage.QUEUED -> Res.string.bitchat_state_waiting
                                    MeshConversationMessage.SENT -> Res.string.bitchat_state_sent
                                    MeshConversationMessage.DELIVERED -> Res.string.bitchat_state_delivered
                                    MeshConversationMessage.READ -> Res.string.bitchat_state_read
                                    else -> Res.string.bitchat_state_failed
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A text field and a send button. With [maxBytes], it counts down the UTF-8 bytes left and refuses
 * past it, for the public room's uncompressed posts (D15).
 *
 * [onSend] gets the text and a callback to call once it knows: true when the text is now a line
 * (queued, sent or posted), which clears the field, and false when it is not, which keeps it, so a
 * full outbox or a post with nobody in range loses nothing the person typed. One send at a time.
 */
@Composable
internal fun Composer(
    hint: String,
    sendDescription: String,
    maxBytes: Int?,
    enabled: Boolean = true,
    countdown: (@Composable (Int) -> String)? = null,
    onSend: (text: String, done: (kept: Boolean) -> Unit) -> Unit,
) {
    var draft by remember { mutableStateOf(String()) }
    var sending by remember { mutableStateOf(false) }
    val bytes = draft.encodeToByteArray().size
    val fits = maxBytes == null || bytes <= maxBytes
    Row(
        modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.compactPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            enabled = enabled,
            modifier = Modifier.weight(1f),
            placeholder = { Text(hint) },
            isError = !fits,
            supportingText = if (maxBytes != null && countdown != null) ({ Text(countdown(maxBytes - bytes)) }) else null,
        )
        IconButton(
            onClick = {
                val text = draft.trim()
                if (text.isNotEmpty() && fits && !sending) {
                    sending = true
                    onSend(text) { kept ->
                        sending = false
                        // Only what was sent: anything typed since stays.
                        if (kept && draft.trim() == text) draft = String()
                    }
                }
            },
            enabled = enabled && draft.isNotBlank() && fits && !sending,
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = sendDescription)
        }
    }
}
