package mobi.giza.compose.ui.composable

import androidx.compose.runtime.remember
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import mobi.giza.compose.getPlatform
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.BottomAppBarDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import mobi.giza.compose.notifications.MarkReadWhileVisible
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.ui.composable.widgets.chat.ChatThreadPanel
import mobi.giza.compose.ui.composable.widgets.chat.mentionSpanStyle
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationChangeRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRoute
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.DkgRitualRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRitualRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.proposalDestination
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.ChatRoomMessagingViewModel
import mobi.giza.compose.ui.view.state.ChatRoomMessagingUIState
import mobi.giza.compose.ui.view.state.ProposalFilter
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.AgentApprovals
import mobi.giza.compose.ui.composable.widgets.chat.ChatTranscript
import mobi.giza.compose.ui.composable.widgets.chat.PendingApprovalStrip
import androidx.compose.runtime.mutableLongStateOf
import kotlin.time.Clock
import kotlinx.coroutines.delay
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.resources.Res
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.creating_new_chat
import mobi.giza.compose.resources.direct_message_detail
import mobi.giza.compose.resources.direct_message_functionality_will_be_here
import mobi.giza.compose.resources.say_what_now
import mobi.giza.compose.resources.private_message_to
import mobi.giza.compose.resources.private_to
import mobi.giza.compose.resources.promotion_accepted
import mobi.giza.compose.resources.remove_mention
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.ConformancePreviews

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChatRoomMessagingScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    initialChatRoomMessagingUIState: ChatRoomMessagingUIState = ChatRoomMessagingUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    frostSigningRepository: FrostSigningRepository,
    dkgRepository: DkgRepository,
    onNavigateToRouteAndPopUpInclusive: (Route) -> Unit,
    onNavigateToRoute: (Route) -> Unit,
    /**
     * `null` when this is the home screen's detail pane rather than a pushed route. In
     * the pane the room list is beside the transcript and there is nothing to pop, so
     * the bar draws no back button -- M3's list-detail has the list do that job. On a
     * phone the same screen is a destination, and the button is what leaves it.
     */
    onNavigateBack: (() -> Unit)?,
    /** How long what the user writes here lasts (docs/disappearing-messages.md, D12); none in a preview. */
    disappearingSettings: DisappearingSettingsStore? = remember {
        GizaRuntime.current()?.let { DisappearingSettingsStore(it.auxDatabaseManager.auxDatabase) }
    },
) {
    val chatRoomMessagingViewModel: ChatRoomMessagingViewModel = viewModel(
        factory = ChatRoomMessagingViewModel.factory(
            chatRoomId = chatRoomId,
            relayHint = relayHint,
            initialChatRoomMessagingUIState = initialChatRoomMessagingUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            activeUserPublicKey = activeUserPublicKey
        )
    )

    // Read while it is on screen, and the room the notification policy stays quiet about.
    // docs/notifications-and-background-sync.md, Phase 4.
    MarkReadWhileVisible(
        activeUserPublicKey = activeUserPublicKey,
        chatRoomId = chatRoomId,
        chatRepository = chatRepository,
    )

    ScreenStateTransition(chatRoomMessagingViewModel.chatRoomMessagingUIState) { uiState ->
    when (val chatRoomDetailUIState = uiState) {
            is ChatRoomMessagingUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )
                    Text(
                        text = chatRoomDetailUIState.message,
                    )
                }
            }
            is ChatRoomMessagingUIState.Loaded -> {
                val textFieldState = rememberTextFieldState()
                val dismissKeyboard = rememberDismissKeyboard()
                val dismissKeyboardOnDrag = remember(dismissKeyboard) {
                    dismissKeyboardOnDragConnection(dismissKeyboard)
                }

                val chatMessageListViewModel: mobi.giza.compose.ui.view.model.ChatMessageListViewModel = viewModel(
                    factory = mobi.giza.compose.ui.view.model.ChatMessageListViewModel.factory(
                        localChatRoom = chatRoomDetailUIState.localChatRoom,
                        nostrRepository = nostrRepository,
                        chatRepository = chatRepository,
                        frostSigningRepository = frostSigningRepository,
                        dkgRepository = dkgRepository,
                    )
                )

                Scaffold(
                    modifier = Modifier.imePadding(),
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                chatRoomDetailUIState.localChatRoom.RenderChatRoomTitleText()
                            },
                            navigationIcon = {
                                if (onNavigateBack != null) {
                                    NavigateBackButton {
                                        dismissKeyboard()
                                        onNavigateBack()
                                    }
                                }
                            },
                            actions = {
                                // A NIP-17 conversation's timer: an MLS room follows the group's own retention.
                                if (disappearingSettings != null && chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState == null) {
                                    DisappearingTimerAction(chatRoomId, activeUserPublicKey, disappearingSettings) {
                                        dismissKeyboard()
                                        onNavigateToRoute.invoke(DisappearingMessagesRoute(activeUserPublicKey, chatRoomId))
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        dismissKeyboard()
                                        // Navigate to the invite user screen...
                                        onNavigateToRoute.invoke(
                                            ChatRoomDetailRoute(
                                                chatRoomId = chatRoomId,
                                                activeUserPublicKey = activeUserPublicKey,
                                                relayHint = relayHint
                                            )
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = "View details..."
                                    )
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    LaunchedEffect(chatMessageListViewModel) {
                        chatMessageListViewModel.initiate()
                    }

                    val loadedMessages = (chatMessageListViewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded)
                        ?.chatMessageList
                    val activeThread = remember(loadedMessages, chatMessageListViewModel.activeThreadRootEventId) {
                        if (loadedMessages == null || chatMessageListViewModel.activeThreadRootEventId == null) {
                            null
                        } else {
                            chatMessageListViewModel.resolveActiveThread(
                                ChatThreads.partitionTranscript(loadedMessages)
                            )
                        }
                    }

                    val notify = rememberNotifier(rememberCoroutineScope())
                    val promotionAccepted = stringResource(Res.string.promotion_accepted)
                    val renderMainChannel: @Composable (Modifier) -> Unit = { paneModifier ->
                        Column(modifier = paneModifier) {
                            if (disappearingSettings != null && chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState == null) {
                                DisappearingNotice(chatRoomId, activeUserPublicKey, disappearingSettings) {
                                    onNavigateToRoute.invoke(DisappearingMessagesRoute(activeUserPublicKey, chatRoomId))
                                }
                            }
                            chatRoomDetailUIState.promotionOffer?.let { (offerId, from) ->
                                val fromName = chatRoomDetailUIState.localChatRoom.localParticipants
                                    .firstOrNull { it.participant.participantPublicKey == from }
                                    ?.profile?.humanReadableNameOrPubkey()
                                    ?: from.take(8)
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    PromotionOfferCard(fromName = fromName) {
                                        chatRoomMessagingViewModel.acceptPromotion(
                                            localChatRoom = chatRoomDetailUIState.localChatRoom,
                                            offerId = offerId,
                                        ) { failure ->
                                            notify(failure ?: promotionAccepted)
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .dismissKeyboardOnTapAndDrag(
                                        dismissKeyboard = dismissKeyboard,
                                        nestedScrollConnection = dismissKeyboardOnDrag,
                                    ),
                            ) {
                                key(true) {
                                    ChatTranscript(
                                        viewModel = chatMessageListViewModel,
                                        onOpenSharedKey = { dkgSessionId ->
                                            onNavigateToRoute.invoke(
                                                DkgRitualRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    dkgSessionId = dkgSessionId
                                                )
                                            )
                                        },
                                        onOpenConfederationChange = { changeId ->
                                            onNavigateToRoute.invoke(
                                                ConfederationChangeRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, changeId = changeId)
                                            )
                                        },
                                        onOpenConfederation = { confederationId ->
                                            onNavigateToRoute.invoke(
                                                ConfederationRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, confederationId = confederationId)
                                            )
                                        },
                                        onOpenKeyCeremony = { proposalId ->
                                            onNavigateToRoute.invoke(ConfederationRitualRoute(activeUserPublicKey = activeUserPublicKey, proposalId = proposalId))
                                        },
                                        onOpenSigning = { sessionId ->
                                            onNavigateToRoute.invoke(
                                                proposalDestination(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    sessionId = sessionId,
                                                    hasOtherDecisionsWaiting =
                                                        chatMessageListViewModel::hidesOtherDecisions
                                                )
                                            )
                                        },
                                        // The notice has just counted the proposals
                                        // waiting on this member and said so. Opening
                                        // the room's whole signing history from it
                                        // would have the reader look for the three it
                                        // named, so the chip is set on the way in.
                                        onOpenProposals = {
                                            onNavigateToRoute.invoke(
                                                ProposalListRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    filter = ProposalFilter.NEEDS_YOU
                                                )
                                            )
                                        }
                                    )
                                }
                            }

                            val roomMessages = (chatMessageListViewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded)
                                ?.chatMessageList
                                .orEmpty()
                            val roomApprovalDecisions = remember(roomMessages) {
                                AgentApprovals.resolveDecisions(roomMessages)
                            }
                            var approvalClockEpochSec by remember { mutableLongStateOf(Clock.System.now().epochSeconds) }
                            val pendingRoomApprovals = remember(roomMessages, roomApprovalDecisions, approvalClockEpochSec) {
                                AgentApprovals.pendingApprovals(
                                    messages = roomMessages,
                                    decisions = roomApprovalDecisions,
                                    nowEpochSec = approvalClockEpochSec,
                                )
                            }
                            val nextRoomApprovalExpiry = remember(pendingRoomApprovals) {
                                pendingRoomApprovals.mapNotNull { it.request.expiresAtEpochSec }.minOrNull()
                            }
                            LaunchedEffect(nextRoomApprovalExpiry) {
                                val target = nextRoomApprovalExpiry ?: return@LaunchedEffect
                                val waitMs = ((target - Clock.System.now().epochSeconds).coerceAtLeast(0L) + 1L) * 1000L
                                delay(waitMs)
                                approvalClockEpochSec = Clock.System.now().epochSeconds
                            }
                            if (pendingRoomApprovals.isNotEmpty()) {
                                val firstThreadRoot = pendingRoomApprovals.first().message.chatMessage.threadRootEventId
                                PendingApprovalStrip(
                                    pending = pendingRoomApprovals,
                                    onOpenItem = firstThreadRoot?.let { root ->
                                        { chatMessageListViewModel.openThread(root) }
                                    },
                                    onDeny = { item ->
                                        chatMessageListViewModel.sendAgentApprovalDecision(
                                            promptMessage = item.message,
                                            request = item.request,
                                            choice = AgentApprovals.ApprovalChoice.DENY,
                                        )
                                    },
                                )
                            }

                            val directMessageRecipient = chatMessageListViewModel.directMessageRecipient
                            ChatMessageComposer(
                                viewModel = chatMessageListViewModel,
                                activeUserPublicKey = activeUserPublicKey,
                                textFieldState = textFieldState,
                                directMessageRecipient = directMessageRecipient,
                                placeholderText = if (directMessageRecipient != null) {
                                    stringResource(
                                        Res.string.private_message_to,
                                        chatMessageListViewModel.nameFor(directMessageRecipient.participantPublicKey),
                                    )
                                } else {
                                    stringResource(Res.string.say_what_now)
                                },
                                onSend = {
                                    chatMessageListViewModel.sendMessage(
                                        textFieldState = textFieldState
                                    )
                                },
                            )
                        }
                    }

                    BoxWithConstraints(
                        modifier = Modifier
                            .padding(innerPadding)
                            .consumeWindowInsets(innerPadding)
                            .fillMaxSize()
                    ) {
                        when {
                            activeThread == null -> {
                                renderMainChannel(Modifier.readableContent().fillMaxSize())
                            }
                            maxWidth >= 760.dp -> {
                                Row(modifier = Modifier.fillMaxSize()) {
                                    renderMainChannel(Modifier.weight(1f).fillMaxHeight())
                                    VerticalDivider()
                                    ChatThreadPanel(
                                        viewModel = chatMessageListViewModel,
                                        activeUserPublicKey = activeUserPublicKey,
                                        thread = activeThread,
                                        compactMode = false,
                                        onClose = chatMessageListViewModel::closeThread,
                                        modifier = Modifier
                                            .weight(0.75f)
                                            .widthIn(min = 320.dp, max = 460.dp)
                                            .fillMaxHeight(),
                                    )
                                }
                            }
                            else -> {
                                ChatThreadPanel(
                                    viewModel = chatMessageListViewModel,
                                    activeUserPublicKey = activeUserPublicKey,
                                    thread = activeThread,
                                    compactMode = true,
                                    onClose = chatMessageListViewModel::closeThread,
                                    modifier = Modifier.readableContent().fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
            ChatRoomMessagingUIState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(
                        MaterialTheme.spacing.space250
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space250)
                ) {

                    Spacer(
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(Res.string.direct_message_detail),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = stringResource(Res.string.direct_message_functionality_will_be_here),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )

                    LoadingDataIndicator(
                        fillScreen = false
                    )

                    Spacer(
                        modifier = Modifier.weight(2f)
                    )
                }
            }
            ChatRoomMessagingUIState.InitiatingNewChat -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(
                        MaterialTheme.spacing.space250
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space250)
                ) {
                    Spacer(
                        modifier = Modifier.weight(1f)
                    )

                    Text(
                        text = stringResource(Res.string.creating_new_chat),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )

                    LoadingDataIndicator(
                        fillScreen = false
                    )

                    Spacer(
                        modifier = Modifier.weight(2f)
                    )

                    LaunchedEffect(true) {
                        chatRoomMessagingViewModel.initiateNewChat(
                            onNavigateToRouteAndPopUpInclusive
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(true) {
        if (initialChatRoomMessagingUIState == ChatRoomMessagingUIState.Loading) {
            chatRoomMessagingViewModel.initiateChatRoomDetail()
        }
    }
}

/**
 * Shared message composer used by both the main room stream and the Slack-style
 * thread reply pane, keeping `@mention` autocomplete, mention pills, paste
 * auto-resolution, and Desktop `Enter`-to-send behavior identical in both places.
 */
@Composable
internal fun ChatMessageComposer(
    viewModel: ChatMessageListViewModel,
    activeUserPublicKey: HexKey,
    textFieldState: TextFieldState,
    directMessageRecipient: Participant?,
    placeholderText: String,
    onSend: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(BottomAppBarDefaults.containerColor)
            .navigationBarsPadding(),
    ) {
        if (directMessageRecipient != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .padding(
                        horizontal = MaterialTheme.spacing.containerPadding,
                        vertical = MaterialTheme.spacing.space75,
                    ),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = Decorative,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )

                Text(
                    modifier = Modifier.weight(1f),
                    text = stringResource(
                        Res.string.private_to,
                        viewModel.nameFor(directMessageRecipient.participantPublicKey),
                    ),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.labelMedium,
                )

                IconButton(
                    onClick = { viewModel.cancelDirectMessage() }
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Send to the whole group instead",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        val activeMention = if (directMessageRecipient == null && textFieldState.selection.collapsed) {
            ChatMentions.activeMentionQuery(
                text = textFieldState.text,
                cursor = textFieldState.selection.start,
            )
        } else {
            null
        }
        var dismissedMentionStart by remember { mutableStateOf<Int?>(null) }
        if (activeMention == null || activeMention.startIndex != dismissedMentionStart) {
            dismissedMentionStart = null
        }
        val mentionCandidates = if (activeMention != null && dismissedMentionStart == null) {
            ChatMentions.filterCandidates(
                participants = viewModel.participants,
                activeUserPublicKey = activeUserPublicKey,
                query = activeMention.query,
            )
        } else {
            emptyList()
        }
        var highlightedMentionIndex by remember(activeMention?.startIndex, activeMention?.query) {
            mutableIntStateOf(0)
        }
        if (highlightedMentionIndex >= mentionCandidates.size && mentionCandidates.isNotEmpty()) {
            highlightedMentionIndex = 0
        }

        if (activeMention != null && mentionCandidates.isNotEmpty()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.spacing.space100),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 2.dp,
            ) {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 220.dp)
                ) {
                    itemsIndexed(
                        items = mentionCandidates,
                        key = { _, candidate -> candidate.participant.participantPublicKey },
                    ) { index, candidate ->
                        val isHighlighted = index == highlightedMentionIndex
                        val pubkey = candidate.participant.participantPublicKey
                        val displayName = viewModel.nameFor(pubkey)
                        Surface(
                            onClick = {
                                insertMentionIntoComposer(
                                    textFieldState = textFieldState,
                                    query = activeMention,
                                    pubkeyHex = pubkey,
                                )
                            },
                            color = if (isHighlighted) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                        ) {
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = Color.Transparent,
                                ),
                                leadingContent = {
                                    ProfileAvatar(
                                        size = 32.dp,
                                        publicKey = pubkey,
                                        profile = candidate.profile,
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                                supportingContent = candidate.profile?.nip05?.takeIf { it.isNotBlank() }?.let { nip05 ->
                                    {
                                        Text(
                                            text = nip05,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                },
                            )
                        }
                        if (index < mentionCandidates.lastIndex) {
                            HorizontalDivider()
                        }
                    }
                }
            }
        }

        val registeredMentions = if (directMessageRecipient == null) {
            ChatMentions.extractMentionedPubKeys(textFieldState.text)
        } else {
            emptyList()
        }
        if (registeredMentions.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = MaterialTheme.spacing.space125,
                        vertical = MaterialTheme.spacing.space50,
                    ),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
            ) {
                items(
                    items = registeredMentions,
                    key = { it },
                ) { pubkey ->
                    val name = viewModel.nameFor(pubkey)
                    val accent = ProfileColor.fromPublicKey(pubkey)
                    InputChip(
                        selected = true,
                        onClick = {
                            removeMentionFromComposer(
                                textFieldState = textFieldState,
                                pubkeyHex = pubkey,
                            )
                        },
                        label = {
                            Text(
                                text = "@$name",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(Res.string.remove_mention, name),
                                modifier = Modifier.size(InputChipDefaults.IconSize),
                            )
                        },
                        colors = InputChipDefaults.inputChipColors(
                            selectedContainerColor = accent.copy(alpha = 0.14f),
                            selectedLabelColor = accent,
                            selectedTrailingIconColor = accent,
                        ),
                        border = InputChipDefaults.inputChipBorder(
                            enabled = true,
                            selected = true,
                            selectedBorderColor = accent.copy(alpha = 0.35f),
                        ),
                    )
                }
            }
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            val isDesktop = remember { getPlatform().isDesktop }
            OutlinedTextField(
                modifier = Modifier
                    .fillMaxWidth()
                    .onPreviewKeyEvent { keyEvent ->
                        if (activeMention != null && mentionCandidates.isNotEmpty()) {
                            val handledByMentionPicker = handleMentionPickerKeyEvent(
                                keyEvent = keyEvent,
                                candidateCount = mentionCandidates.size,
                                highlightedIndex = highlightedMentionIndex,
                                onHighlightChange = { highlightedMentionIndex = it },
                                onSelect = { index ->
                                    val picked = mentionCandidates[index]
                                    insertMentionIntoComposer(
                                        textFieldState = textFieldState,
                                        query = activeMention,
                                        pubkeyHex = picked.participant.participantPublicKey,
                                    )
                                },
                                onDismiss = {
                                    dismissedMentionStart = activeMention.startIndex
                                },
                            )
                            if (handledByMentionPicker) return@onPreviewKeyEvent true
                        }
                        if (isDesktop) {
                            handleDesktopComposerKeyEvent(
                                event = keyEvent,
                                textFieldState = textFieldState,
                                onSend = onSend,
                            )
                        } else {
                            false
                        }
                    },
                state = textFieldState,
                inputTransformation = if (directMessageRecipient == null) {
                    mentionAutoResolveInputTransformation(
                        participantsProvider = { viewModel.participants },
                        activeUserPublicKey = activeUserPublicKey,
                    )
                } else {
                    null
                },
                outputTransformation = OutputTransformation {
                    val spans = ChatMentions.findMentionSpans(originalText)
                    var delta = 0
                    for (span in spans) {
                        val display = "@${viewModel.nameFor(span.pubkeyHex)}"
                        val start = span.startIndex + delta
                        val end = span.endIndexExclusive + delta
                        replace(start, end, display)
                        addStyle(
                            mentionSpanStyle(span.pubkeyHex),
                            start,
                            start + display.length,
                        )
                        delta += display.length - (span.endIndexExclusive - span.startIndex)
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                    focusedContainerColor = if (directMessageRecipient != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                    } else {
                        Color.Transparent
                    },
                    unfocusedContainerColor = if (directMessageRecipient != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                    } else {
                        Color.Transparent
                    },
                ),
                placeholder = {
                    Text(text = placeholderText)
                },
                trailingIcon = {
                    if (textFieldState.text.isEmpty()) {
                        IconButton(onClick = {}) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = "Voice",
                            )
                        }
                    } else {
                        IconButton(onClick = onSend) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                            )
                        }
                    }
                },
            )
        }
    }
}

