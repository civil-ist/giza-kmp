package mobi.giza.compose.ui.composable.widgets.chat

import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.snapshotFlow
import mobi.giza.compose.ui.platform.appName
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.resources.notes_to_self_empty
import mobi.giza.compose.resources.could_not_save_to_notes_to_self
import mobi.giza.compose.resources.saved_to_notes_to_self
import mobi.giza.compose.resources.save_to_notes_to_self
import mobi.giza.compose.nostr.NotesToSelf
import androidx.compose.material.icons.filled.EditNote
import mobi.giza.compose.ui.composable.ClipboardExpiry
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.notes_to_self_delete
import mobi.giza.compose.resources.notes_to_self_delete_body
import mobi.giza.compose.resources.notes_to_self_delete_title
import mobi.giza.compose.resources.notes_to_self_could_not_delete
import mobi.giza.compose.resources.notes_to_self_deleted
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import mobi.giza.compose.ui.composable.DisappearsIcon
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.AccountTree
import mobi.giza.compose.resources.open
import mobi.giza.compose.resources.the_group_has_its_key_finish_setting_it_up
import mobi.giza.compose.resources.join_the_ceremony_by_publishing_your_key
import mobi.giza.compose.resources.the_subgroups_key_ceremony_needs_you
import mobi.giza.compose.resources.the_key_ceremony_needs_you
import mobi.giza.compose.resources.ceremonies_need_you
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.resources.open_the_shared_key_ceremony
import mobi.giza.compose.resources.open_the_proposal
import mobi.giza.compose.resources.you_approved_this
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.RemoveModerator
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonOff
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import mobi.giza.compose.resources.quoted_message_has_link_preview
import androidx.compose.material.icons.filled.Link
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.nostr.AgentNotices
import mobi.giza.compose.nostr.ChatMarkdown
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.nostr.ChatReplies
import mobi.giza.compose.nostr.ChatThreads
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import kotlin.time.Clock
import kotlinx.coroutines.delay
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.voice_message_preview
import mobi.giza.compose.resources.agent_notice_hide_earlier_updates
import mobi.giza.compose.resources.agent_notice_n_earlier_updates
import mobi.giza.compose.resources.agent_notice_one_earlier_update
import mobi.giza.compose.resources.close_search
import mobi.giza.compose.resources.copy_message
import mobi.giza.compose.resources.could_not_update_reaction
import mobi.giza.compose.resources.message_copied
import mobi.giza.compose.resources.next_match
import mobi.giza.compose.resources.no_matches
import mobi.giza.compose.resources.original_message_unavailable
import mobi.giza.compose.resources.previous_match
import mobi.giza.compose.resources.reply
import mobi.giza.compose.resources.reply_in_thread
import mobi.giza.compose.resources.scroll_to_bottom
import mobi.giza.compose.resources.search_in_room
import mobi.giza.compose.resources.search_match_counter
import mobi.giza.compose.resources.view_reactions
import mobi.giza.compose.resources.message_info
import mobi.giza.compose.resources.could_not_send_again
import mobi.giza.compose.resources.nothing_to_send_again
import mobi.giza.compose.resources.sending_again
import mobi.giza.compose.resources.the_key_ceremony_for_needs_you
import mobi.giza.compose.resources.thread_n_replies
import mobi.giza.compose.resources.thread_n_status_updates
import mobi.giza.compose.resources.thread_one_reply
import mobi.giza.compose.resources.thread_one_status_update
import mobi.giza.compose.resources.thread_reply_summary
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.currently_no_messages_have_been_shared
import mobi.giza.compose.resources.loading
import mobi.giza.compose.resources.no_chat_message_relays_were_found_for_this
import mobi.giza.compose.resources.private_to_you
import mobi.giza.compose.resources.review
import mobi.giza.compose.resources.waiting_for_your_signature
import mobi.giza.compose.resources.you
import mobi.giza.compose.resources.private_to
import mobi.giza.compose.resources.proposals_are_waiting_for_your_signature
import mobi.giza.compose.resources.reply_privately_to
import mobi.giza.compose.resources.sent_a_private_message_to
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.managers.MarmotGroupName

