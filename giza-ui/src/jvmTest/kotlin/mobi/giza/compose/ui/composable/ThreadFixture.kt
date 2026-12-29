package mobi.giza.compose.ui.composable

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.composable.widgets.chat.ChatThreadScreen
import mobi.giza.compose.ui.composable.widgets.chat.ThreadDrafts
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.LocalBreakpoint
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import mobi.giza.compose.ui.view.state.ChatRoomMessagingUIState

/**
 * A group room with one thread in it: a root and a reply (docs/thread-screen.md).
 *
 * The room is a Marmot group because only a group's messages can start a thread
 * (`ChatThreads.canStartThread`). Its messages come from a repository that answers the
 * transcript's one question and nothing else.
 */
internal object ThreadFixture {
    const val ME = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    const val BOB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    const val ROOM_ID = "7070707070707070707070707070707070707070707070707070707070707070"
    const val ROOT_ID = "1111111111111111111111111111111111111111111111111111111111111111"
    private const val REPLY_ID = "2222222222222222222222222222222222222222222222222222222222222222"

    const val ROOT_TEXT = "Who has the minutes?"
    const val REPLY_TEXT = "I have them here"

    val room = LocalChatRoom(
        chatRoom = ChatRoom(
            id = ROOM_ID,
            userPublicKey = ME,
            subject = "Reading group",
            description = null,
            mlsGroupState = "state",
        ),
        localParticipants = emptyList(),
    )

    private fun message(id: Long, innerId: String, sender: String, content: String, threadRoot: String?) =
        LocalChatMessage(
            chatMessage = ChatMessage(
                id = id,
                senderPublicKey = sender,
                isUserMessage = sender == ME,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = innerId,
                chatRoomId = ROOM_ID,
                content = content,
                messageType = "message",
                threadRootEventId = threadRoot,
                createdAt = Instant.fromEpochSeconds(1_700_000_000L + id),
            ),
            profile = null,
            chatMessageBroadcastNostrEventRequestRelation = null,
            chatMessageBroadcastNostrEventReceiptRelation = null,
            chatMessageNostrEventRelation = null,
        )

    /**
     * The root and its reply, then [filler] newer messages, so a transcript can scroll the root
     * away. Newest first, as `ChatMessageDao` returns them.
     */
    fun messages(filler: Int = 0) = (listOf(
        message(1, ROOT_ID, ME, ROOT_TEXT, threadRoot = null),
        message(2, REPLY_ID, BOB, REPLY_TEXT, threadRoot = ROOT_ID),
    ) + (1..filler).map { n ->
        message(100L + n, (100 + n).toString(16).padStart(64, '0'), BOB, "Later message $n", threadRoot = null)
    }).asReversed()

    fun chatRepository(
        filler: Int = 0,
        /** The room's messages as they change, in place of the fixed [messages]. */
        live: Flow<List<LocalChatMessage>>? = null,
    ) = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String): Flow<List<LocalChatMessage>> =
            live ?: flowOf(messages(filler))
    }

    /** "Reply n", the text of the thread's nth reply in [threadMessages]. */
    fun replyText(n: Int) = "Reply $n"

    /**
     * The root and [replies] replies to it, newest first. A reply comes every [spacingSeconds],
     * by default twenty minutes, so that none group. The replies are Bob's, but for those whose
     * number is in [mine].
     */
    fun threadMessages(
        replies: Int,
        mine: Set<Int> = emptySet(),
        rootText: String = ROOT_TEXT,
        spacingSeconds: Long = 1_200L,
        replyContent: (Int) -> String = ::replyText,
    ): List<LocalChatMessage> =
        (listOf(message(1, ROOT_ID, ME, rootText, threadRoot = null)) + (1..replies).map { n ->
            message(
                id = 1L + spacingSeconds * n,
                innerId = (0x1000 + n).toString(16).padStart(64, '0'),
                sender = if (n in mine) ME else BOB,
                content = replyContent(n),
                threadRoot = ROOT_ID,
            )
        }).asReversed()

    /** The thread [messages] hold, as the room resolves it. */
    fun threadOf(messages: List<LocalChatMessage>): ChatThreads.ThreadData =
        ChatThreads.partitionTranscript(messages).threadsByRootId.getValue(ROOT_ID)

    /** The room's view model, already loaded with [messages]. */
    fun viewModel(messages: List<LocalChatMessage>) = ChatMessageListViewModel(
        initialChatMessageListUIState = ChatMessageListUIState.Loaded(messages),
        localChatRoom = room,
        nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
        chatRepository = chatRepository(),
        frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
        dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
    )

    /** A thread's own screen with no room around it, scrolled by [listState]. */
    @Composable
    fun ThreadScreen(
        viewModel: ChatMessageListViewModel,
        thread: ChatThreads.ThreadData,
        listState: LazyListState = rememberLazyListState(),
    ) {
        GizaTheme {
            ProvideSnackbarHost {
                ChatThreadScreen(
                    viewModel = viewModel,
                    activeUserPublicKey = ME,
                    thread = thread,
                    drafts = remember { ThreadDrafts() },
                    onNavigateBack = {},
                    listState = listState,
                )
            }
        }
    }

    @Composable
    fun Room(
        onNavigateBack: (() -> Unit)?,
        filler: Int = 0,
        threadRootEventId: String? = null,
        live: Flow<List<LocalChatMessage>>? = null,
        /** The window's class, in place of the scene's; changing it is a resize. */
        breakpoint: Breakpoint? = null,
    ) {
        GizaTheme {
          CompositionLocalProvider(LocalBreakpoint provides (breakpoint ?: LocalBreakpoint.current)) {
            ProvideSnackbarHost {
                ChatRoomMessagingScreen(
                    activeUserPublicKey = ME,
                    chatRoomId = ROOM_ID,
                    relayHint = null,
                    initialThreadRootEventId = threadRootEventId,
                    initialChatRoomMessagingUIState = ChatRoomMessagingUIState.Loaded(localChatRoom = room),
                    nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                    chatRepository = chatRepository(filler, live),
                    frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
                    dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
                    onNavigateToRouteAndPopUpInclusive = {},
                    onNavigateToRoute = {},
                    onNavigateBack = onNavigateBack,
                    disappearingSettings = null,
                    transfers = null,
                )
            }
          }
        }
    }
}

/** Whether the thread's composer, and so the thread, is on screen. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.threadIsOpen(): Boolean =
    onAllNodes(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).fetchSemanticsNodes().isNotEmpty()

/** Whether the room's own composer, and so its transcript, is on screen. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.transcriptIsShown(): Boolean =
    onAllNodes(hasTestTag(UiTestTags.CHAT_COMPOSER_INPUT)).fetchSemanticsNodes().isNotEmpty()

/** Waits for the transcript to load, then opens the thread from its reply count. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openFixtureThread() {
    waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("1 reply", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    onNode(hasText("1 reply", substring = true)).performClick()
    waitUntil(timeoutMillis = 5_000) { threadIsOpen() }
}
