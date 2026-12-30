package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.nostr.AgentNotices
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.add_reaction
import mobi.giza.compose.resources.close_thread
import mobi.giza.compose.resources.copy_message
import mobi.giza.compose.resources.could_not_update_reaction
import mobi.giza.compose.resources.message_copied
import mobi.giza.compose.resources.thread_n_replies
import mobi.giza.compose.resources.thread_n_status_updates
import mobi.giza.compose.resources.thread_no_replies_yet
import mobi.giza.compose.resources.thread_one_reply
import mobi.giza.compose.resources.thread_one_status_update
import mobi.giza.compose.resources.thread_reply_placeholder
import mobi.giza.compose.resources.thread_title
import mobi.giza.compose.resources.view_reactions
import mobi.giza.compose.resources.you
import mobi.giza.compose.ui.composable.ChatMessageComposer
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.composable.dismissKeyboardOnTap
import mobi.giza.compose.ui.composable.rememberDismissKeyboard
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.VerticalLazyListScrollbar
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import org.jetbrains.compose.resources.stringResource

/**
 * The half-written reply in each thread of a room, by root event id (docs/thread-screen.md,
 * Phase 1). Held by the room above the layout switch: the thread's screen and its pane are
 * different places in the composition, so a draft kept in either is dropped when a resize moves
 * the thread from one to the other.
 */
@Stable
internal class ThreadDrafts private constructor(private val drafts: MutableMap<String, TextFieldState>) {
    constructor() : this(mutableMapOf())

    /** The draft for a thread, made empty the first time it is asked for. */
    fun forRoot(rootEventId: String): TextFieldState = drafts.getOrPut(rootEventId) { TextFieldState() }

    companion object {
        /** Saves the drafts with something in them, as root id and saved state in turn. */
        val Saver: Saver<ThreadDrafts, Any> = listSaver(
            save = { holder ->
                holder.drafts
                    .filterValues { it.text.isNotEmpty() }
                    .flatMap { (root, state) -> listOf(root, with(TextFieldState.Saver) { save(state) }) }
            },
            restore = { saved ->
                ThreadDrafts(
                    saved.chunked(2).associateTo(mutableMapOf()) { (root, state) ->
                        root as String to (state?.let(TextFieldState.Saver::restore) ?: TextFieldState())
                    },
                )
            },
        )
    }
}

/**
 * A thread as a screen of its own (docs/thread-screen.md, D1): where the window is too narrow
 * for it to sit beside the transcript, it takes the room's place with an app bar and a way
 * back. Back -- the button, the system's, Esc -- closes the thread, and the room is under it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatThreadScreen(
    viewModel: ChatMessageListViewModel,
    activeUserPublicKey: HexKey,
    thread: ChatThreads.ThreadData,
    drafts: ThreadDrafts,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismissKeyboard = rememberDismissKeyboard()
    Scaffold(
        modifier = modifier.imePadding(),
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { ThreadTitle(thread) },
                navigationIcon = {
                    NavigateBackButton {
                        dismissKeyboard()
                        onNavigateBack()
                    }
                },
            )
        },
    ) { innerPadding ->
        ChatThreadContent(
            viewModel = viewModel,
            activeUserPublicKey = activeUserPublicKey,
            thread = thread,
            drafts = drafts,
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .readableContent()
                .fillMaxSize(),
        )
    }
}

/**
 * A thread beside the room's transcript, where the window has room for both (D4). It closes
 * with an X rather than a back arrow: nothing was left to get here.
 */