/**
 * A chat room's transcript: its messages, the notices between them, and the standing ask
 * at its foot.
 *
 * This was `ChatMessageListViewModel.RenderMessages`, 380 lines of layout inside a 1,100
 * line view model, which is where the only two `BoxWithConstraints` in the app ended up (the
 * one per row is now one per list).
 * It moves here for the pane work: a transcript that has to render at 400dp as a whole
 * screen and at 900dp as the detail half of a two-pane layout is a layout decision, and
 * layout decisions that live in a view model cannot be composed twice or previewed once.
 *
 * The view model comes in as the first parameter rather than as a receiver. It is a
 * parameter so the reader can see, at every use, which state is the room's and which is
 * this composable's -- `openMessageActionsFor` read bare inside a class body says nothing
 * about where it is kept, and there are fourteen such reads in here.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ChatTranscript(
    viewModel: ChatMessageListViewModel,
    onOpenSharedKey: (dkgSessionId: String) -> Unit,
    /**
     * Opens the signing this line is about, by session id -- or the room's
     * whole list of proposals when the line predates [ChatMessage.frostSigningSessionId]
     * and cannot say which one it meant.
     */
    onOpenSigning: (sessionId: String?) -> Unit,
    /** Opens a confederation's request to sign: docs/confederation.md, Phase 15. */
    /** Opens a change to a confederation's profile: docs/confederation-profile.md, D8. */
    /** A confederation's proposal, by its id, or by the id of an attempt at signing it. */
    onOpenConfederationChange: (changeId: String) -> Unit = {},
    /** Opens a confederation, from the line saying it has a new profile. */
    onOpenConfederation: (confederationId: String) -> Unit = {},
    /** Opens a confederation's key ceremony, by its proposal: docs/confederation-dkg-inboxes.md, Phase 6. */
    onOpenKeyCeremony: (proposalId: String) -> Unit = {},
    /** Opens the room's proposals, all of them, whatever their state. */
    onOpenProposals: () -> Unit,
    /**
     * Where the transcript is scrolled. The room holds it, so that a thread opened on its own
     * screen and closed again finds the transcript where it was (docs/thread-screen.md, Phase 3).
     */
    listState: LazyListState = rememberLazyListState(),
) {
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = LocalSnackbarHostState.current
    val coroutineScope = rememberCoroutineScope()
    val copiedMessageNotice = stringResource(Res.string.message_copied)
    // Read up here: both are composable, and the send-again handler is not.
    val notify = rememberNotifier(coroutineScope)
    val sendingAgainNotice = stringResource(Res.string.sending_again)
    val nothingToSendAgainNotice = stringResource(Res.string.nothing_to_send_again)
    val couldNotSendAgainNotice = stringResource(Res.string.could_not_send_again)
    val reactionErrorNotice = stringResource(Res.string.could_not_update_reaction)
    val savedToNotesNotice = stringResource(Res.string.saved_to_notes_to_self)
    val couldNotSaveToNotesNotice = stringResource(Res.string.could_not_save_to_notes_to_self)
    val noteDeletedNotice = stringResource(Res.string.notes_to_self_deleted)
    val couldNotDeleteNoteNotice = stringResource(Res.string.notes_to_self_could_not_delete)

    // A deleted note is gone from every device; the ciphertext on the relays is not, and the
    // dialog says so rather than promise more (docs/notes-to-self.md, D8).
    if (viewModel.confirmingDeletionOf != null) {
        AlertDialog(
            onDismissRequest = { viewModel.askToDelete(null) },
            title = { Text(stringResource(Res.string.notes_to_self_delete_title)) },
            text = { Text(stringResource(Res.string.notes_to_self_delete_body, appName())) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteConfirmedNote { result ->
                            notify(if (result.getOrDefault(false)) noteDeletedNotice else couldNotDeleteNoteNotice)
                        }
                    }
                ) { Text(stringResource(Res.string.notes_to_self_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.askToDelete(null) }) { Text(stringResource(Res.string.cancel)) }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        when (val chatRoomDetailMessageListUIState = viewModel.chatMessageListUIState) {
            ChatMessageListUIState.Error -> {
                ErrorState()
            }
            is ChatMessageListUIState.Loaded -> {
                // The message info sheet follows the live row, so a relay answering while it is
                // open changes what it shows (docs/delivery-receipts.md, Phase 5).
                viewModel.deliveryInfoFor?.let { shownId ->
                    // A thread's lines are not in the channel's list; the open thread holds them.
                    (
                        chatRoomDetailMessageListUIState.chatMessageList.firstOrNull { it.chatMessage.id == shownId }
                            ?: viewModel.threadLookup?.thread?.let { thread ->
                                (listOf(thread.root) + thread.replies).firstOrNull { it.chatMessage.id == shownId }
                            }
                        )
                        ?.let { shown ->
                            MessageInfoSheet(
                                isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                message = shown,
                                nameFor = { viewModel.nameFor(it) },
                                onSendAgain = {
                                    viewModel.sendAgain(shownId) { result ->
                                        val notice = result.fold(
                                            onSuccess = { queued -> if (queued > 0) sendingAgainNotice else nothingToSendAgainNotice },
                                            onFailure = { couldNotSendAgainNotice },
                                        )
                                        notify(notice)
                                    }
                                },
                                onDismiss = { viewModel.openDeliveryInfo(null) },
                            )
                        }
                }

                var highlightedMessageId by remember { mutableStateOf<Long?>(null) }
                var highlightNonce by remember { mutableIntStateOf(0) }
                LaunchedEffect(highlightedMessageId, highlightNonce) {
                    if (highlightedMessageId != null) {
                        delay(1500)
                        highlightedMessageId = null
                    }
                }

                val partitioned = chatRoomDetailMessageListUIState.partitioned
                val awaitingYou = viewModel.proposalsAwaitingYou
                val ceremoniesAwaitingYou = viewModel.ceremoniesAwaitingYou
                val leadingHeaderCount =
                    (if (awaitingYou.isNotEmpty()) 1 else 0) +
                        (if (ceremoniesAwaitingYou.isNotEmpty()) 1 else 0) + 1
                val mainApprovalPromptKeys = remember(partitioned.mainMessages) {
                    partitioned.mainMessages
                        .asSequence()
                        .mapNotNull { AgentApprovals.keyForPromptOrNull(it) }
                        .toSet()
                }
                val visibleMainMessages = remember(partitioned.mainMessages, mainApprovalPromptKeys) {
                    partitioned.mainMessages.filterNot { item ->
                        val key = AgentApprovals.keyForReplyOrNull(item)
                        key != null && key in mainApprovalPromptKeys
                    }
                }
                val collapsedMainEntries = remember(visibleMainMessages) {
                    AgentNotices.collapseConsecutiveAgentNotices(
                        messages = visibleMainMessages,
                        newestFirst = true,
                    )
                }
                val expandedNoticeRuns = remember { mutableStateMapOf<Long, Boolean>() }
                val entryIndexByMessageId = remember(collapsedMainEntries) {
                    buildMap {
                        collapsedMainEntries.forEachIndexed { entryIndex, entry ->
                            when (entry) {
                                is AgentNotices.TranscriptDisplayEntry.Single ->
                                    put(entry.message.chatMessage.id, entryIndex)
                                is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun -> {
                                    put(entry.latest.chatMessage.id, entryIndex)
                                    entry.earlier.forEach { put(it.chatMessage.id, entryIndex) }
                                }
                            }
                        }
                    }
                }
                val searchMatches = remember(
                    collapsedMainEntries,
                    viewModel.isSearchOpen,
                    viewModel.searchQuery,
                    viewModel.participants,
                ) {
                    if (!viewModel.isSearchOpen) {
                        emptyList()
                    } else {
                        ChatReplies.findSearchMatches(
                            entries = collapsedMainEntries,
                            query = viewModel.searchQuery,
                            resolveName = viewModel::nameFor,
                        )
                    }
                }
                var anchoredSearchMessageId by remember(viewModel.searchQuery, viewModel.isSearchOpen) {
                    mutableStateOf<Long?>(null)
                }
                val safeMatchCursor = ChatReplies.resolveSearchMatchIndex(
                    matches = searchMatches,
                    anchoredMessageId = anchoredSearchMessageId,
                )
                val activeSearchMatch = searchMatches.getOrNull(safeMatchCursor)
                val activeSearchMatchMessageId = activeSearchMatch?.messageId
                LaunchedEffect(viewModel.isSearchOpen, activeSearchMatch, leadingHeaderCount) {
                    val target = activeSearchMatch ?: return@LaunchedEffect
                    anchoredSearchMessageId = target.messageId
                    if (target.insideEarlierNoticeRun) {
                        expandedNoticeRuns[target.entryStableKey] = true
                    }
                    listState.animateScrollToItem(leadingHeaderCount + target.entryIndex)
                }

                val isScrolledUp by remember {
                    derivedStateOf {
                        listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
                    }
                }
                var baselineInitialized by remember { mutableStateOf(false) }
                var baselineMessageIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
                var baselineNewestId by remember { mutableStateOf<Long?>(null) }
                val unreadWhileScrolledUp by remember(
                    visibleMainMessages,
                    isScrolledUp,
                    baselineInitialized,
                    baselineMessageIds,
                    baselineNewestId,
                ) {
                    derivedStateOf {
                        if (!isScrolledUp || !baselineInitialized) {
                            0
                        } else {
                            ChatReplies.countUnreadSinceBaseline(
                                visibleMessages = visibleMainMessages,
                                baselineMessageIds = baselineMessageIds,
                                baselineNewestId = baselineNewestId,
                            )
                        }
                    }
                }
                LaunchedEffect(isScrolledUp, visibleMainMessages) {
                    if (!isScrolledUp || !baselineInitialized) {
                        baselineMessageIds = visibleMainMessages.mapTo(mutableSetOf()) { it.chatMessage.id }
                        baselineNewestId = visibleMainMessages.maxOfOrNull { it.chatMessage.id }
                        baselineInitialized = true
                    }
                }

                if (viewModel.isSearchOpen) {
                    InRoomSearchBar(
                        query = viewModel.searchQuery,
                        onQueryChange = viewModel::updateSearchQuery,
                        matchCount = searchMatches.size,
                        activeMatchIndex = safeMatchCursor,
                        onPreviousMatch = {
                            if (searchMatches.isNotEmpty()) {
                                val prevIdx = ChatReplies.stepSearchMatch(searchMatches, safeMatchCursor, delta = -1)
                                anchoredSearchMessageId = searchMatches[prevIdx].messageId
                            }
                        },
                        onNextMatch = {
                            if (searchMatches.isNotEmpty()) {
                                val nextIdx = ChatReplies.stepSearchMatch(searchMatches, safeMatchCursor, delta = +1)
                                anchoredSearchMessageId = searchMatches[nextIdx].messageId
                            }
                        },
                        onClose = viewModel::closeSearch,
                    )
                }

                Spacer(
                    modifier = Modifier.weight(1f)
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                ) {

                    if (chatRoomDetailMessageListUIState.chatMessageList.isEmpty() && viewModel.localChatRoom.isNotesToSelf) {
                        // Says what notes to self are and where they live, before the first one
                        // (docs/notes-to-self.md, D5). No more than that: it promises nothing a
                        // relay that forgets would break.
                        EmptyState(
                            message = stringResource(Res.string.notes_to_self_empty),
                            icon = Icons.Default.Lock,
                        )
                    } else if (chatRoomDetailMessageListUIState.chatMessageList.isEmpty()) {
                        Spacer(
                            modifier = Modifier.height(MaterialTheme.spacing.space250)
                        )
                        Text(
                            modifier = Modifier.padding(MaterialTheme.spacing.space250),
                            text = stringResource(Res.string.currently_no_messages_have_been_shared),
                            textAlign = TextAlign.Center
                        )

                        Spacer(
                            modifier = Modifier.height(MaterialTheme.spacing.space250)
                        )
                    } else {

                        val isMlsGroup = viewModel.localChatRoom.chatRoom.mlsGroupState != null

                        // Which request lines are still asking something of the
                        // reader. Read off the transcript rather than the session
                        // -- the rows are what a line rendered days later has --
                        // and both rules live on ChatMessage, where they can be
                        // stated once and tested.
                        // Worked out where the list is built (docs/android-performance.md, Phase 2.5).
                        val answeredRequests = chatRoomDetailMessageListUIState.answeredRequests
                        val settledRequests = chatRoomDetailMessageListUIState.settledRequests
                        val approvalDecisions = chatRoomDetailMessageListUIState.approvalDecisions
                        var nowEpochSec by remember { mutableLongStateOf(Clock.System.now().epochSeconds) }
                        val nextApprovalExpiry = remember(partitioned.mainMessages, approvalDecisions, nowEpochSec) {
                            AgentApprovals.pendingApprovals(
                                messages = partitioned.mainMessages,
                                decisions = approvalDecisions,
                                nowEpochSec = nowEpochSec,
                            ).mapNotNull { it.request.expiresAtEpochSec }.minOrNull()
                        }
                        LaunchedEffect(nextApprovalExpiry) {
                            val target = nextApprovalExpiry ?: return@LaunchedEffect
                            val waitMs = ((target - Clock.System.now().epochSeconds).coerceAtLeast(0L) + 1L) * 1000L
                            delay(waitMs)
                            nowEpochSec = Clock.System.now().epochSeconds
                        }

                        // Reading back toward the oldest line in the window widens it by a page
                        // (docs/android-performance.md, Phase 2.1). The layout is reversed, so the
                        // oldest line is the last item.
                        val canLoadOlder = chatRoomDetailMessageListUIState.canLoadOlder
                        // Keyed on the window's size too: a page that still leaves the reader near
                        // the oldest line asks for the next one.
                        LaunchedEffect(listState, canLoadOlder, chatRoomDetailMessageListUIState.chatMessageList.size) {
                            if (!canLoadOlder) return@LaunchedEffect
                            snapshotFlow {
                                val info = listState.layoutInfo
                                val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                                info.totalItemsCount > 0 && last >= info.totalItemsCount - LOAD_OLDER_WITHIN
                            }
                                .distinctUntilChanged()
                                .collect { nearOldest -> if (nearOldest) viewModel.loadOlderMessages() }
                        }

                        // The list's width, read once here rather than by a `BoxWithConstraints` --
                        // a subcomposition -- in every row (docs/android-performance.md, Phase 3.1).
                        // A row is the list's width less the list's padding on both sides.
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val rowWidth = maxWidth - MaterialTheme.spacing.space50 * 2
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space50),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
                            reverseLayout = true
                        ) {
                            // First item, and the layout is reversed, so this
                            // sits under the newest message and above the
                            // composer -- where the reader already is.
                            if (awaitingYou.isNotEmpty()) {
                                item {
                                    ProposalsAwaitingYouNotice(
                                        proposals = awaitingYou,
                                        onClick = onOpenProposals
                                    )
                                }
                            }

                            // Beside the signing notice and above it in the
                            // reversed layout, so a room owing both puts the
                            // ceremony nearest the composer. A ceremony is the
                            // thing everything else in the room is waiting on:
                            // until it finishes there is no key to sign anything
                            // with.
                            if (ceremoniesAwaitingYou.isNotEmpty()) {
                                item {
                                    CeremoniesAwaitingYouNotice(
                                        ceremonies = ceremoniesAwaitingYou,
                                        onClick = { ceremony -> onOpenSharedKey(ceremony.sessionId) }
                                    )
                                }
                            }

                            item {
                                if (viewModel.isReceiverChatMessageRelayListMissing.value) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Card(
                                            onClick = {
                                                // TODO: Open description for chatMessageRelayList
                                            },
                                            modifier = Modifier.fillMaxWidth(0.79f),
                                            colors = CardDefaults.cardColors(
                                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                                            )
                                        ) {

                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.compactPadding),
                                                horizontalArrangement = Arrangement.Center,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Text(
                                                        text = stringResource(Res.string.no_chat_message_relays_were_found_for_this),
                                                        textAlign = TextAlign.Center,
                                                        style = MaterialTheme.typography.labelSmall
                                                    )
                                                }

                                                Icon(
                                                    Icons.Default.Info,
                                                    contentDescription = "Warning description"
                                                )
                                            }


                                        }
                                    }
                                }
                            }
                            itemsIndexed(
                                items = collapsedMainEntries,
                                key = { _, it -> it.stableKey },
                                // A run of agent notices and a line are different layouts, and a
                                // line's kind decides which card it draws: slots are reused within a
                                // kind (docs/android-performance.md, Phase 3.1).
                                contentType = { _, it ->
                                    when (it) {
                                        is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun -> "agentNoticeRun"
                                        is AgentNotices.TranscriptDisplayEntry.Single -> it.message.chatMessage.messageType
                                    }
                                },
                            ) { entryIndex, entry ->
                                if (entry is AgentNotices.TranscriptDisplayEntry.AgentNoticeRun) {
                                    val expanded = expandedNoticeRuns[entry.stableKey] == true
                                    val isNoticeRunSearchMatch = activeSearchMatch?.entryStableKey == entry.stableKey
                                    Surface(
                                        modifier = Modifier.padding(top = MaterialTheme.spacing.space100),
                                        shape = RoundedCornerShape(MaterialTheme.spacing.space75),
                                        border = if (isNoticeRunSearchMatch) {
                                            BorderStroke(
                                                MaterialTheme.spacing.space25,
                                                MaterialTheme.colorScheme.primary,
                                            )
                                        } else {
                                            null
                                        },
                                    ) {
                                        AgentNoticeRunRow(
                                            run = entry,
                                            expanded = expanded,
                                            newestFirst = true,
                                            onToggle = {
                                                expandedNoticeRuns[entry.stableKey] = !expanded
                                            },
                                        )
                                    }
                                    return@itemsIndexed
                                }
                                val localChatMessage = (entry as AgentNotices.TranscriptDisplayEntry.Single).message
                                val olderSingle = collapsedMainEntries.getOrNull(entryIndex + 1)
                                    as? AgentNotices.TranscriptDisplayEntry.Single
                                val isGroupedContinuation = ChatReplies.isGroupedContinuation(
                                    current = localChatMessage.chatMessage,
                                    previousOlder = olderSingle?.message?.chatMessage,
                                )
                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL) {
                                    val request = AgentApprovals.decodeRequestOrNull(localChatMessage.chatMessage.content)
                                    if (request != null) {
                                        val resolution = AgentApprovals.resolutionFor(
                                            promptMessage = localChatMessage,
                                            request = request,
                                            decisions = approvalDecisions,
                                            nowEpochSec = nowEpochSec,
                                        )
                                        AgentApprovalCard(
                                            localChatMessage = localChatMessage,
                                            request = request,
                                            resolution = resolution,
                                            onDecide = { choice ->
                                                viewModel.sendAgentApprovalDecision(
                                                    promptMessage = localChatMessage,
                                                    request = request,
                                                    choice = choice,
                                                )
                                            },
                                        )
                                        return@itemsIndexed
                                    }
                                }
                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL_REPLY) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }
                                if (localChatMessage.chatMessage.messageType in ChatMessage.AGENT_NOTICE_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }
                                // Not somebody's words -- see ChatMessage.DKG_TYPES.
                                // A bubble would attribute "a shared key ceremony
                                // started" to the coordinator as if they had said it.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.DKG_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = localChatMessage.chatMessage.id in answeredRequests,
                                        isSettled = localChatMessage.chatMessage.id in settledRequests,
                                        // The line knows which ceremony it is
                                        // about; the room does not. Passing it is
                                        // what stops a subgroup's request opening
                                        // the group's own finished ceremony. A
                                        // line that names none opens nothing: the
                                        // ceremony screen shows the ceremony it is
                                        // named, and guessing one is how a
                                        // subgroup's got buried under another.
                                        onClick = localChatMessage.chatMessage.dkgSessionId?.let { dkgSessionId ->
                                            { onOpenSharedKey(dkgSessionId) }
                                        },
                                        opens = stringResource(Res.string.open_the_shared_key_ceremony),
                                    )
                                    return@itemsIndexed
                                }


                                // A private message this device cannot open. Everything
                                // about it is known except the one thing that matters,
                                // so it is a notice rather than an empty bubble --
                                // which would read as the sender having said nothing.
                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_DIRECT_MESSAGE &&
                                    localChatMessage.chatMessage.content.isBlank()
                                ) {
                                    PrivateMessageNotice(
                                        sender = viewModel.nameFor(localChatMessage.chatMessage.senderPublicKey),
                                        recipient = viewModel.nameFor(localChatMessage.chatMessage.directMessageRecipientPublicKey)
                                    )
                                    return@itemsIndexed
                                }

                                // Catching a member up is nobody's words either,
                                // and it leads nowhere: the work it delivered is
                                // in the artifact list, not behind this line.
                                // Settled because this asks nothing, which keeps
                                // it in the quiet tint. Not answered: the tick an
                                // answered line gets says "you approved this", and
                                // on a request still waiting to go out it read as
                                // "sent" (Curare's fix).
                                if (localChatMessage.chatMessage.messageType in ChatMessage.CHRONICLE_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = false,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // Inviting somebody is nobody's words either, and
                                // for a while it was not in the room at all: the
                                // line was written when the Welcome went out, which
                                // on the deferred path is a relay round trip away
                                // and may never happen. Settled and not answered
                                // for the same reason the chronicle's are -- these
                                // report rather than ask, so they stay in the quiet
                                // tint, offer nothing to review, and claim no tick.
                                // A share refresh reports like a membership change:
                                // a system line, never a bubble. Its request line
                                // leads nowhere yet -- the refresh screen is
                                // docs/frost-share-refresh.md, Phase 11.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.SHARE_REFRESH_TYPES ||
                                    localChatMessage.chatMessage.messageType in ChatMessage.STORED_SECRET_TYPES
                                ) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // Settled and not answered, like the chronicle's:
                                // these report rather than ask, so they claim no tick.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.MEMBERSHIP_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = false,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // A subgroup being certified is the group's own
                                // signature, not a member's words, so it gets the
                                // same treatment. Answered and settled because it
                                // reports rather than asks: by the time this line
                                // exists a quorum has already signed, and there is
                                // nothing left for a reader to do about it.
                                //
                                // It leads nowhere for now. What a reader wants
                                // from one is the subgroup, and the subgroups
                                // section of the group's detail screen is where
                                // that lives.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.SUBGROUP_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // Something the group signed. Same treatment and for
                                // the same reason: nobody said it. Answered and
                                // settled because it reports rather than asks -- a
                                // quorum has already signed by the time this line
                                // exists. It leads nowhere.
                                // The confederation signing what its groups endorsed: it opens the
                                // proposal, which says where the signing stands. Nobody is asked
                                // here; an ask from before that was so opens the same way.
                                // docs/confederation-proposals.md.
                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED ||
                                    localChatMessage.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED
                                ) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = {
                                            localChatMessage.chatMessage.frostSigningSessionId?.let(onOpenConfederationChange)
                                        },
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // A proposal for a confederation to sign something, or the profile it
                                // ended in: each opens what it is about. docs/confederation-profile.md, D8.
                                // A confederation's key ceremony, said in each seat group's room now that
                                // it has none of its own: it opens the ceremony, which says where it
                                // stands. docs/confederation-dkg-inboxes.md, Phase 6.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.CONFEDERATION_CEREMONY_TYPES) {
                                    val proposalId = localChatMessage.chatMessage.frostSigningSessionId
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = proposalId?.let { { onOpenKeyCeremony(it) } },
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                if (localChatMessage.chatMessage.messageType in ChatMessage.CONFEDERATION_PROFILE_TYPES) {
                                    val target = localChatMessage.chatMessage.frostSigningSessionId
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = target?.let {
                                            {
                                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED) {
                                                    onOpenConfederation(it)
                                                } else {
                                                    onOpenConfederationChange(it)
                                                }
                                            }
                                        },
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // A call's line: this device's record of a call, nobody's words (D7).
                                if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_VOICE_CALL) {
                                    mobi.giza.compose.ui.composable.calls.CallLine(localChatMessage.chatMessage)
                                    return@itemsIndexed
                                }

                                if (localChatMessage.chatMessage.messageType in ChatMessage.GROUP_IDENTITY_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = true,
                                        isSettled = true,
                                        onClick = null,
                                        opens = null,
                                    )
                                    return@itemsIndexed
                                }

                                // Signing lines are the same kind of thing and get
                                // the same treatment -- nobody said them either --
                                // but they lead somewhere else, because what a
                                // reader needs from one is the event being signed
                                // rather than the state of the key.
                                if (localChatMessage.chatMessage.messageType in ChatMessage.FROST_TYPES) {
                                    RitualNotice(
                                        localChatMessage = localChatMessage,
                                        isAnswered = localChatMessage.chatMessage.id in answeredRequests,
                                        isSettled = localChatMessage.chatMessage.id in settledRequests,
                                        onClick = {
                                            onOpenSigning(
                                                localChatMessage.chatMessage.frostSigningSessionId
                                            )
                                        },
                                        opens = stringResource(Res.string.open_the_proposal),
                                    )
                                    return@itemsIndexed
                                }

                                Box(
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    val screenWidth = rowWidth
                                    val rowInteractionSource = remember { MutableInteractionSource() }
                                    val isRowHovered by rowInteractionSource.collectIsHoveredAsState()

                                    // Only somebody else's message, and only in a
                                    // group -- a NIP-17 room has no audience for a
                                    // message to be private from.
                                    val canReplyPrivately =
                                        isMlsGroup &&
                                            !localChatMessage.chatMessage.isUserMessage &&
                                            viewModel.participantFor(localChatMessage.chatMessage.senderPublicKey) != null
                                    val threadRootId = if (ChatThreads.canStartThread(isMlsGroup, localChatMessage.chatMessage)) {
                                        ChatThreads.normalizeEventIdOrNull(localChatMessage.chatMessage.marmotInnerEventId)
                                    } else {
                                        null
                                    }
                                    // Counted in SQL: the channel holds none of a thread's replies
                                    // (docs/android-performance.md, Phase 2.2).
                                    val threadData = threadRootId?.let { chatRoomDetailMessageListUIState.threadSummaries[it] }
                                    val canReply = ChatReplies.canReplyInline(localChatMessage.chatMessage)
                                    val canReplyInThread = threadRootId != null
                                    val canCopy = localChatMessage.chatMessage.content.isNotBlank()
                                    val canShowMessageInfo = localChatMessage.chatMessage.isUserMessage
                                    val canReact = viewModel.canReactTo(localChatMessage.chatMessage)
                                    val reactionTallies = viewModel.reactionTalliesFor(localChatMessage.chatMessage)
                                    val selectedReactionEmojis = remember(reactionTallies) {
                                        reactionTallies.filter { it.mine }.mapTo(mutableSetOf()) { it.emoji }
                                    }
                                    val canOpenActions = canCopy || canShowMessageInfo || canReply || canReplyPrivately || canReplyInThread || canReact || reactionTallies.isNotEmpty()
                                    val copyMessage: () -> Unit = {
                                        val plain = formatChatMessageForClipboard(
                                            content = localChatMessage.chatMessage.content,
                                            resolveName = viewModel::nameFor,
                                        )
                                        copyChatText(
                                            clipboardManager = clipboardManager,
                                            text = plain,
                                            isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                        )
                                        viewModel.openMessageActions(null)
                                        coroutineScope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            snackbarHostState.showSnackbar(copiedMessageNotice)
                                        }
                                    }

                                    Column(
                                        modifier = Modifier.fillMaxWidth().then(
                                            if (!isGroupedContinuation) {
                                                Modifier.padding(top = MaterialTheme.spacing.space100)
                                            } else {
                                                Modifier
                                            }
                                        ),
                                        horizontalAlignment = if (localChatMessage.chatMessage.isUserMessage) {
                                            Alignment.End
                                        } else {
                                            Alignment.Start
                                        },
                                    ) {
                                    val isActionsMenuOpen =
                                        viewModel.openMessageActionsFor == localChatMessage.chatMessage.id
                                    val isRichMarkdown = remember(localChatMessage.chatMessage.content) {
                                        ChatMarkdown.hasRichBlockFormatting(localChatMessage.chatMessage.content)
                                    }
                                    val isHighlighted =
                                        highlightedMessageId == localChatMessage.chatMessage.id ||
                                            activeSearchMatchMessageId == localChatMessage.chatMessage.id
                                    val hasQuote = localChatMessage.chatMessage.replyToEventId != null ||
                                        localChatMessage.chatMessage.replyToMessageId != null
                                    val quotedMessage = if (hasQuote) {
                                        remember(
                                            localChatMessage.chatMessage,
                                            chatRoomDetailMessageListUIState.chatMessageList,
                                            viewModel.nip17RumorToPayloadId,
                                            viewModel.quotedOutsideWindow,
                                        ) {
                                            viewModel.resolveQuotedMessage(
                                                message = localChatMessage.chatMessage,
                                                allMessages = chatRoomDetailMessageListUIState.chatMessageList,
                                            )
                                        }
                                    } else {
                                        null
                                    }

                                    MessageBubbleWithHoverActions(
                                        isUserMessage = localChatMessage.chatMessage.isUserMessage,
                                        isHovered = isRowHovered,
                                        isActionsMenuOpen = isActionsMenuOpen,
                                        interactionSource = rowInteractionSource,
                                        onReact = if (canReact) {
                                            { viewModel.openReactionEmojiPicker(localChatMessage.chatMessage) }
                                        } else {
                                            null
                                        },
                                        onReply = if (canReply) {
                                            { viewModel.startReply(localChatMessage) }
                                        } else {
                                            null
                                        },
                                        onReplyInThread = if (canReplyInThread && threadRootId != null) {
                                            { viewModel.openThread(threadRootId) }
                                        } else {
                                            null
                                        },
                                        onCopy = if (canCopy) copyMessage else null,
                                    ) {
                                        Card(
                                                modifier = Modifier.widthIn(
                                                    max = if (!localChatMessage.chatMessage.isUserMessage && isRichMarkdown) {
                                                        screenWidth * 0.92f
                                                    } else {
                                                        screenWidth * 0.8f
                                                    }
                                                ).wrapContentWidth(),
                                                border = if (isHighlighted) {
                                                    BorderStroke(
                                                        MaterialTheme.spacing.space25,
                                                        MaterialTheme.colorScheme.primary,
                                                    )
                                                } else {
                                                    null
                                                },
                                                colors = if (!localChatMessage.chatMessage.isUserMessage && isRichMarkdown) {
                                                    CardDefaults.cardColors(
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                                                    )
                                                } else {
                                                    CardDefaults.cardColors()
                                                },
                                                onClick = {
                                                    if (canOpenActions) {
                                                        viewModel.openMessageActions(localChatMessage.chatMessage.id)
                                                    }
                                                },
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(MaterialTheme.spacing.space125),
                                                    horizontalAlignment = if (localChatMessage.chatMessage.isUserMessage) {
                                                        Alignment.End
                                                    } else {
                                                        Alignment.Start
                                                    },
                                                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75)
                                                ) {
                                                    if (localChatMessage.chatMessage.isUserMessage.not() && !isGroupedContinuation) {
                                                        Text(
                                                            text = localChatMessage.profile?.humanReadableNameOrPubkey() ?: localChatMessage.chatMessage.senderPublicKey,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.MiddleEllipsis,
                                                            color = ProfileColor.fromPublicKey(localChatMessage.chatMessage.senderPublicKey),
                                                            style = MaterialTheme.typography.labelSmall
                                                        )
                                                    }

                                                    // A readable direct message must never
                                                    // pass for a public one. The label says
                                                    // who the other party is, since that is
                                                    // the thing a reader would otherwise
                                                    // assume was the whole room.
                                                    if (localChatMessage.chatMessage.messageType == ChatMessage.TYPE_DIRECT_MESSAGE) {
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Icon(
                                                                Icons.Default.Lock,
                                                                contentDescription = Decorative,
                                                                modifier = Modifier.size(12.dp),
                                                                tint = MaterialTheme.colorScheme.primary
                                                            )
                                                            Text(
                                                                text = if (localChatMessage.chatMessage.isUserMessage) {
                                                                    stringResource(Res.string.private_to, viewModel.nameFor(localChatMessage.chatMessage.directMessageRecipientPublicKey))
                                                                } else {
                                                                    stringResource(Res.string.private_to_you)
                                                                },
                                                                color = MaterialTheme.colorScheme.primary,
                                                                style = MaterialTheme.typography.labelSmall
                                                            )
                                                        }
                                                    }

                                                    if (hasQuote) {
                                                        val quoteAuthorName = quotedMessage?.let { quoted ->
                                                            quoted.profile?.humanReadableNameOrPubkey()
                                                                ?: viewModel.nameFor(quoted.chatMessage.senderPublicKey)
                                                        }
                                                        val quotedVoice = quotedMessage?.takeIf { it.chatMessage.content.isBlank() }?.let(viewModel::voiceNoteOf)
                                                        val quoteSnippet = if (quotedVoice != null) {
                                                            stringResource(Res.string.voice_message_preview, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.clock(quotedVoice.durationSeconds))
                                                        } else if (quotedMessage != null) {
                                                            ChatReplies.formatQuotePreview(
                                                                content = quotedMessage.chatMessage.content,
                                                                resolveName = viewModel::nameFor,
                                                            )
                                                        } else {
                                                            stringResource(Res.string.original_message_unavailable)
                                                        }
                                                        val quoteAccentColor = if (quotedMessage != null) {
                                                            ProfileColor.fromPublicKey(quotedMessage.chatMessage.senderPublicKey)
                                                        } else {
                                                            MaterialTheme.colorScheme.outline
                                                        }
                                                        val onJumpToQuote = quotedMessage?.let { target ->
                                                            entryIndexByMessageId[target.chatMessage.id]?.let { targetEntryIndex ->
                                                                {
                                                                    highlightedMessageId = target.chatMessage.id
                                                                    highlightNonce++
                                                                    coroutineScope.launch {
                                                                        listState.animateScrollToItem(leadingHeaderCount + targetEntryIndex)
                                                                    }
                                                                    Unit
                                                                }
                                                            }
                                                        }
                                                        QuotedReplyCard(
                                                            authorName = quoteAuthorName,
                                                            previewText = quoteSnippet,
                                                            accentColor = quoteAccentColor,
                                                            onClick = onJumpToQuote,
                                                            hasLinkPreview = quotedMessage?.linkPreview != null,
                                                        )
                                                    }

                                                    // The message's files (docs/p2p-media-webtorrent.md, Phase 8),
                                                    // keyed as its reactions are: the inner event id, or the rumor's.
                                                    val messageAttachments = viewModel.attachmentsOf(localChatMessage)
                                                    if (messageAttachments.isNotEmpty()) {
                                                        val localNetworkPermission = rememberLocalNetworkPermission()
                                                        MessageAttachments(
                                                            attachments = messageAttachments,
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

                                                    // A file message with no caption has no words of its own to show.
                                                    if (messageAttachments.isEmpty() || localChatMessage.chatMessage.content.isNotBlank()) {
                                                        ChatMessageBody(
                                                            content = localChatMessage.chatMessage.content,
                                                            resolveName = viewModel::nameFor,
                                                            isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                                            onCopyText = { text ->
                                                                copyChatText(
                                                                    clipboardManager = clipboardManager,
                                                                    text = text,
                                                                    isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                                                )
                                                            },
                                                        )
                                                    }
                                                    // docs/link-previews.md, Phase 4: the preview its sender carried, never fetched here.
                                                    localChatMessage.linkPreview?.let { preview ->
                                                        val uriHandler = LocalUriHandler.current
                                                        LinkPreviewCard(preview = preview, onOpen = { uriHandler.openUri(preview.url) })
                                                    }

                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(
                                                            MaterialTheme.spacing.space125,
                                                            Alignment.End
                                                        ),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            text = localChatMessage.chatMessage.createdAt.toFormattedTimeAndDateString(),
                                                            style = MaterialTheme.typography.labelSmall
                                                        )
                                                        localChatMessage.chatMessage.expiresAt?.let { DisappearsIcon(it) }
                                                        if (localChatMessage.travelledOverMesh) {
                                                            mobi.giza.compose.ui.composable.nearby.TravelledNearbyIcon()
                                                        }
                                                        if (localChatMessage.chatMessage.isUserMessage) {
                                                            DeliveryStatusIcon(
                                                                localChatMessage.deliveryStatus,
                                                                isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                                            )
                                                        }

                                                    }
                                                }
                                            }

                                            DropdownMenu(
                                                expanded = isActionsMenuOpen,
                                                onDismissRequest = { viewModel.openMessageActions(null) }
                                            ) {
                                                if (canReact) {
                                                    QuickReactionBar(
                                                        selectedEmojis = selectedReactionEmojis,
                                                        onSelectEmoji = { emoji ->
                                                            viewModel.toggleReaction(
                                                                message = localChatMessage.chatMessage,
                                                                emoji = emoji,
                                                                onError = { notify(reactionErrorNotice) },
                                                            )
                                                        },
                                                        onOpenMore = {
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
                                                            viewModel.openReactionDetails(localChatMessage.chatMessage, null)
                                                        },
                                                    )
                                                }
                                                if (canReply) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.reply))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = Decorative)
                                                        },
                                                        onClick = { viewModel.startReply(localChatMessage) },
                                                    )
                                                }
                                                if (canReplyInThread && threadRootId != null) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.reply_in_thread))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.Outlined.Forum, contentDescription = Decorative)
                                                        },
                                                        onClick = { viewModel.openThread(threadRootId) },
                                                    )
                                                }
                                                if (canCopy) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.copy_message))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                                                        },
                                                        onClick = copyMessage,
                                                    )
                                                }
                                                // Every message has a sent time; one this device sent has a delivery too.
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(stringResource(Res.string.message_info))
                                                    },
                                                    leadingIcon = {
                                                        Icon(Icons.Default.Info, contentDescription = Decorative)
                                                    },
                                                    onClick = { viewModel.openDeliveryInfo(localChatMessage.chatMessage.id) },
                                                )
                                                if (NotesToSelf.canSaveToNotes(
                                                        isInNotesRoom = viewModel.localChatRoom.isNotesToSelf,
                                                        messageType = localChatMessage.chatMessage.messageType,
                                                        content = localChatMessage.chatMessage.content,
                                                        isOwn = localChatMessage.chatMessage.isUserMessage,
                                                        expires = localChatMessage.chatMessage.expiresAt != null,
                                                    )
                                                ) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.save_to_notes_to_self))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.Default.EditNote, contentDescription = Decorative)
                                                        },
                                                        onClick = {
                                                            val plain = formatChatMessageForClipboard(
                                                                content = localChatMessage.chatMessage.content,
                                                                resolveName = viewModel::nameFor,
                                                            )
                                                            viewModel.saveToNotes(plain) { result ->
                                                                notify(if (result.isSuccess) savedToNotesNotice else couldNotSaveToNotesNotice)
                                                            }
                                                        },
                                                    )
                                                }
                                                if (viewModel.localChatRoom.isNotesToSelf && localChatMessage.chatMessage.isUserMessage) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.notes_to_self_delete))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.Default.Delete, contentDescription = Decorative)
                                                        },
                                                        onClick = { viewModel.askToDelete(localChatMessage.chatMessage) },
                                                    )
                                                }
                                                if (canReplyPrivately) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(stringResource(Res.string.reply_privately_to, viewModel.nameFor(localChatMessage.chatMessage.senderPublicKey)))
                                                        },
                                                        leadingIcon = {
                                                            Icon(Icons.Default.Lock, contentDescription = Decorative)
                                                        },
                                                        onClick = {
                                                            viewModel.participantFor(localChatMessage.chatMessage.senderPublicKey)
                                                                ?.let { viewModel.startDirectMessage(it) }
                                                        }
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
                                            modifier = Modifier.padding(top = MaterialTheme.spacing.space25),
                                            onAddReaction = if (canReact) {
                                                { viewModel.openReactionEmojiPicker(localChatMessage.chatMessage) }
                                            } else {
                                                null
                                            },
                                        )
                                    }

                                    if (threadData != null && threadRootId != null) {
                                        val countText = when {
                                            threadData.replyCount == 1 -> stringResource(Res.string.thread_one_reply)
                                            threadData.replyCount > 1 -> stringResource(Res.string.thread_n_replies, threadData.replyCount)
                                            threadData.noticeCount == 1 -> stringResource(Res.string.thread_one_status_update)
                                            else -> stringResource(Res.string.thread_n_status_updates, threadData.noticeCount)
                                        }
                                        val summaryText = stringResource(
                                            Res.string.thread_reply_summary,
                                            countText,
                                            threadData.lastReplyAt.toFormattedTimeAndDateString(),
                                        )
                                        TextButton(
                                            onClick = { viewModel.openThread(threadRootId) },
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Forum,
                                                contentDescription = Decorative,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.relatedGap))
                                            Text(
                                                text = summaryText,
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                    }
                                }
                            }
                        }
                        if (isScrolledUp) {
                            SmallFloatingActionButton(
                                onClick = {
                                    coroutineScope.launch {
                                        listState.animateScrollToItem(0)
                                    }
                                },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(MaterialTheme.spacing.space150),
                            ) {
                                if (unreadWhileScrolledUp > 0) {
                                    BadgedBox(
                                        badge = {
                                            Badge {
                                                Text(text = unreadWhileScrolledUp.toString())
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.KeyboardArrowDown,
                                            contentDescription = stringResource(Res.string.scroll_to_bottom),
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = stringResource(Res.string.scroll_to_bottom),
                                    )
                                }
                            }
                        }
                        }
                    }
                }
            }
            ChatMessageListUIState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                )  {
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )
                    Text(
                        text = stringResource(Res.string.loading),
                        textAlign = TextAlign.Center
                    )
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )

                    LoadingIndicator()
                }
            }
        }
    }
}
/**
 * What the group is waiting on this member to sign, standing at the foot of the
 * transcript.
 *
 * A proposal announces itself as a line and then the conversation carries it
 * upward, but the decision it asks for does not expire with the scroll -- and a
 * member who has not answered is what the whole room is waiting on. So the ask
 * is restated where the reader already is, under the newest message, and is gone
 * the moment nothing is owed. Nothing to dismiss: there is no state here beyond
 * whether the group still needs an answer.
 *
 * Named after what it signs when there is one of them, because "a proposal is
 * waiting" is not something anybody can decide about. With several, the count is
 * the honest summary -- naming one of several here would say the others were not
 * there.
 *
 * It opens the room's proposals rather than the one it names, in every case. The
 * transcript's own lines are the way to one proposal; this is the standing count
 * of what is owed, and the queue is the screen that answers the question it
 * raises -- including for the one it could not name.
 */