@ConformancePreviews
@Composable
private fun ChatRoomMessagingScreenPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            ChatRoomMessagingScreen(
                activeUserPublicKey = "",
                chatRoomId = "publicKey",
                relayHint = null,
                initialChatRoomMessagingUIState = ChatRoomMessagingUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "",
                            userPublicKey = "",
                            subject = "Message title",
                            description = "See something. Say somethin",
                            initialGiftWrapPayloadId = "sdfaer",
                            mlsGroupState = null
                        ),
                    )
                ),
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
                dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
                onNavigateToRouteAndPopUpInclusive = {},
                onNavigateToRoute = {},
                onNavigateBack = {},
            )
        }
    }
}

/**
 * Desktop composer keyboard behavior:
 * - Enter (or NumPad Enter) without modifiers sends the message (or is swallowed if blank).
 * - Shift+Enter inserts a newline at the current cursor/selection.
 */
internal fun handleDesktopComposerKeyEvent(
    event: KeyEvent,
    textFieldState: TextFieldState,
    onSend: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (event.key != Key.Enter && event.key != Key.NumPadEnter) return false
    if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

    return if (event.isShiftPressed) {
        textFieldState.edit {
            val start = selection.min
            val end = selection.max
            replace(start, end, "\n")
            selection = TextRange(start + 1)
        }
        true
    } else {
        if (textFieldState.text.isNotBlank()) {
            onSend()
        }
        true
    }
}