@Composable
internal fun ChatThreadPane(
    viewModel: ChatMessageListViewModel,
    activeUserPublicKey: HexKey,
    thread: ChatThreads.ThreadData,
    drafts: ThreadDrafts,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismissKeyboard = rememberDismissKeyboard()
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = MaterialTheme.spacing.space100,
                        vertical = MaterialTheme.spacing.space75,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
            ) {
                Box(modifier = Modifier.weight(1f)) { ThreadTitle(thread) }
                IconButton(onClick = {
                    dismissKeyboard()
                    onClose()
                }) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(Res.string.close_thread),
                    )
                }
            }
            HorizontalDivider()
            ChatThreadContent(
                viewModel = viewModel,
                activeUserPublicKey = activeUserPublicKey,
                thread = thread,
                drafts = drafts,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

/** "Thread", and how many replies it has. The same in the app bar and in the pane's header. */
@Composable
private fun ThreadTitle(thread: ChatThreads.ThreadData) {
    Column {
        Text(
            text = stringResource(Res.string.thread_title),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (thread.replyCount > 0 || thread.noticeCount > 0) {
            val replyLabel = when {
                thread.replyCount == 1 -> stringResource(Res.string.thread_one_reply)
                thread.replyCount > 1 -> stringResource(Res.string.thread_n_replies, thread.replyCount)
                thread.noticeCount == 1 -> stringResource(Res.string.thread_one_status_update)
                else -> stringResource(Res.string.thread_n_status_updates, thread.noticeCount)
            }
            Text(
                text = replyLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * A thread's body, with no header: the root message pinned at the top, its chronological
 * replies with a desktop scrollbar, and a full mention-aware composer.
 */
@Composable
private fun ChatThreadContent(
    viewModel: ChatMessageListViewModel,
    activeUserPublicKey: HexKey,
    thread: ChatThreads.ThreadData,
    drafts: ThreadDrafts,
    modifier: Modifier = Modifier,
) {
    val rootEventId = ChatThreads.normalizeEventIdOrNull(thread.root.chatMessage.marmotInnerEventId)
    val listState = rememberLazyListState()
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = LocalSnackbarHostState.current
    val coroutineScope = rememberCoroutineScope()
    val roomState = viewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded
    // The room's decisions, worked out where the list is built (docs/android-performance.md,
    // Phase 2.5); a thread shown without its room's list decides from its own replies.
    val approvalDecisions = roomState?.approvalDecisions
        ?: remember(thread.replies) { AgentApprovals.resolveDecisions(thread.replies) }
    var nowEpochSec by remember(rootEventId) { mutableLongStateOf(Clock.System.now().epochSeconds) }
    val pendingInThread = remember(thread.replies, approvalDecisions, nowEpochSec) {
        AgentApprovals.pendingApprovals(
            messages = thread.replies,
            decisions = approvalDecisions,
            nowEpochSec = nowEpochSec,
        )
    }
    val nextExpiry = remember(pendingInThread) {
        pendingInThread.mapNotNull { it.request.expiresAtEpochSec }.minOrNull()
    }
    LaunchedEffect(nextExpiry) {
        val target = nextExpiry ?: return@LaunchedEffect
        val waitMs = ((target - Clock.System.now().epochSeconds).coerceAtLeast(0L) + 1L) * 1000L
        delay(waitMs)
        nowEpochSec = Clock.System.now().epochSeconds
    }
    val threadPromptKeys = remember(thread.replies) {
        thread.replies
            .asSequence()
            .mapNotNull { AgentApprovals.keyForPromptOrNull(it) }
            .toSet()
    }
    val visibleReplies = remember(thread.replies, threadPromptKeys) {
        thread.replies.filterNot { item ->
            val key = AgentApprovals.keyForReplyOrNull(item)
            key != null && key in threadPromptKeys
        }
    }
    val collapsedReplies = remember(visibleReplies) {
        AgentNotices.collapseConsecutiveAgentNotices(
            messages = visibleReplies,
            newestFirst = false,
        )
    }
    val expandedNoticeRuns = remember(rootEventId) { mutableStateMapOf<Long, Boolean>() }
    val copiedMessageNotice = stringResource(Res.string.message_copied)
    val reactionErrorNotice = stringResource(Res.string.could_not_update_reaction)
    val notify = rememberNotifier(coroutineScope)
    val dismissKeyboard = rememberDismissKeyboard()

    // Opened at its newest reply, not animated there from the root: the animation composed and
    // laid out every reply on the way down, each time a thread opened (docs/android-performance.md,
    // Phase 3.3). A reply that arrives while the thread is open still glides into view.
    var openedAtNewest by remember(rootEventId) { mutableStateOf(false) }
    LaunchedEffect(rootEventId, thread.replies.size, collapsedReplies.size) {
        if (collapsedReplies.isNotEmpty()) {
            // Item 0 is the root message + divider, replies start at index 1,
            // and index collapsedReplies.size + 1 is the bottom spacer.
            if (openedAtNewest) {
                listState.animateScrollToItem(collapsedReplies.size + 1)
            } else {
                listState.scrollToItem(collapsedReplies.size + 1)
                openedAtNewest = true
            }
        }
    }

    KeepThreadAnchoredOnViewportShrink(
        listState = listState,
        resetKey = rootEventId,
    )

    val copyMessage: (LocalChatMessage) -> Unit = { localMsg ->
        val plain = formatChatMessageForClipboard(
            content = localMsg.chatMessage.content,
            resolveName = viewModel::nameFor,
        )
        clipboardManager.setText(AnnotatedString(plain))
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(copiedMessageNotice)
        }
    }

    Column(modifier = modifier) {
        // Root message + chronological replies
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .dismissKeyboardOnTap(dismissKeyboard),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = MaterialTheme.spacing.space125),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
            ) {
                item(key = "thread-root") {
                    Spacer(modifier = Modifier.height(MaterialTheme.spacing.space100))
                    ThreadMessageCard(
                        localChatMessage = thread.root,
                        viewModel = viewModel,
                        isRoot = true,
                        onCopy = { copyMessage(thread.root) },
                        onReactionError = { notify(reactionErrorNotice) },
                    )
                    Spacer(modifier = Modifier.height(MaterialTheme.spacing.space100))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                    ) {
                        val dividerLabel = when {
                            thread.replyCount == 1 -> stringResource(Res.string.thread_one_reply)
                            thread.replyCount > 1 -> stringResource(Res.string.thread_n_replies, thread.replyCount)
                            thread.noticeCount == 1 -> stringResource(Res.string.thread_one_status_update)
                            thread.noticeCount > 1 -> stringResource(Res.string.thread_n_status_updates, thread.noticeCount)
                            else -> stringResource(Res.string.thread_no_replies_yet)
                        }
                        Text(
                            text = dividerLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider(modifier = Modifier.weight(1f))
                    }
                }

                items(
                    items = collapsedReplies,
                    key = { it.stableKey },
                    contentType = {
                        when (it) {
                            is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun -> "agentNoticeRun"
                            is AgentNotices.TranscriptDisplayEntry.Single -> it.message.chatMessage.messageType
                        }
                    },
                ) { entry ->
                    when (entry) {
                        is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun -> {
                            val expanded = expandedNoticeRuns[entry.stableKey] == true
                            AgentNoticeRunRow(
                                run = entry,
                                expanded = expanded,
                                newestFirst = false,
                                onToggle = {
                                    expandedNoticeRuns[entry.stableKey] = !expanded
                                },
                            )
                        }
                        is AgentNotices.TranscriptDisplayEntry.Single -> {
                            val reply = entry.message
                            val approvalRequest = if (reply.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL) {
                                AgentApprovals.decodeRequestOrNull(reply.chatMessage.content)
                            } else {
                                null
                            }
                            when {
                                approvalRequest != null -> {
                                    val resolution = AgentApprovals.resolutionFor(
                                        promptMessage = reply,
                                        request = approvalRequest,
                                        decisions = approvalDecisions,
                                        nowEpochSec = nowEpochSec,
                                    )
                                    AgentApprovalCard(
                                        localChatMessage = reply,
                                        request = approvalRequest,
                                        resolution = resolution,
                                        onDecide = { choice ->
                                            viewModel.sendAgentApprovalDecision(
                                                promptMessage = reply,
                                                request = approvalRequest,
                                                choice = choice,
                                            )
                                        },
                                    )
                                }
                                reply.chatMessage.messageType in ChatMessage.AGENT_NOTICE_TYPES ||
                                    reply.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL_REPLY -> {
                                    RitualNotice(
                                        localChatMessage = reply,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                }
                                else -> {
                                    ThreadMessageCard(
                                        localChatMessage = reply,
                                        viewModel = viewModel,
                                        isRoot = false,
                                        onCopy = { copyMessage(reply) },
                                        onReactionError = { notify(reactionErrorNotice) },
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "thread-bottom-spacer") {
                    Spacer(modifier = Modifier.height(MaterialTheme.spacing.space100))
                }
            }

            VerticalLazyListScrollbar(
                listState = listState,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
            )
        }

        // Pinned pending approvals strip above the thread composer (never buried in scrollback)
        if (pendingInThread.isNotEmpty()) {
            PendingApprovalStrip(
                pending = pendingInThread,
                onOpenItem = { item ->
                    val targetIdx = collapsedReplies.indexOfFirst { it.stableKey == item.message.chatMessage.id }
                    if (targetIdx >= 0) {
                        coroutineScope.launch {
                            listState.animateScrollToItem(targetIdx + 1)
                        }
                    }
                },
                onDeny = { item ->
                    viewModel.sendAgentApprovalDecision(
                        promptMessage = item.message,
                        request = item.request,
                        choice = AgentApprovals.ApprovalChoice.DENY,
                    )
                },
            )
        }

        // Thread reply composer (full @mention picker, pills, paste auto-resolve, Enter-to-send)
        if (rootEventId != null) {
            val threadTextFieldState = drafts.forRoot(rootEventId)
            ChatMessageComposer(
                viewModel = viewModel,
                activeUserPublicKey = activeUserPublicKey,
                textFieldState = threadTextFieldState,
                linkPreviews = viewModel.threadLinkPreviewComposer,
                threadRootEventId = rootEventId,
                directMessageRecipient = null,
                placeholderText = stringResource(Res.string.thread_reply_placeholder),
                onSend = {
                    viewModel.sendThreadReply(
                        rootEventId = rootEventId,
                        textFieldState = threadTextFieldState,
                    )
                },
                inputTestTag = UiTestTags.THREAD_COMPOSER_INPUT,
                sendTestTag = UiTestTags.THREAD_SEND_BUTTON,
                emojiTestTag = UiTestTags.THREAD_EMOJI_BUTTON,
            )
        }
    }
}

/**
 * A thread message's files (docs/p2p-media-webtorrent.md, Phase 8): a file sent as a reply in a
 * thread lives only here, since the transcript leaves thread replies to this panel.
 */
@Composable
private fun ThreadMessageFiles(localChatMessage: LocalChatMessage, viewModel: ChatMessageListViewModel) {
    val attachments = viewModel.attachmentsOf(localChatMessage)
    if (attachments.isEmpty()) return
    val localNetworkPermission = rememberLocalNetworkPermission()
    MessageAttachments(
        attachments = attachments,
        progress = viewModel.transferProgress,
        read = viewModel::readAttachment,
        onRetry = { attachment ->
            if (!localNetworkPermission.granted) localNetworkPermission.request()
            viewModel.retryAttachment(attachment)
        },
        transfersRun = viewModel.canSendFiles,
        voiceSpeed = viewModel.voiceSpeed,
        onVoiceSpeed = viewModel::cycleVoiceSpeed,
        onPlayed = viewModel::markPlayed,
    )
}

@Composable
private fun ThreadMessageCard(
    localChatMessage: LocalChatMessage,
    viewModel: ChatMessageListViewModel,
    isRoot: Boolean,
    onCopy: () -> Unit,
    onReactionError: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    var menuExpanded by remember { mutableStateOf(false) }
    val canCopy = localChatMessage.chatMessage.content.isNotBlank()
    val canReact = viewModel.canReactTo(localChatMessage.chatMessage)
    val reactionTallies = viewModel.reactionTalliesFor(localChatMessage.chatMessage)
    val selectedReactionEmojis = remember(reactionTallies) {
        reactionTallies.filter { it.mine }.mapTo(mutableSetOf()) { it.emoji }
    }
    val canOpenMenu = canCopy || canReact || reactionTallies.isNotEmpty()
    val authorName = if (localChatMessage.chatMessage.isUserMessage) {
        stringResource(Res.string.you)
    } else {
        localChatMessage.profile?.humanReadableNameOrPubkey()
            ?: localChatMessage.chatMessage.senderPublicKey
    }
    val authorColor = if (localChatMessage.chatMessage.isUserMessage) {
        MaterialTheme.colorScheme.primary
    } else {
        ProfileColor.fromPublicKey(localChatMessage.chatMessage.senderPublicKey)
    }

    val isFlatIncomingReply = !isRoot && !localChatMessage.chatMessage.isUserMessage

    Column(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth()) {
            if (isFlatIncomingReply) {
                Surface(
                    onClick = {
                        if (canOpenMenu) {
                            menuExpanded = true
                        }
                    },
                    color = androidx.compose.ui.graphics.Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                horizontal = MaterialTheme.spacing.space50,
                                vertical = MaterialTheme.spacing.space75,
                            ),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                            ) {
                                Text(
                                    text = authorName,
                                    color = authorColor,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = localChatMessage.chatMessage.createdAt.toFormattedTimeAndDateString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            if (canReact) {
                                IconButton(
                                    onClick = {
                                        viewModel.openReactionEmojiPicker(localChatMessage.chatMessage)
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.AddReaction,
                                        contentDescription = stringResource(Res.string.add_reaction),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (canCopy) {
                                IconButton(onClick = onCopy) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = stringResource(Res.string.copy_message),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        ThreadMessageFiles(localChatMessage, viewModel)
                        if (!viewModel.isFileMessageWithoutCaption(localChatMessage)) {
                            SelectionContainer {
                                ChatMarkdownText(
                                    content = localChatMessage.chatMessage.content,
                                    resolveName = viewModel::nameFor,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        // docs/link-previews.md, Phase 4: the preview its sender carried, never fetched here.
                        localChatMessage.linkPreview?.let { preview ->
                            val uriHandler = LocalUriHandler.current
                            LinkPreviewCard(preview = preview, onOpen = { uriHandler.openUri(preview.url) })
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .hoverable(interactionSource),
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (canOpenMenu) {
                                menuExpanded = true
                            }
                        },
                        colors = CardDefaults.cardColors(
                            containerColor = if (isRoot) {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MaterialTheme.spacing.space125),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
                        ) {
                            Text(
                                text = authorName,
                                color = authorColor,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )

                            ThreadMessageFiles(localChatMessage, viewModel)
                            if (!viewModel.isFileMessageWithoutCaption(localChatMessage)) {
                                SelectionContainer {
                                    ChatMarkdownText(
                                        content = localChatMessage.chatMessage.content,
                                        resolveName = viewModel::nameFor,
                                    )
                                }
                            }
                            // docs/link-previews.md, Phase 4: the preview its sender carried, never fetched here.
                            localChatMessage.linkPreview?.let { preview ->
                                val uriHandler = LocalUriHandler.current
                                LinkPreviewCard(preview = preview, onOpen = { uriHandler.openUri(preview.url) })
                            }

                            Text(
                                text = localChatMessage.chatMessage.createdAt.toFormattedTimeAndDateString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    FloatingMessageHoverActions(
                        visible = (canCopy || canReact) && isHovered && !menuExpanded,
                        alignment = Alignment.TopEnd,
                        onReact = if (canReact) {
                            { viewModel.openReactionEmojiPicker(localChatMessage.chatMessage) }
                        } else {
                            null
                        },
                        onCopy = if (canCopy) onCopy else null,
                    )
                }
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                if (canReact) {
                    QuickReactionBar(
                        selectedEmojis = selectedReactionEmojis,
                        onSelectEmoji = { emoji ->
                            menuExpanded = false
                            viewModel.toggleReaction(
                                message = localChatMessage.chatMessage,
                                emoji = emoji,
                                onError = { onReactionError() },
                            )
                        },
                        onOpenMore = {
                            menuExpanded = false
                            viewModel.openReactionEmojiPicker(localChatMessage.chatMessage)
                        },
                    )
                    HorizontalDivider()
                }
                if (reactionTallies.isNotEmpty()) {
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.view_reactions)) },
                        leadingIcon = {
                            Icon(Icons.Outlined.SentimentSatisfied, contentDescription = Decorative)
                        },
                        onClick = {
                            menuExpanded = false
                            viewModel.openReactionDetails(localChatMessage.chatMessage, null)
                        },
                    )
                }
                if (canCopy) {
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.copy_message)) },
                        leadingIcon = {
                            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                        },
                        onClick = {
                            menuExpanded = false
                            onCopy()
                        },
                    )
                }
            }
        }

        if (reactionTallies.isNotEmpty()) {
            ReactionPillsRow(
                tallies = reactionTallies,
                onPillClick = { initialEmoji ->
                    viewModel.openReactionDetails(localChatMessage.chatMessage, initialEmoji)
                },
                modifier = Modifier.padding(top = MaterialTheme.spacing.space50),
            )
        }
    }
}

/**
 * Keeps a top-down thread `LazyColumn` anchored to its latest item when the
 * viewport shrinks (for example when the software keyboard animates open),
 * provided the user was already at the bottom rather than reading older replies.
 */
@Composable
internal fun KeepThreadAnchoredOnViewportShrink(
    listState: LazyListState,
    resetKey: Any?,
) {
    LaunchedEffect(resetKey, listState) {
        var previousViewportHeight = 0
        var wasAtBottom = true
        snapshotFlow {
            Triple(
                listState.layoutInfo.viewportSize.height,
                listState.canScrollForward,
                listState.layoutInfo.totalItemsCount,
            )
        }.collect { (viewportHeight, canScrollForward, totalItems) ->
            if (viewportHeight > 0 &&
                previousViewportHeight > 0 &&
                viewportHeight < previousViewportHeight &&
                wasAtBottom &&
                totalItems > 0
            ) {
                withFrameNanos { }
                listState.scrollToItem(totalItems - 1)
            }
            previousViewportHeight = viewportHeight
            if (viewportHeight > 0) {
                wasAtBottom = !canScrollForward
            }
        }
    }
}