/**
 * What a ceremony in this room still wants from this member, under the newest
 * message.
 *
 * The counterpart to [ProposalsAwaitingYouNotice], for the other thing a room can
 * be owed. It matters more in a NIP-17 room than a signing notice does, because a
 * NIP-17 room is where ceremonies happen and a ceremony cannot finish until every
 * member has taken part -- so one member not finding their request stalls everyone
 * indefinitely, with nothing on any screen saying why.
 *
 * Unlike the signing notice this opens the ceremony it names rather than a queue.
 * There is no queue of ceremonies to open, and naming one is honest: with several,
 * the count is shown and the newest is opened, which is the one a member is most
 * likely to have just been asked about.
 *
 * The coordinator's case has no approval gate behind it at all. A ceremony that
 * has produced a key still needs its state signed and its room created, and the
 * member who opened it is the one who does that -- so `roomAwaitingCreation`
 * earns a place here beside the gates, and stops being asked for the moment the
 * room exists.
 */
@Composable
internal fun CeremoniesAwaitingYouNotice(
    ceremonies: List<ChatMessageListViewModel.AwaitingCeremony>,
    onClick: (ChatMessageListViewModel.AwaitingCeremony) -> Unit,
) {
    val single = ceremonies.singleOrNull()

    // Each named by the group it makes: the same people may run more than one
    // ceremony in a room (docs/nip17-multiple-ceremonies.md).
    val headline = when {
        single == null -> stringResource(Res.string.ceremonies_need_you, ceremonies.size)
        single.subject != null -> stringResource(Res.string.the_key_ceremony_for_needs_you, MarmotGroupName.display(single.subject))
        single.isSubgroup -> stringResource(Res.string.the_subgroups_key_ceremony_needs_you)
        else -> stringResource(Res.string.the_key_ceremony_needs_you)
    }

    // What it wants, in the words the approval screen uses for the same step, so
    // a member is not asked twice in two vocabularies. The gate comes first: an
    // approval is owed by this member and cannot be done by anybody else, while
    // finishing the setup is work the coordinator can come back to.
    //
    // Joining is the only gate a ceremony has (docs/automatic-key-ceremony.md).
    // The two rounds after it are never asked for, so they say nothing here.
    val detail = if (single == null) {
        // Several: which ones, so a member knows what the count is of.
        ceremonies.mapNotNull { it.subject?.let(MarmotGroupName::display) }.takeIf { it.isNotEmpty() }?.joinToString(", ")
    } else single.let {
        when (val ask = it.ask) {
            is ChatMessageListViewModel.Ask.SharedKeyStep -> when (ask.step) {
                DkgApprovalStep.HOST_KEY -> stringResource(Res.string.join_the_ceremony_by_publishing_your_key)
                DkgApprovalStep.ROUND_1, DkgApprovalStep.ROUND_2 -> null
            }
            is ChatMessageListViewModel.Ask.RoomCreation -> stringResource(Res.string.the_group_has_its_key_finish_setting_it_up)
        }
    }

    Card(
        onClick = { onClick(ceremonies.first()) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.space50),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space150),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Key, contentDescription = Decorative)

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)
            ) {
                Text(text = headline, style = MaterialTheme.typography.labelMedium)

                if (detail != null) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Text(
                text = stringResource(Res.string.open),
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun ProposalsAwaitingYouNotice(
    proposals: List<ChatMessageListViewModel.AwaitingProposal>,
    onClick: () -> Unit,
) {
    val single = proposals.singleOrNull()

    val summary = single?.lead
        ?.let { lead ->
            listOfNotNull(lead.label, lead.detail.takeIf { it.isNotBlank() })
                .joinToString(" · ")
        }
        // Two ways for a proposal to have no lead, and they are different
        // situations: a session can exist before its proposal has arrived, and a
        // proposal can arrive holding events this build cannot read. Said the
        // same way the proposal list says it.
        ?: single?.let {
            if (it.eventCount == 0) {
                "Nothing has arrived to sign yet"
            } else {
                "None of its events could be read"
            }
        }

    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.space50),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space150),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Draw,
                contentDescription = Decorative
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)
            ) {
                Text(
                    text = if (single != null) {
                        stringResource(Res.string.waiting_for_your_signature)
                    } else {
                        stringResource(Res.string.proposals_are_waiting_for_your_signature, proposals.size)
                    },
                    style = MaterialTheme.typography.labelMedium
                )

                if (summary != null) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // The same word the transcript's own request lines use for the same
            // thing, so a member reading down the room is not asked twice in two
            // vocabularies.
            Text(
                text = stringResource(Res.string.review),
                style = MaterialTheme.typography.labelLarge
            )

            Icon(
                Icons.Default.ChevronRight,
                contentDescription = "Open the group's proposals"
            )
        }
    }
}