/**
 * Replaces the active `@query` span in [textFieldState] with a canonical NIP-27
 * `nostr:npub1… ` mention token and advances the caret right after the trailing space.
 */
internal fun insertMentionIntoComposer(
    textFieldState: TextFieldState,
    query: ChatMentions.MentionQuery,
    pubkeyHex: HexKey,
) {
    val insertion = "${ChatMentions.formatMentionToken(pubkeyHex)} "
    textFieldState.edit {
        replace(query.startIndex, query.endIndexExclusive, insertion)
        selection = TextRange(query.startIndex + insertion.length)
    }
}

/**
 * Removes every registered NIP-27 mention token matching [pubkeyHex] from [textFieldState],
 * tidying one adjacent horizontal space so removing a mention pill leaves clean text.
 */
internal fun removeMentionFromComposer(
    textFieldState: TextFieldState,
    pubkeyHex: HexKey,
) {
    val spans = ChatMentions.findMentionSpans(textFieldState.text)
        .filter { it.pubkeyHex.equals(pubkeyHex, ignoreCase = true) }
    if (spans.isEmpty()) return
    textFieldState.edit {
        for (span in spans.asReversed()) {
            var deleteStart = span.startIndex
            var deleteEnd = span.endIndexExclusive
            if (deleteEnd < length && charAt(deleteEnd) == ' ') {
                deleteEnd += 1
            } else if (deleteStart > 0 && charAt(deleteStart - 1) == ' ') {
                deleteStart -= 1
            }
            replace(deleteStart, deleteEnd, "")
        }
        selection = TextRange(
            selection.start.coerceIn(0, length),
            selection.end.coerceIn(0, length),
        )
    }
}

