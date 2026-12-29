package mobi.giza.compose.ui.composable

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mobi.giza.compose.ui.composable.widgets.UiTestTags

/**
 * A thread draws its messages with the room's bubble (docs/thread-message-rendering.md, Phase 4):
 * the reader's own on the right with space to their left, everyone else's on the left.
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadBubbleJvmTest {

    private val width = 400.dp

    /** Long enough that every bubble it is in reaches its cap. */
    private val long = List(40) { "minutes" }.joinToString(" ")

    private fun longReply(n: Int) = "${ThreadFixture.replyText(n)} $long"

    @Test
    fun `your reply is on the right and theirs is on the left`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies = 2, mine = setOf(2), replyContent = ::longReply)
        setContent { ThreadFixture.ThreadScreen(ThreadFixture.viewModel(messages), ThreadFixture.threadOf(messages)) }
        waitForIdle()

        val window = onRoot().getBoundsInRoot()
        val mine = bubble(ThreadFixture.replyText(2)).getBoundsInRoot()
        val theirs = bubble(ThreadFixture.replyText(1)).getBoundsInRoot()

        assertNear(window.right, mine.right, "your reply reaches the right")
        assertTrue(mine.left >= window.left + width * 0.18f, "your reply leaves space to its left: $mine")
        assertNear(window.left, theirs.left, "their reply starts at the left")
        assertTrue(theirs.right <= window.right - width * 0.18f, "their reply leaves space to its right: $theirs")
    }

    @Test
    fun `the same message is drawn at the same width in the room and in the thread`() {
        val messages = ThreadFixture.threadMessages(replies = 1, rootText = long)
        var inRoom: DpRect? = null
        var inThread: DpRect? = null

        runDesktopComposeUiTest(400, 900) {
            setContent { ThreadFixture.Room(onNavigateBack = {}, live = flowOf(messages)) }
            waitUntil(timeoutMillis = 5_000) { bubbleNodes(long).isNotEmpty() }
            inRoom = bubble(long).getBoundsInRoot()
        }
        runDesktopComposeUiTest(400, 900) {
            setContent { ThreadFixture.ThreadScreen(ThreadFixture.viewModel(messages), ThreadFixture.threadOf(messages)) }
            waitForIdle()
            inThread = bubble(long).getBoundsInRoot()
        }

        assertEquals(inRoom!!.width, inThread!!.width, "room $inRoom, thread $inThread")
        assertEquals(inRoom!!.right, inThread!!.right, "room $inRoom, thread $inThread")
    }

    @Test
    fun `a run of replies from one sender names them once`() = runDesktopComposeUiTest(400, 900) {
        val run = ThreadFixture.threadMessages(replies = 3, spacingSeconds = 60)
        setContent { ThreadFixture.ThreadScreen(ThreadFixture.viewModel(run), ThreadFixture.threadOf(run)) }
        waitForIdle()
        assertEquals(1, bubbleNodes(ThreadFixture.BOB).size, "three replies from Bob in three minutes")
    }

    @Test
    fun `a reply from someone else breaks the run`() = runDesktopComposeUiTest(400, 900) {
        val broken = ThreadFixture.threadMessages(replies = 3, mine = setOf(2), spacingSeconds = 60)
        setContent { ThreadFixture.ThreadScreen(ThreadFixture.viewModel(broken), ThreadFixture.threadOf(broken)) }
        waitForIdle()
        assertEquals(2, bubbleNodes(ThreadFixture.BOB).size, "Bob, you, then Bob again")
    }

    @Test
    fun `your reply carries its delivery mark and theirs does not`() = runDesktopComposeUiTest(400, 900) {
        val messages = ThreadFixture.threadMessages(replies = 2, mine = setOf(2))
        setContent { ThreadFixture.ThreadScreen(ThreadFixture.viewModel(messages), ThreadFixture.threadOf(messages)) }
        waitForIdle()

        val marked = hasTestTag(UiTestTags.CHAT_MESSAGE_BUBBLE) and hasDeliveryMark()
        assertTrue(
            onAllNodes(marked and hasText(ThreadFixture.replyText(2), substring = true)).fetchSemanticsNodes().size == 1,
            "your reply shows how far it got",
        )
        assertTrue(
            onAllNodes(marked and hasText(ThreadFixture.replyText(1), substring = true)).fetchSemanticsNodes().isEmpty(),
            "a reply you did not send has no mark",
        )
    }

    private fun androidx.compose.ui.test.ComposeUiTest.bubbleNodes(text: String) =
        onAllNodes(hasTestTag(UiTestTags.CHAT_MESSAGE_BUBBLE) and hasText(text, substring = true)).fetchSemanticsNodes()

    private fun androidx.compose.ui.test.ComposeUiTest.bubble(text: String): SemanticsNodeInteraction =
        onNode(hasTestTag(UiTestTags.CHAT_MESSAGE_BUBBLE) and hasText(text, substring = true))

    private fun hasDeliveryMark() = SemanticsMatcher("has a delivery mark") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            .any { it in setOf("Sending", "Sent", "Delivered", "Not sent") }
    }

    /** Within the list's padding and the bubble row's: a few dp either way. */
    private fun assertNear(expected: Dp, actual: Dp, message: String) {
        assertTrue((expected - actual).value in -16f..16f, "$message: expected near $expected, was $actual")
    }
}