/**
 * A private message this device cannot read, as a system line.
 *
 * Deliberately not a bubble. The group is meant to know that a private message was sent
 * and to whom -- that is the honest half of the feature -- but an empty bubble attributed
 * to the sender would read as them having said nothing, and a bubble with placeholder text
 * would read as them having said the placeholder.
 *
 * Not tappable: there is nothing behind it to open. See docs/marmot-direct-messages.md.
 */
@Composable
private fun PrivateMessageNotice(
    sender: String,
    recipient: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.space250, vertical = MaterialTheme.spacing.space125),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Lock,
            contentDescription = Decorative,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            text = stringResource(Res.string.sent_a_private_message_to, sender, recipient),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

/**
 * A ChillDKG milestone, as a system line across the transcript.
 *
 * Deliberately not a bubble: nobody said this, and giving it a sender and a side
 * would make the coordinator appear to have announced it. It is tappable because
 * the point of telling the group is to give them somewhere to go — a ritual only
 * finishes once every member's device has taken part, and the ladder that shows
 * who it is waiting on lives on the shared-key screen.
 */
@Composable
internal fun AgentNoticeRunRow(
    run: AgentNotices.TranscriptDisplayEntry.AgentNoticeRun,
    expanded: Boolean,
    newestFirst: Boolean,
    onToggle: () -> Unit,
) {
    val toggleLabel = when {
        expanded -> stringResource(Res.string.agent_notice_hide_earlier_updates)
        run.earlier.size == 1 -> stringResource(Res.string.agent_notice_one_earlier_update)
        else -> stringResource(Res.string.agent_notice_n_earlier_updates, run.earlier.size)
    }
    // Inside a single Column, top-to-bottom is always chronological (oldest -> newest),
    // matching both LazyColumn(reverseLayout = true) and chronological thread panels.
    val chronologicalEarlier = remember(run.earlier, newestFirst) {
        if (newestFirst) run.earlier.asReversed() else run.earlier
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (expanded) {
            chronologicalEarlier.forEach { older ->
                RitualNotice(
                    localChatMessage = older,
                    isAnswered = true,
                    isSettled = true,
                    onClick = null,
                    opens = null,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MaterialTheme.spacing.space250),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onToggle) {
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = Decorative,
                )
                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space50))
                Text(
                    text = toggleLabel,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        RitualNotice(
            localChatMessage = run.latest,
            isAnswered = true,
            isSettled = true,
            onClick = null,
            opens = null,
        )
    }
}