/**
 * Composer [InputTransformation] that auto-resolves unambiguous plain `@handle` mentions
 * into canonical NIP-27 `nostr:npub1…` tokens when pasting text or finishing a handle
 * with whitespace/punctuation, while leaving mid-word typing, code blocks, inline code,
 * standalone JSON, and ambiguous names untouched.
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun mentionAutoResolveInputTransformation(
    participantsProvider: () -> List<LocalParticipant>,
    activeUserPublicKey: HexKey,
): InputTransformation = InputTransformation {
    if (changes.changeCount == 0) return@InputTransformation
    var isMultiCharInsert = false
    var insertedBoundary = false
    for (index in 0 until changes.changeCount) {
        val inserted = changes.getRange(index)
        if (inserted.length > 1) {
            isMultiCharInsert = true
        } else if (inserted.length == 1 && inserted.start < length) {
            val ch = charAt(inserted.start)
            if (ch.isWhitespace() || ch in ChatMentions.TRAILING_HANDLE_PUNCTUATION) {
                insertedBoundary = true
            }
        }
    }
    if (!isMultiCharInsert && !insertedBoundary) return@InputTransformation

    val spans = ChatMentions.findResolvableHandleMentions(
        text = asCharSequence(),
        participants = participantsProvider(),
        activeUserPublicKey = activeUserPublicKey,
        requireTrailingBoundary = !isMultiCharInsert,
    )
    if (spans.isEmpty()) return@InputTransformation

    for (span in spans.asReversed()) {
        replace(span.startIndex, span.endIndexExclusive, ChatMentions.formatMentionToken(span.pubkeyHex))
    }
}

/**
 * Keyboard navigation for the composer `@` mention picker (`Up`/`Down` to highlight,
 * `Tab` or unmodified `Enter` to insert, `Escape` to dismiss).
 */
