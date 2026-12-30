package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.composable.widgets.rendering.RenderChatRoomTitleText
import androidx.compose.runtime.remember
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.SentimentSatisfied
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import mobi.giza.compose.ui.composable.notifications.MarkReadWhileVisible
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import mobi.giza.compose.ui.composable.widgets.chat.LinkPreviewComposerSection
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.nostr.ChatReplies
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.ui.composable.widgets.chat.ChatThreadPane
import mobi.giza.compose.ui.composable.widgets.chat.ThreadDrafts
import mobi.giza.compose.ui.composable.widgets.chat.ChatThreadScreen
import mobi.giza.compose.ui.theme.NavigationMotion
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.lazy.LazyListState
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import mobi.giza.compose.ui.composable.widgets.chat.mentionSpanStyle
import mobi.giza.compose.ui.emoji.EmojiCatalog
import mobi.giza.compose.ui.emoji.EmojiFontFamily
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.KeepOffScreenCaptures
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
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
import mobi.giza.compose.ui.composable.widgets.chat.EmojiPickerSheet
import mobi.giza.compose.ui.composable.widgets.chat.PendingApprovalStrip
import mobi.giza.compose.ui.composable.widgets.chat.ReactionDetailsSheet
import androidx.compose.runtime.mutableLongStateOf
import kotlin.time.Clock
import kotlinx.coroutines.delay
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.voice_message_preview
import org.jetbrains.compose.resources.stringResource
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import io.github.vinceglb.filekit.mimeType
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.readBytes
import io.github.vinceglb.filekit.size
import mobi.giza.compose.nostr.media.AttachmentSender
import mobi.giza.compose.nostr.media.MediaLifetimes
import mobi.giza.compose.nostr.media.OutgoingFile
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.ui.platform.rememberMicrophonePermission
import mobi.giza.compose.ui.platform.audio.rememberPlatformAudio
import mobi.giza.compose.ui.audio.VoiceRecorder
import mobi.giza.compose.ui.audio.VoicePlayback
import mobi.giza.compose.ui.composable.widgets.chat.VoiceMiniPlayer
import mobi.giza.compose.ui.composable.widgets.chat.DiscardVoiceDialog
import mobi.giza.compose.ui.composable.widgets.chat.VoiceComposer
import mobi.giza.compose.ui.composable.widgets.chat.VoiceDisclosureDialog
import mobi.giza.compose.ui.composable.widgets.chat.VoiceHint
import mobi.giza.compose.ui.composable.widgets.chat.VoiceLockChip
import mobi.giza.compose.ui.composable.widgets.chat.VoiceMicButton
import mobi.giza.compose.ui.composable.widgets.chat.VoiceRecordingBar
import mobi.giza.compose.ui.composable.widgets.chat.microphoneNotAllowedMessage
import mobi.giza.compose.ui.composable.widgets.chat.rememberVoiceComposer
import mobi.giza.compose.resources.attach_file
import mobi.giza.compose.resources.before_you_send_a_file
import mobi.giza.compose.resources.choose_a_file
import mobi.giza.compose.resources.could_not_send_file
import mobi.giza.compose.resources.peer_to_peer_files_ip
import mobi.giza.compose.resources.peer_to_peer_files_offline
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.launch
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.cancel_reply
import mobi.giza.compose.resources.could_not_update_reaction
import mobi.giza.compose.resources.creating_new_chat
import mobi.giza.compose.resources.direct_message_detail
import mobi.giza.compose.resources.direct_message_functionality_will_be_here
import mobi.giza.compose.resources.insert_emoji
import mobi.giza.compose.resources.replying_to
import mobi.giza.compose.resources.say_what_now
import mobi.giza.compose.resources.search_messages
import mobi.giza.compose.resources.chat_details
import mobi.giza.compose.resources.thread_not_found
import mobi.giza.compose.resources.private_message_to
import mobi.giza.compose.resources.private_to
import mobi.giza.compose.resources.promotion_accepted
import mobi.giza.compose.resources.remove_mention
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.ThreadLayout
import mobi.giza.compose.ui.theme.breakpoint
import mobi.giza.compose.ui.theme.threadLayoutFor
import androidx.compose.runtime.saveable.rememberSaveable
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.ConformancePreviews

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChatRoomMessagingScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    /**
     * A thread to open once the room's messages are in, from a route that names one
     * (docs/thread-screen.md, D5). Back from it shows the room, and the next back leaves.
     */
    initialThreadRootEventId: String? = null,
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
    /** Files in chat (docs/p2p-media-webtorrent.md, Phase 8); none in a preview. */
    transfers: mobi.giza.compose.nostr.media.AttachmentTransfers? = remember {
        GizaRuntime.current()?.media
    },
    /** Voice calls (docs/p2p-voice-calls.md, Phase 5); none in a preview. */
    calls: mobi.giza.compose.calls.Calls? = remember { GizaRuntime.current()?.calls },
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

    // The open thread, kept across a process death (docs/thread-screen.md, Phase 1). The view
    // model is the truth while it lives and survives a rotation by itself; this is only what
    // the next one starts from.
    var savedThreadRoot by rememberSaveable { mutableStateOf<String?>(null) }
    // Whether the route's thread has been opened: once, so that a back followed by a rotation
    // does not open it again.
    var initialThreadOpened by rememberSaveable { mutableStateOf(initialThreadRootEventId == null) }
    // Where the reader was in the transcript, and what they had half written in each thread.
    // Above the thread switch below: a thread on its own screen takes the transcript out of
    // composition, and a resize moves a thread between its screen and its pane.
    val transcriptListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val threadDrafts = rememberSaveable(saver = ThreadDrafts.Saver) { ThreadDrafts() }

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

                val chatMessageListViewModel: mobi.giza.compose.ui.view.model.ChatMessageListViewModel = viewModel(
                    factory = mobi.giza.compose.ui.view.model.ChatMessageListViewModel.factory(
                        localChatRoom = chatRoomDetailUIState.localChatRoom,
                        nostrRepository = nostrRepository,
                        chatRepository = chatRepository,
                        frostSigningRepository = frostSigningRepository,
                        dkgRepository = dkgRepository,
                        transfers = transfers,
                    )
                )

                LaunchedEffect(chatMessageListViewModel) {
                    chatMessageListViewModel.initiate()
                }

                // Voice messages (docs/voice-messages.md, D6): the saved speed, and when one ends,
                // the next unplayed one someone sent plays. Leaving the chat stops what it played.
                LaunchedEffect(chatMessageListViewModel) { chatMessageListViewModel.loadVoiceSpeed() }
                LaunchedEffect(chatMessageListViewModel.voiceSpeed) { VoicePlayback.player?.speed = chatMessageListViewModel.voiceSpeed }
                val voiceScope = rememberCoroutineScope()
                DisposableEffect(chatMessageListViewModel) {
                    val player = VoicePlayback.player
                    val playNext: (String) -> Unit = { finishedKey ->
                        voiceScope.launch {
                            val next = chatMessageListViewModel.nextVoiceAfter(finishedKey) ?: return@launch
                            player?.speed = chatMessageListViewModel.voiceSpeed
                            player?.play(VoicePlayback.keyOf(next)) { chatMessageListViewModel.readAttachment(next) }
                        }
                    }
                    player?.onFinished = playNext
                    onDispose {
                        // In a wide window the next chat may already have taken the player over:
                        // only what this chat set up, and only what this chat played, is undone.
                        if (player?.onFinished === playNext) player.onFinished = null
                        val playing = player?.state?.value?.key
                        val ours = chatMessageListViewModel.attachmentsByEventId.values.any { files ->
                            files.any { VoicePlayback.keyOf(it) == playing }
                        }
                        if (ours) player?.stop()
                    }
                }

                LaunchedEffect(chatMessageListViewModel) {
                    savedThreadRoot?.let(chatMessageListViewModel::openThread)
                    snapshotFlow { chatMessageListViewModel.activeThreadRootEventId }
                        .collect { savedThreadRoot = it }
                }

                val localNetworkPermission = rememberLocalNetworkPermission()
                var requestedLocalNetworkForIncoming by remember { mutableStateOf(false) }
                val hasActiveIncomingAttachment = chatMessageListViewModel.canSendFiles &&
                    chatMessageListViewModel.attachmentsByEventId.values.any { files ->
                        files.any { it.state == ChatAttachment.State.PENDING || it.state == ChatAttachment.State.FETCHING }
                    }
                LaunchedEffect(hasActiveIncomingAttachment, localNetworkPermission.granted) {
                    if (hasActiveIncomingAttachment && !localNetworkPermission.granted && !requestedLocalNetworkForIncoming) {
                        requestedLocalNetworkForIncoming = true
                        localNetworkPermission.request()
                    }
                }

                val loadedState = chatMessageListViewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded
                val loadedMessages = loadedState?.chatMessageList
                val activeThread = remember(
                    loadedState,
                    chatMessageListViewModel.activeThreadRootEventId,
                    chatMessageListViewModel.threadLookup,
                ) {
                    if (loadedState == null || chatMessageListViewModel.activeThreadRootEventId == null) {
                        null
                    } else {
                        chatMessageListViewModel.resolveActiveThread(loadedState.partitioned)
                    }
                }

                // Back closes an open thread before it leaves the room (docs/thread-screen.md,
                // Phase 3): the system's back and its predictive gesture, the iOS edge swipe, and
                // Esc on the desktop, which Compose turns into a back event. Composed inside the
                // room's destination, so it is asked before the NavHost pops; in the home screen's
                // pane, before the window closes. A thread beside the transcript closes too (D6).
                val threadBackState = rememberNavigationEventState(NavigationEventInfo.None)
                NavigationBackHandler(
                    state = threadBackState,
                    isBackEnabled = activeThread != null,
                    onBackCompleted = {
                        dismissKeyboard()
                        chatMessageListViewModel.closeThread()
                    },
                )

                // The route's thread, opened when the messages first arrive. One whose root is not
                // here -- pruned, or not synced yet -- leaves the room showing and says so.
                val threadNotFound = stringResource(Res.string.thread_not_found)
                val threadNotice = rememberNotifier(rememberCoroutineScope())
                // A thread is read on its own (docs/android-performance.md, Phase 2.2), so a root
                // older than the channel's window is found by its thread's query; the room says it is
                // not there only once that query has answered without it.
                val threadLookup = chatMessageListViewModel.threadLookup
                LaunchedEffect(loadedState != null, threadLookup) {
                    val loaded = loadedState ?: return@LaunchedEffect
                    val root = initialThreadRootEventId
                    if (initialThreadOpened || root == null) return@LaunchedEffect
                    if (chatMessageListViewModel.activeThreadRootEventId == null) chatMessageListViewModel.openThread(root)
                    val answered = threadLookup?.rootId == ChatThreads.normalizeEventIdOrNull(root)
                    if (chatMessageListViewModel.resolveActiveThread(loaded.partitioned) != null) {
                        initialThreadOpened = true
                    } else if (answered) {
                        initialThreadOpened = true
                        chatMessageListViewModel.closeThread()
                        threadNotice(threadNotFound)
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    // From the window, not this room's width (docs/thread-screen.md, D4). In the
                    // home screen's pane the callback is null, and the list beside it is the way back.
                    val showSideBySideThread = threadLayoutFor(
                        breakpoint = MaterialTheme.breakpoint,
                        isDetailPane = onNavigateBack == null,
                    ) == ThreadLayout.Beside

                    // Notes to self stay out of screenshots and the app switcher where the platform
                    // allows (docs/notes-to-self.md, D9).
                    if (chatRoomDetailUIState.localChatRoom.isNotesToSelf) KeepOffScreenCaptures()

                    // Above the switch below, so both the room and its thread can show them.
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
                            VoiceMiniPlayer(Modifier.fillMaxWidth())
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .dismissKeyboardOnTap(dismissKeyboard),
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
                                        },
                                        listState = transcriptListState,
                                    )
                                }
                            }

                            val roomState = chatMessageListViewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded
                            // The channel's prompts and the threads' (docs/android-performance.md, 2.2).
                            val roomMessages = roomState?.roomApprovalLines.orEmpty()
                            val roomApprovalDecisions = roomState?.approvalDecisions.orEmpty()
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
                                linkPreviews = chatMessageListViewModel.linkPreviewComposer,
                                directMessageRecipient = directMessageRecipient,
                                replyingToMessage = chatMessageListViewModel.replyingToMessage,
                                onCancelReply = chatMessageListViewModel::cancelReply,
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

                    // A thread on its own screen where the window is too narrow for it to sit
                    // beside the transcript (docs/thread-screen.md, D1). Keyed by its root, so a
                    // new reply updates it in place, and moving like a pushed route.
                    val fullScreenThread = activeThread.takeIf { !showSideBySideThread }
                    AnimatedContent(
                        targetState = fullScreenThread,
                        contentKey = { thread -> thread?.root?.chatMessage?.id },
                        transitionSpec = NavigationMotion.level { _, target -> target != null },
                        label = "thread",
                    ) { thread ->
                    if (thread != null) {
                        ChatThreadScreen(
                            viewModel = chatMessageListViewModel,
                            activeUserPublicKey = activeUserPublicKey,
                            thread = thread,
                            drafts = threadDrafts,
                            onNavigateBack = chatMessageListViewModel::closeThread,
                        )
                    } else {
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
                                        // Every conversation with people in it can be called --
                                        // one to one or a group -- by the same rules that let an
                                        // offer ring there (docs/p2p-group-calls.md, Phase 5).
                                        val room = chatRoomDetailUIState.localChatRoom
                                        if (calls != null) {
                                            mobi.giza.compose.ui.composable.calls.CallButton(calls, room)
                                        }
                                        IconButton(
                                            onClick = {
                                                if (chatMessageListViewModel.isSearchOpen) {
                                                    chatMessageListViewModel.closeSearch()
                                                } else {
                                                    chatMessageListViewModel.openSearch()
                                                }
                                            }
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Search,
                                                contentDescription = stringResource(Res.string.search_messages),
                                            )
                                        }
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
                                                contentDescription = stringResource(Res.string.chat_details)
                                            )
                                        }
                                    }
                                )
                            }
                        ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .padding(innerPadding)
                                .consumeWindowInsets(innerPadding)
                                .fillMaxSize()
                        ) {
                            if (activeThread != null && showSideBySideThread) {
                                Row(modifier = Modifier.fillMaxSize()) {
                                    renderMainChannel(Modifier.weight(1f).fillMaxHeight())
                                    VerticalDivider()
                                    ChatThreadPane(
                                        viewModel = chatMessageListViewModel,
                                        activeUserPublicKey = activeUserPublicKey,
                                        thread = activeThread,
                                        drafts = threadDrafts,
                                        onClose = chatMessageListViewModel::closeThread,
                                        modifier = Modifier
                                            .weight(0.75f)
                                            .widthIn(min = 320.dp, max = 460.dp)
                                            .fillMaxHeight(),
                                    )
                                }
                            } else {
                                renderMainChannel(Modifier.readableContent().fillMaxSize())
                            }
                            // A group's call going on without this person, to join (docs/p2p-group-calls.md, Phase 7).
                            if (calls != null) {
                                mobi.giza.compose.ui.composable.calls.CallInProgressBanner(
                                    calls,
                                    chatRoomDetailUIState.localChatRoom,
                                    Modifier.align(Alignment.TopCenter),
                                )
                            }
                        }
                        }
                    }
                    }

                    val reactionErrorNotice = stringResource(Res.string.could_not_update_reaction)
                    val reactionNotify = rememberNotifier(rememberCoroutineScope())

                    chatMessageListViewModel.reactionDetailsTarget?.let { (targetMessage, initialEmoji) ->
                        val entries = chatMessageListViewModel.reactionsFor(targetMessage)
                        val participantsByKey = remember(chatMessageListViewModel.participants) {
                            chatMessageListViewModel.participants.associateBy {
                                it.participant.participantPublicKey.lowercase()
                            }
                        }
                        ReactionDetailsSheet(
                            entries = entries,
                            viewerPublicKey = activeUserPublicKey,
                            canReact = chatMessageListViewModel.canReactTo(targetMessage),
                            nameFor = chatMessageListViewModel::nameFor,
                            profileFor = { pubkey -> participantsByKey[pubkey.lowercase()]?.profile },
                            onToggleReaction = { emoji ->
                                chatMessageListViewModel.toggleReaction(
                                    message = targetMessage,
                                    emoji = emoji,
                                    onError = { reactionNotify(reactionErrorNotice) },
                                )
                            },
                            onDismiss = chatMessageListViewModel::closeReactionDetails,
                            initialEmoji = initialEmoji,
                        )
                    }

                    chatMessageListViewModel.emojiPickerTargetMessage?.let { targetMessage ->
                        EmojiPickerSheet(
                            recentEmojis = chatMessageListViewModel.recentEmojis,
                            onEmojiPicked = { emoji ->
                                chatMessageListViewModel.toggleReaction(
                                    message = targetMessage,
                                    emoji = emoji,
                                    onError = { reactionNotify(reactionErrorNotice) },
                                )
                            },
                            onDismiss = chatMessageListViewModel::closeReactionEmojiPicker,
                        )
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
    replyingToMessage: LocalChatMessage? = null,
    onCancelReply: () -> Unit = {},
    inputTestTag: String = UiTestTags.CHAT_COMPOSER_INPUT,
    sendTestTag: String = UiTestTags.CHAT_SEND_BUTTON,
    emojiTestTag: String = UiTestTags.CHAT_EMOJI_BUTTON,
    linkPreviews: mobi.giza.compose.ui.view.state.LinkPreviewComposer? = null,
    /** The thread this composer writes in, for a file sent from it; null in the room's own. */
    threadRootEventId: HexKey? = null,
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

        if (directMessageRecipient == null && replyingToMessage != null) {
            val replyAuthor = replyingToMessage.profile?.humanReadableNameOrPubkey()
                ?: viewModel.nameFor(replyingToMessage.chatMessage.senderPublicKey)
            val replyVoice = replyingToMessage.takeIf { it.chatMessage.content.isBlank() }?.let(viewModel::voiceNoteOf)
            val replySnippet = if (replyVoice != null) {
                stringResource(Res.string.voice_message_preview, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.clock(replyVoice.durationSeconds))
            } else {
                ChatReplies.formatQuotePreview(
                    content = replyingToMessage.chatMessage.content,
                    resolveName = viewModel::nameFor,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(
                        horizontal = MaterialTheme.spacing.containerPadding,
                        vertical = MaterialTheme.spacing.space75,
                    ),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Reply,
                    contentDescription = Decorative,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(Res.string.replying_to, replyAuthor),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = replySnippet,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onCancelReply) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(Res.string.cancel_reply),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // The preview of the first link in the draft (docs/link-previews.md, D9): under the
        // reply banner, above the field.
        if (linkPreviews != null) {
            LaunchedEffect(textFieldState, linkPreviews) {
                snapshotFlow { textFieldState.text.toString() }.collect { linkPreviews.onTextChanged(it) }
            }
            val draft by linkPreviews.draft.collectAsState()
            LinkPreviewComposerSection(
                draft = draft,
                noticeDue = viewModel.linkPreviewNoticeDue,
                onDismiss = linkPreviews::dismiss,
                onAnswerNotice = viewModel::answerLinkPreviewNotice,
            )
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

        val activeShortcode = if ((activeMention == null || mentionCandidates.isEmpty()) && textFieldState.selection.collapsed) {
            EmojiCatalog.activeShortcodeQuery(
                text = textFieldState.text,
                cursor = textFieldState.selection.start,
            )
        } else {
            null
        }
        var dismissedShortcodeStart by remember { mutableStateOf<Int?>(null) }
        if (activeShortcode == null || activeShortcode.startIndex != dismissedShortcodeStart) {
            dismissedShortcodeStart = null
        }
        val shortcodeCandidates = if (activeShortcode != null && dismissedShortcodeStart == null) {
            EmojiCatalog.searchShortcodes(query = activeShortcode.query, limit = 8)
        } else {
            emptyList()
        }
        var highlightedShortcodeIndex by remember(activeShortcode?.startIndex, activeShortcode?.query) {
            mutableIntStateOf(0)
        }
        if (highlightedShortcodeIndex >= shortcodeCandidates.size && shortcodeCandidates.isNotEmpty()) {
            highlightedShortcodeIndex = 0
        }

        if (activeShortcode != null && shortcodeCandidates.isNotEmpty()) {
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
                        items = shortcodeCandidates,
                        key = { _, candidate -> candidate.emoji },
                    ) { index, candidate ->
                        val isHighlighted = index == highlightedShortcodeIndex
                        Surface(
                            onClick = {
                                insertEmojiShortcodeIntoComposer(
                                    textFieldState = textFieldState,
                                    query = activeShortcode,
                                    emoji = candidate.emoji,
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
                                    Text(
                                        text = candidate.emoji,
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = EmojiFontFamily,
                                        ),
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = ":${candidate.name.replace(' ', '_')}:",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                            )
                        }
                        if (index < shortcodeCandidates.lastIndex) {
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
            var showComposerEmojiPicker by remember { mutableStateOf(false) }
            var showFileDisclosure by remember { mutableStateOf(false) }
            val fileScope = rememberCoroutineScope()
            val notifyFile = rememberNotifier(fileScope)
            val localNetworkPermission = rememberLocalNetworkPermission()
            // A voice message (docs/voice-messages.md, D4): recorded here, sent as a file is.
            val microphone = rememberMicrophonePermission()
            val microphoneDenied = microphoneNotAllowedMessage()
            var showVoiceDisclosure by remember { mutableStateOf(false) }
            // Per chat: the disclosure is about this chat's peers (D7).
            var voiceDisclosureSeen by remember(viewModel) { mutableStateOf(false) }
            // What the press that opened the disclosure would have done, run once it is answered.
            var afterVoiceDisclosure by remember { mutableStateOf<(() -> Unit)?>(null) }
            var showDiscardVoice by remember { mutableStateOf(false) }
            var composerWidth by remember { mutableStateOf(0) }
            val voice: VoiceComposer? = if (viewModel.canSendFiles) {
                rememberVoiceComposer(
                    audio = rememberPlatformAudio(),
                    send = { recorded, done ->
                        if (!localNetworkPermission.granted) localNetworkPermission.request()
                        viewModel.sendVoice(recorded, threadRootEventId, done)
                    },
                    isBusy = { viewModel.isSendingFile },
                    notify = notifyFile,
                )
            } else {
                null
            }
            // The first time in a chat, what peer to peer costs; then the microphone's permission.
            val askForMicrophone: (() -> Unit) -> Unit = { then ->
                microphone.request { granted -> if (granted) then() else notifyFile(microphoneDenied) }
            }
            val voiceGate: (() -> Unit) -> Unit = { then ->
                if (!viewModel.hasSentAFileHere && !voiceDisclosureSeen) {
                    afterVoiceDisclosure = then
                    showVoiceDisclosure = true
                } else {
                    askForMicrophone(then)
                }
            }
            val voiceBackState = rememberNavigationEventState(NavigationEventInfo.None)
            NavigationBackHandler(
                state = voiceBackState,
                isBackEnabled = voice?.state == VoiceRecorder.State.Locked || voice?.state == VoiceRecorder.State.Draft,
                onBackCompleted = {
                    if (voice != null && voice.elapsedMillis >= VoiceComposer.CONFIRM_DISCARD_MILLIS) {
                        showDiscardVoice = true
                    } else {
                        voice?.dispatch(VoiceRecorder.Event.Delete)
                    }
                },
            )
            val filePicker = rememberFilePickerLauncher { picked ->
                if (picked == null) return@rememberFilePickerLauncher
                fileScope.launch {
                    val failure = runCatching {
                        // Checked before reading: nothing larger is sent (D10), and reading it would hold it all in memory.
                        if (!MediaLifetimes.fetchesAutomatically(picked.size())) {
                            throw AttachmentSender.CannotSend("the file is empty, or larger than ${MediaLifetimes.AUTO_FETCH_MAX_BYTES / (1024 * 1024)} MB")
                        }
                        OutgoingFile(
                            bytes = picked.readBytes(),
                            filename = picked.name,
                            mediaType = picked.mimeType()?.let { "${it.primaryType}/${it.subtype}" } ?: "application/octet-stream",
                        )
                    }
                    failure.onSuccess { file ->
                        if (!localNetworkPermission.granted) localNetworkPermission.request()
                        viewModel.sendFile(file, textFieldState, threadRootEventId) { reason ->
                            if (reason != null) fileScope.launch { notifyFile(getString(Res.string.could_not_send_file, reason)) }
                        }
                    }.onFailure { error ->
                        notifyFile(getString(Res.string.could_not_send_file, error.message ?: error::class.simpleName.orEmpty()))
                    }
                }
            }
            val pickFile = { filePicker.launch() }
            Box(modifier = Modifier.fillMaxWidth().onSizeChanged { composerWidth = it.width }) {
            OutlinedTextField(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(inputTestTag)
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
                        if (activeShortcode != null && shortcodeCandidates.isNotEmpty()) {
                            val handledByShortcodePicker = handleMentionPickerKeyEvent(
                                keyEvent = keyEvent,
                                candidateCount = shortcodeCandidates.size,
                                highlightedIndex = highlightedShortcodeIndex,
                                onHighlightChange = { highlightedShortcodeIndex = it },
                                onSelect = { index ->
                                    val picked = shortcodeCandidates[index]
                                    insertEmojiShortcodeIntoComposer(
                                        textFieldState = textFieldState,
                                        query = activeShortcode,
                                        emoji = picked.emoji,
                                    )
                                },
                                onDismiss = {
                                    dismissedShortcodeStart = activeShortcode.startIndex
                                },
                            )
                            if (handledByShortcodePicker) return@onPreviewKeyEvent true
                        }
                        if (isDesktop) {
                            handleDesktopComposerKeyEvent(
                                event = keyEvent,
                                textFieldState = textFieldState,
                                onSend = onSend,
                                onCancelComposerMode = {
                                    when {
                                        directMessageRecipient == null && replyingToMessage != null -> {
                                            onCancelReply()
                                            true
                                        }
                                        directMessageRecipient != null -> {
                                            viewModel.cancelDirectMessage()
                                            true
                                        }
                                        else -> false
                                    }
                                },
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
                leadingIcon = {
                    IconButton(
                        onClick = { showComposerEmojiPicker = true },
                        modifier = Modifier.testTag(emojiTestTag),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SentimentSatisfied,
                            contentDescription = stringResource(Res.string.insert_emoji),
                        )
                    }
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // A file, sent peer to peer (docs/p2p-media-webtorrent.md, Phase 8). The
                        // first time in a chat, what that costs is said before the picker opens (D12).
                        if (viewModel.canSendFiles) {
                            IconButton(
                                onClick = { if (viewModel.hasSentAFileHere) pickFile() else showFileDisclosure = true },
                                enabled = !viewModel.isSendingFile,
                            ) {
                                if (viewModel.isSendingFile) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(MaterialTheme.spacing.space250),
                                        strokeWidth = MaterialTheme.spacing.space25,
                                    )
                                } else {
                                    Icon(Icons.Default.AttachFile, contentDescription = stringResource(Res.string.attach_file))
                                }
                            }
                        }
                        if (textFieldState.text.isEmpty() && voice != null) {
                            val density = LocalDensity.current
                            VoiceMicButton(
                                voice = voice,
                                holdToRecord = !isDesktop,
                                cancelDistance = with(density) { (composerWidth * VoiceRecorder.CANCEL_FRACTION).toDp() }
                                    .coerceAtLeast(MaterialTheme.spacing.space900),
                                lockDistance = MaterialTheme.spacing.space900,
                                gate = voiceGate,
                            )
                        } else {
                            IconButton(
                                onClick = onSend,
                                modifier = Modifier.testTag(sendTestTag),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Send,
                                    contentDescription = "Send",
                                )
                            }
                        }
                    }
                },
            )
            if (voice != null) {
                when (val state = voice.state) {
                    VoiceRecorder.State.Idle -> Unit
                    // Held: the microphone stays uncovered under the finger, with the lock above it.
                    is VoiceRecorder.State.Holding -> {
                        VoiceRecordingBar(voice, Modifier.matchParentSize().padding(end = MaterialTheme.spacing.space600))
                        VoiceLockChip(
                            lockProgress = state.lockProgress,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = MaterialTheme.spacing.space50)
                                .offset(y = -(MaterialTheme.spacing.space900 + MaterialTheme.spacing.space400 * state.lockProgress)),
                        )
                    }
                    else -> VoiceRecordingBar(voice, Modifier.matchParentSize())
                }
                if (voice.hintShowing) {
                    VoiceHint(Modifier.align(Alignment.TopEnd).offset(y = -MaterialTheme.spacing.space600))
                }
            }
            }
            if (showVoiceDisclosure) {
                VoiceDisclosureDialog(
                    onContinue = {
                        showVoiceDisclosure = false
                        voiceDisclosureSeen = true
                        // On to the microphone, then what was pressed: a click records hands-free;
                        // a hold whose finger has lifted does nothing, and the next press records.
                        val then = afterVoiceDisclosure ?: {}
                        afterVoiceDisclosure = null
                        askForMicrophone(then)
                    },
                    onDismiss = {
                        showVoiceDisclosure = false
                        afterVoiceDisclosure = null
                    },
                )
            }
            if (showDiscardVoice && voice != null) {
                DiscardVoiceDialog(
                    onDiscard = {
                        showDiscardVoice = false
                        voice.dispatch(VoiceRecorder.Event.Delete)
                    },
                    onKeep = { showDiscardVoice = false },
                )
            }
            if (showFileDisclosure) {
                AlertDialog(
                    onDismissRequest = { showFileDisclosure = false },
                    title = { Text(stringResource(Res.string.before_you_send_a_file)) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                            Text(stringResource(Res.string.peer_to_peer_files_ip))
                            Text(stringResource(Res.string.peer_to_peer_files_offline))
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            showFileDisclosure = false
                            pickFile()
                        }) { Text(stringResource(Res.string.choose_a_file)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showFileDisclosure = false }) { Text(stringResource(Res.string.cancel)) }
                    },
                )
            }
            if (showComposerEmojiPicker) {
                EmojiPickerSheet(
                    recentEmojis = viewModel.recentEmojis,
                    onEmojiPicked = { emoji ->
                        insertEmojiIntoComposer(textFieldState, emoji)
                        viewModel.recordRecentEmoji(emoji)
                    },
                    onDismiss = { showComposerEmojiPicker = false },
                )
            }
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
 * - `Enter` (or NumPad `Enter`) without modifiers sends the message (or is swallowed if blank).
 * - `Shift+Enter` inserts a newline at the current cursor/selection.
 * - `Ctrl/Cmd+B`, `Ctrl/Cmd+I`, `Ctrl/Cmd+E` wrap the active selection in Markdown formatting.
 * - `Escape` cancels an active inline reply or direct-message target when [onCancelComposerMode] handles it.
 */
internal fun handleDesktopComposerKeyEvent(
    event: KeyEvent,
    textFieldState: TextFieldState,
    onSend: () -> Unit,
    onCancelComposerMode: () -> Boolean = { false },
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false

    if (event.key == Key.Escape && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed && !event.isShiftPressed) {
        return onCancelComposerMode()
    }

    val isPrimaryShortcut = (event.isCtrlPressed || event.isMetaPressed) && !event.isAltPressed && !event.isShiftPressed
    if (isPrimaryShortcut) {
        when (event.key) {
            Key.B -> return wrapComposerSelection(textFieldState, "**")
            Key.I -> return wrapComposerSelection(textFieldState, "*")
            Key.E -> return wrapComposerSelection(textFieldState, "`")
        }
    }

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
 * Wraps the selected range in [textFieldState] with [delimiter], or inserts an empty
 * [delimiter] pair with the caret centered when collapsed.
 */
internal fun wrapComposerSelection(
    textFieldState: TextFieldState,
    delimiter: String,
): Boolean {
    if (delimiter.isEmpty()) return false
    textFieldState.edit {
        val start = selection.min
        val end = selection.max
        if (start == end) {
            replace(start, end, delimiter + delimiter)
            selection = TextRange(start + delimiter.length)
        } else {
            val selected = originalText.subSequence(start, end).toString()
            val wrapped = delimiter + selected + delimiter
            replace(start, end, wrapped)
            selection = TextRange(start + delimiter.length, end + delimiter.length)
        }
    }
    return true
}

/** Replaces the active `:shortcode` span in [textFieldState] with [emoji] and a trailing space. */
internal fun insertEmojiShortcodeIntoComposer(
    textFieldState: TextFieldState,
    query: EmojiCatalog.ShortcodeQuery,
    emoji: String,
) {
    if (emoji.isEmpty()) return
    textFieldState.edit {
        val hasTrailingSpace = originalText.getOrNull(query.endIndexExclusive) == ' '
        val insertion = if (hasTrailingSpace) emoji else "$emoji "
        replace(query.startIndex, query.endIndexExclusive, insertion)
        val nextCursor = query.startIndex + insertion.length + if (hasTrailingSpace) 1 else 0
        selection = TextRange(nextCursor.coerceAtMost(length))
    }
}

/** Inserts [emoji] at the current cursor/selection in [textFieldState] and places the caret after it. */
internal fun insertEmojiIntoComposer(
    textFieldState: TextFieldState,
    emoji: String,
) {
    if (emoji.isEmpty()) return
    textFieldState.edit {
        val start = selection.min
        val end = selection.max
        replace(start, end, emoji)
        selection = TextRange(start + emoji.length)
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

/** Dismisses the keyboard on tapping blank/non-interactive transcript space. */
internal fun Modifier.dismissKeyboardOnTap(
    dismissKeyboard: () -> Unit,
): Modifier =
    this.pointerInput(dismissKeyboard) {
        detectTapGestures(onTap = { dismissKeyboard() })
    }