@Composable
internal fun RitualNotice(
    localChatMessage: LocalChatMessage,
    isAnswered: Boolean,
    isSettled: Boolean,
    /** Null for a line that leads nowhere, or names no ceremony, which then opens nothing. */
    onClick: (() -> Unit)?,
    /**
     * What a tap opens, as the chevron's description; null draws no chevron. Each family
     * opens its own screen, and one description for all of them told a screen reader
     * every signing line opened the shared key ceremony.
     */
    opens: String?,
) {
    val chatMessage = localChatMessage.chatMessage

    // One per stage. A ceremony puts a dozen-odd lines in a row into the transcript,
    // and with a single icon on all of them the reader has to actually read each to
    // tell "somebody joined" from "somebody contributed" from "you are being asked
    // for something". A request shares its stage's icon rather than getting a
    // distinct one: it is the same step, before rather than after, and the primary
    // tint and the Review affordance already say which.
    val icon = when (chatMessage.messageType) {
        ChatMessage.TYPE_DKG_STARTED -> Icons.Default.Key
        ChatMessage.TYPE_DKG_HOST_KEY -> Icons.Default.PersonAdd
        ChatMessage.TYPE_DKG_ROUND_1 -> Icons.Default.Upload
        ChatMessage.TYPE_DKG_COORDINATOR_ROUND_1 -> Icons.Default.CallMerge
        ChatMessage.TYPE_DKG_ROUND_2 -> Icons.Default.FactCheck
        ChatMessage.TYPE_DKG_CERTIFICATE -> Icons.Default.WorkspacePremium
        ChatMessage.TYPE_DKG_COMPLETE -> Icons.Default.CheckCircle
        ChatMessage.TYPE_DKG_FAILED -> Icons.Default.ErrorOutline

        ChatMessage.TYPE_DKG_APPROVAL_NEEDED_HOST_KEY -> Icons.Default.PersonAdd
        ChatMessage.TYPE_DKG_APPROVAL_NEEDED_ROUND_1 -> Icons.Default.Upload
        ChatMessage.TYPE_DKG_APPROVAL_NEEDED_ROUND_2 -> Icons.Default.FactCheck


        ChatMessage.TYPE_FROST_STARTED -> Icons.Default.Draw
        ChatMessage.TYPE_FROST_NONCE -> Icons.Default.Upload
        ChatMessage.TYPE_FROST_SIGNER_SET -> Icons.Default.Groups
        ChatMessage.TYPE_FROST_PARTIAL_SIGNATURE -> Icons.Default.Draw
        ChatMessage.TYPE_FROST_SIGNATURE -> Icons.Default.WorkspacePremium
        ChatMessage.TYPE_FROST_COMPLETE -> Icons.Default.CheckCircle
        ChatMessage.TYPE_FROST_FAILED -> Icons.Default.ErrorOutline
        // A refusal the session survived. Quiet on purpose: it is not an error,
        // and the one that ends a session is written as a failure instead.
        ChatMessage.TYPE_FROST_DECLINED -> Icons.Default.Block
        // Nothing moved; somebody knocked. Its own icon rather than the
        // proposal's, so that a resend does not read as a second proposal --
        // which is the one thing a session must never have.
        ChatMessage.TYPE_FROST_RESENT -> Icons.Default.Campaign
        ChatMessage.TYPE_FROST_APPROVAL_NEEDED -> Icons.Default.Draw

        ChatMessage.TYPE_CHRONICLE_REQUESTED -> Icons.Default.History
        ChatMessage.TYPE_CHRONICLE_SENT -> Icons.Default.Upload
        ChatMessage.TYPE_CHRONICLE_RECEIVED -> Icons.Default.Download

        // An invite made and an invite sent are two separate steps on the deferred
        // path, so they get separate icons -- the whole reason both lines exist is
        // to be able to see that the first happened and the second did not.
        ChatMessage.TYPE_SUBGROUP_CERTIFIED -> Icons.Default.AccountTree
        // A Bennu member's wallet, which Giza takes no part in: the same icon as a refusal.
        ChatMessage.TYPE_WALLET_NOT_TAKEN_PART_IN -> Icons.Default.Block
        ChatMessage.TYPE_MEMBER_INVITED -> Icons.Default.PersonAdd
        ChatMessage.TYPE_MEMBER_INVITE_SENT -> Icons.Default.Upload
        ChatMessage.TYPE_MEMBER_INVITE_FAILED -> Icons.Default.ErrorOutline
        // About a person, not an invite: the profile this device could not let in.
        ChatMessage.TYPE_WELCOME_REFUSED_OTHER_PROFILE -> Icons.Default.PersonOff
        ChatMessage.TYPE_CHANGE_REJECTED -> Icons.Default.ErrorOutline
        ChatMessage.TYPE_ADMIN_ADDED -> Icons.Default.AdminPanelSettings
        ChatMessage.TYPE_ADMIN_REMOVED -> Icons.Default.RemoveModerator
        ChatMessage.TYPE_ADMIN_OFFERED -> Icons.Default.AdminPanelSettings
        ChatMessage.TYPE_CHANGE_NOT_APPLIED -> Icons.Default.Block

        ChatMessage.TYPE_CONFEDERATION_PROPOSED -> Icons.Default.Hub
        ChatMessage.TYPE_CONFEDERATION_ACCEPTED -> Icons.Default.CheckCircle
        ChatMessage.TYPE_CONFEDERATION_REJECTED -> Icons.Default.Block
        ChatMessage.TYPE_CONFEDERATION_WITHDRAWN -> Icons.Default.Undo
        ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED -> Icons.Default.Key
        ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE -> Icons.Default.CheckCircle
        ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED -> Icons.Default.ErrorOutline
        ChatMessage.TYPE_CONFEDERATION_FORMED -> Icons.Default.Hub
        ChatMessage.TYPE_CONFEDERATION_SIGNING_PROPOSED -> Icons.Default.Draw
        ChatMessage.TYPE_CONFEDERATION_SIGNING_ASKED -> Icons.Default.Draw
        ChatMessage.TYPE_CONFEDERATION_SIGNING_FAILED -> Icons.Default.ErrorOutline
        ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED -> Icons.Default.Edit
        ChatMessage.TYPE_CONFEDERATION_PROFILE_ENDORSED -> Icons.Default.CheckCircle
        ChatMessage.TYPE_CONFEDERATION_PROFILE_OBJECTED -> Icons.Default.Block
        ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED -> Icons.Default.Hub

        ChatMessage.TYPE_AGENT_LIFECYCLE -> Icons.Default.PowerSettingsNew
        ChatMessage.TYPE_AGENT_PROGRESS -> Icons.Default.Schedule
        ChatMessage.TYPE_AGENT_WARNING -> Icons.Default.WarningAmber
        ChatMessage.TYPE_AGENT_APPROVAL_REPLY -> Icons.Default.CheckCircle

        else -> Icons.Default.PanTool
    }

    // The requests are the ritual lines that ask rather than report, and the ones
    // the ceremony cannot get past on its own. Everything else here is deliberately
    // quiet; these are not.
    // An answered request is history, not a summons: it keeps its stage's icon so
    // the step is still recognisable, but drops the colour and the call to action.
    // So is a settled one -- declined, abandoned, or signed by a quorum that did
    // not need this member. Nothing was answered there, so it gets no tick, but
    // offering to review it would be offering a decision that has already gone by.
    val asks = chatMessage.messageType in ChatMessage.DKG_REQUEST_TYPES ||
        chatMessage.messageType in ChatMessage.FROST_REQUEST_TYPES
    val isRequest = asks && !isAnswered && !isSettled

    val tint = when {
        chatMessage.messageType == ChatMessage.TYPE_DKG_FAILED ||
            chatMessage.messageType == ChatMessage.TYPE_FROST_FAILED ||
            chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED ||
            chatMessage.messageType == ChatMessage.TYPE_WELCOME_REFUSED_OTHER_PROFILE ||
            chatMessage.messageType == ChatMessage.TYPE_CHANGE_REJECTED ||
            chatMessage.messageType == ChatMessage.TYPE_CHANGE_NOT_APPLIED ->
            MaterialTheme.colorScheme.error
        isRequest -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = MaterialTheme.spacing.space250, vertical = MaterialTheme.spacing.space125),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = Decorative,
            tint = tint
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)
        ) {
            Text(
                text = buildAnnotatedString {
                    // Somebody opened this ceremony, or somebody walked away from it,
                    // and which member that was is the point of the line. Resolved
                    // from the joined profile rather than written into the content,
                    // so it follows a rename and is not stuck on the "LOADING..."
                    // placeholder a member is given the moment they are first seen.
                    if (chatMessage.messageType in ChatMessage.DKG_AUTHORED_TYPES ||
                        chatMessage.messageType in ChatMessage.FROST_AUTHORED_TYPES ||
                        chatMessage.messageType in ChatMessage.STORED_SECRET_AUTHORED_TYPES ||
                        chatMessage.messageType in ChatMessage.AGENT_NOTICE_TYPES ||
                        chatMessage.messageType == ChatMessage.TYPE_AGENT_APPROVAL_REPLY
                    ) {
                        withStyle(
                            SpanStyle(color = ProfileColor.fromPublicKey(chatMessage.senderPublicKey))
                        ) {
                            append(
                                if (chatMessage.isUserMessage) {
                                    stringResource(Res.string.you)
                                } else {
                                    localChatMessage.profile?.humanReadableNameOrPubkey()
                                        ?: chatMessage.senderPublicKey.shortened()
                                }
                            )
                        }
                        append(" ")
                    }

                    val bodyText = when (chatMessage.messageType) {
                        in ChatMessage.AGENT_NOTICE_TYPES ->
                            AgentNotices.stripLeadingStatusEmoji(chatMessage.content)
                        ChatMessage.TYPE_AGENT_APPROVAL_REPLY ->
                            AgentApprovals.replyPreviewText(chatMessage.content)
                        else -> chatMessage.content
                    }
                    append(bodyText)
                },
                style = MaterialTheme.typography.bodySmall,
                color = tint
            )

            Text(
                text = chatMessage.createdAt.toFormattedTimeAndDateString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (isRequest) {
            Text(
                text = stringResource(Res.string.review),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        } else if (asks && isAnswered) {
            // Only a request can have been approved. The lines that report rather
            // than ask are passed as answered to keep them quiet, and a tick on
            // "the group made a subgroup" would claim the reader approved it.
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = stringResource(Res.string.you_approved_this),
                tint = MaterialTheme.colorScheme.primary
            )
        }

        if (opens != null && onClick != null) {
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = opens,
                tint = tint
            )
        }
    }
}