internal fun handleMentionPickerKeyEvent(
    keyEvent: KeyEvent,
    candidateCount: Int,
    highlightedIndex: Int,
    onHighlightChange: (Int) -> Unit,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
): Boolean {
    if (candidateCount <= 0) return false
    val key = keyEvent.key
    val isNavKey = key == Key.DirectionDown ||
        key == Key.DirectionUp ||
        key == Key.Tab ||
        key == Key.Escape ||
        ((key == Key.Enter || key == Key.NumPadEnter) &&
            !keyEvent.isCtrlPressed &&
            !keyEvent.isShiftPressed &&
            !keyEvent.isAltPressed &&
            !keyEvent.isMetaPressed)
    if (!isNavKey) return false
    if (keyEvent.type != KeyEventType.KeyDown) return true

    val current = highlightedIndex.coerceIn(0, candidateCount - 1)
    when (key) {
        Key.DirectionDown -> onHighlightChange((current + 1) % candidateCount)
        Key.DirectionUp -> onHighlightChange((current - 1 + candidateCount) % candidateCount)
        Key.Tab, Key.Enter, Key.NumPadEnter -> onSelect(current)
        Key.Escape -> onDismiss()
        else -> return false
    }
    return true
}

/** Returns an action that clears composer focus and hides the software keyboard. */
@Composable
internal fun rememberDismissKeyboard(): () -> Unit {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    return remember(focusManager, keyboardController) {
        {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }
}

/** Collapses the software keyboard when the user actively drags the transcript vertically. */
internal fun dismissKeyboardOnDragConnection(dismissKeyboard: () -> Unit): NestedScrollConnection =
    object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y != 0f) {
                dismissKeyboard()
            }
            return Offset.Zero
        }
    }

/** Dismisses the keyboard on tapping blank/non-interactive transcript space or dragging. */
internal fun Modifier.dismissKeyboardOnTapAndDrag(
    dismissKeyboard: () -> Unit,
    nestedScrollConnection: NestedScrollConnection,
): Modifier =
    this
        .pointerInput(dismissKeyboard) {
            detectTapGestures(onTap = { dismissKeyboard() })
        }
        .nestedScroll(nestedScrollConnection)

