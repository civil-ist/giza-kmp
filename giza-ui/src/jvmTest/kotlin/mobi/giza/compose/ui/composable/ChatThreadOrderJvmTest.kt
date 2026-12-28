package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.composable.widgets.chat.ChatThreadPane
import mobi.giza.compose.ui.composable.widgets.chat.ThreadDrafts
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel

/**
 * A thread opens on its newest reply and stays put while the reader is elsewhere in it
 * (docs/thread-message-rendering.md, Phase 1). The room's transcript, whose reversed list the
 * thread now copies, is checked beside it for the one behaviour both rely on.
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadOrderJvmTest {

    private val replies = 30

    @Test
    fun `the first frame shows the newest reply and the list never scrolls`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies)
        val viewModel = ThreadFixture.viewModel(messages)
        val positions = mutableListOf<Pair<Int, Int>>()
        mainClock.autoAdvance = false

        setContent {
            Thread(viewModel, ThreadFixture.threadOf(messages)) { listState, _ ->
                LaunchedEffect(listState) {
                    snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                        .collect { positions += it }
                }
            }
        }
        waitForIdle()

        // No time has passed: there has been no frame for an animation to run in.
        onNodeWithText(ThreadFixture.replyText(replies)).assertIsDisplayed()
        assertTrue(
            onAllNodes(hasText(ThreadFixture.ROOT_TEXT)).fetchSemanticsNodes().isEmpty(),
            "the root of a long thread is scrolled away at the top",
        )

        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(setOf(0 to 0), positions.toSet(), "the list starts at its bottom and stays there")
    }

    @Test
    fun `a reply arriving at the bottom is shown`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies)
        val viewModel = ThreadFixture.viewModel(messages)
        var thread by mutableStateOf(ThreadFixture.threadOf(messages))
        setContent { Thread(viewModel, thread) }
        waitForIdle()

        thread = ThreadFixture.threadOf(ThreadFixture.threadMessages(replies + 1))
        waitForIdle()

        onNodeWithText(ThreadFixture.replyText(replies + 1)).assertIsDisplayed()
    }

    @Test
    fun `a reply arriving while reading older ones leaves the list where it is`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies)
        val viewModel = ThreadFixture.viewModel(messages)
        var thread by mutableStateOf(ThreadFixture.threadOf(messages))
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        setContent {
            Thread(viewModel, thread) { listState, coroutineScope ->
                state = listState
                scope = coroutineScope
            }
        }
        waitForIdle()
        scope.launch { state.scrollToItem(12) }
        waitForIdle()
        val readingKey = state.layoutInfo.visibleItemsInfo.first().key
        val readingOffset = state.firstVisibleItemScrollOffset

        thread = ThreadFixture.threadOf(ThreadFixture.threadMessages(replies + 1))
        waitForIdle()

        assertEquals(readingKey, state.layoutInfo.visibleItemsInfo.first().key)
        assertEquals(readingOffset, state.firstVisibleItemScrollOffset)
        assertTrue(
            onAllNodes(hasText(ThreadFixture.replyText(replies + 1))).fetchSemanticsNodes().isEmpty(),
            "the new reply waits below, where the reader is not",
        )
    }

    @Test
    fun `a reply arriving while scrolled up is counted, and the button goes to it`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies)
        val viewModel = ThreadFixture.viewModel(messages)
        var thread by mutableStateOf(ThreadFixture.threadOf(messages))
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        setContent {
            Thread(viewModel, thread) { listState, coroutineScope ->
                state = listState
                scope = coroutineScope
            }
        }
        waitForIdle()
        assertTrue(
            onAllNodesWithContentDescription("Scroll to bottom").fetchSemanticsNodes().isEmpty(),
            "at the bottom there is nowhere to go back to",
        )

        scope.launch { state.scrollToItem(12) }
        waitForIdle()
        thread = ThreadFixture.threadOf(ThreadFixture.threadMessages(replies + 1))
        waitForIdle()

        onNodeWithContentDescription("Scroll to bottom").assert(hasText("1")).performClick()
        waitForIdle()

        onNodeWithText(ThreadFixture.replyText(replies + 1)).assertIsDisplayed()
        assertEquals(0, state.firstVisibleItemIndex)
    }

    @Test
    fun `the keyboard opening keeps the newest reply in view`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies)
        val viewModel = ThreadFixture.viewModel(messages)
        var height by mutableStateOf(900.dp)
        setContent {
            Box(Modifier.fillMaxWidth().height(height)) {
                Thread(viewModel, ThreadFixture.threadOf(messages))
            }
        }
        waitForIdle()
        onNodeWithText(ThreadFixture.replyText(replies)).assertIsDisplayed()

        // As the software keyboard does, from below.
        height = 450.dp
        waitForIdle()

        onNodeWithText(ThreadFixture.replyText(replies)).assertIsDisplayed()
    }

    @Test
    fun `the keyboard opening while reading older replies keeps the reader's place`() =
        runDesktopComposeUiTest(400, 900) {
            val messages = ThreadFixture.threadMessages(replies)
            val viewModel = ThreadFixture.viewModel(messages)
            var height by mutableStateOf(900.dp)
            lateinit var state: LazyListState
            lateinit var scope: CoroutineScope
            setContent {
                Box(Modifier.fillMaxWidth().height(height)) {
                    Thread(viewModel, ThreadFixture.threadOf(messages)) { listState, coroutineScope ->
                        state = listState
                        scope = coroutineScope
                    }
                }
            }
            waitForIdle()
            scope.launch { state.scrollToItem(12, scrollOffset = 40) }
            waitForIdle()
            val readingKey = state.layoutInfo.visibleItemsInfo.first().key
            val readingOffset = state.firstVisibleItemScrollOffset

            height = 450.dp
            waitForIdle()

            // The reversed list keeps its bottom edge, which the keyboard does not move.
            assertEquals(readingKey, state.layoutInfo.visibleItemsInfo.first().key)
            assertEquals(readingOffset, state.firstVisibleItemScrollOffset)
            assertTrue(
                onAllNodes(hasText(ThreadFixture.replyText(replies))).fetchSemanticsNodes().isEmpty(),
                "the list did not jump down to the newest reply",
            )
        }

    @Test
    fun `opening another thread in the same pane opens it on its newest reply`() =
        runDesktopComposeUiTest(400, 900) {
            val messages = ThreadFixture.threadMessages(replies)
            val viewModel = ThreadFixture.viewModel(messages)
            val first = ThreadFixture.threadOf(messages)
            val second = first.copy(
                root = first.root.copy(chatMessage = first.root.chatMessage.copy(id = first.root.chatMessage.id + 1)),
            )
            var thread by mutableStateOf(first)
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        // No list state handed in: the pane keeps its own, as the side-by-side
                        // layout leaves it, and stays in composition as the thread changes.
                        ChatThreadPane(
                            viewModel = viewModel,
                            activeUserPublicKey = ThreadFixture.ME,
                            thread = thread,
                            drafts = remember { ThreadDrafts() },
                            onClose = {},
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(ThreadFixture.replyText(replies)).assertIsDisplayed()
            // Only a lazy list offers to scroll to an index; the composer does not.
            onNode(hasScrollToIndexAction()).performScrollToIndex(12)
            waitForIdle()
            assertTrue(
                onAllNodes(hasText(ThreadFixture.replyText(replies))).fetchSemanticsNodes().isEmpty(),
                "the first thread was scrolled up",
            )

            thread = second
            waitForIdle()

            onNodeWithText(ThreadFixture.replyText(replies)).assertIsDisplayed()
        }

    @Test
    fun `a message arriving at the bottom of the transcript is shown`() = runDesktopComposeUiTest(400, 900) {
        val live = MutableStateFlow(ThreadFixture.messages(filler = 30))
        setContent { ThreadFixture.Room(onNavigateBack = {}, live = live) }
        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(hasText("Later message 30")).fetchSemanticsNodes().isNotEmpty()
        }

        live.value = ThreadFixture.messages(filler = 31)
        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(hasText("Later message 31")).fetchSemanticsNodes().isNotEmpty()
        }

        onNodeWithText("Later message 31").assertIsDisplayed()
    }

    @Composable
    private fun Thread(
        viewModel: ChatMessageListViewModel,
        thread: ChatThreads.ThreadData,
        observe: @Composable (LazyListState, CoroutineScope) -> Unit = { _, _ -> },
    ) {
        val listState = rememberLazyListState()
        observe(listState, rememberCoroutineScope())
        ThreadFixture.ThreadScreen(viewModel, thread, listState)
    }
}