@Composable
private fun InRoomSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchCount: Int,
    activeMatchIndex: Int,
    onPreviousMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = MaterialTheme.spacing.space25,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = MaterialTheme.spacing.space100,
                    vertical = MaterialTheme.spacing.space50,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text(stringResource(Res.string.search_in_room)) },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = Decorative)
                },
            )
            if (query.isNotBlank()) {
                Text(
                    text = if (matchCount > 0) {
                        stringResource(Res.string.search_match_counter, activeMatchIndex + 1, matchCount)
                    } else {
                        stringResource(Res.string.no_matches)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = onPreviousMatch,
                enabled = matchCount > 0,
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowUp,
                    contentDescription = stringResource(Res.string.previous_match),
                )
            }
            IconButton(
                onClick = onNextMatch,
                enabled = matchCount > 0,
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(Res.string.next_match),
                )
            }
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(Res.string.close_search),
                )
            }
        }
    }
}

@Composable
private fun QuotedReplyCard(
    authorName: String?,
    previewText: String,
    accentColor: androidx.compose.ui.graphics.Color,
    onClick: (() -> Unit)?,
    hasLinkPreview: Boolean = false,
) {
    val shape = RoundedCornerShape(MaterialTheme.spacing.space75)
    val containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .height(IntrinsicSize.Min)
                .padding(MaterialTheme.spacing.space75),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(MaterialTheme.spacing.space25)
                    .fillMaxHeight()
                    .background(accentColor, RoundedCornerShape(MaterialTheme.spacing.space25))
            )
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                if (!authorName.isNullOrBlank()) {
                    Text(
                        text = authorName,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        color = accentColor,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The quoted message carries a link preview, which the quote does not
                    // repeat, so the icon says so out loud (docs/link-previews.md, Phase 6).
                    if (hasLinkPreview) {
                        Icon(
                            Icons.Default.Link,
                            contentDescription = stringResource(Res.string.quoted_message_has_link_preview),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = previewText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = containerColor,
        ) {
            content()
        }
    } else {
        Surface(
            shape = shape,
            color = containerColor,
        ) {
            content()
        }
    }
}

internal fun copyChatText(
    clipboardManager: ClipboardManager,
    text: String,
    isNotesToSelf: Boolean,
    expiryAfter: Duration = ClipboardExpiry.DEFAULT_AFTER,
    expiryScope: CoroutineScope = ClipboardExpiry.defaultScope,
) {
    clipboardManager.setText(AnnotatedString(text))
    // A note to self is where people keep what they would not
    // leave lying on a clipboard (docs/notes-to-self.md, D9).
    if (isNotesToSelf) {
        ClipboardExpiry.clearLater(clipboardManager, text, after = expiryAfter, scope = expiryScope)
    }
}

@Composable
internal fun ChatMessageBody(
    content: String,
    resolveName: (HexKey) -> String,
    isNotesToSelf: Boolean,
    onCopyText: (String) -> Unit,
) {
    if (isNotesToSelf) {
        // No SelectionContainer: selection/keyboard copy would bypass ClipboardExpiry.clearLater.
        ChatMarkdownText(
            content = content,
            resolveName = resolveName,
            onCopyText = onCopyText,
        )
    } else {
        SelectionContainer {
            ChatMarkdownText(
                content = content,
                resolveName = resolveName,
                onCopyText = onCopyText,
            )
        }
    }
}

/** How close to the window's oldest line a reader gets before the next page is read. */
private const val LOAD_OLDER_WITHIN = 15
