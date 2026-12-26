package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.ui.composable.insertEmojiIntoComposer
import mobi.giza.compose.ui.emoji.EmojiFontFamily
import mobi.giza.compose.ui.emoji.findSystemEmojiFontFile
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.spacing

@OptIn(ExperimentalTestApi::class)
class MessageReactionsJvmTest {

    @Test
    fun `reaction pills show counts and overflow and route clicks`() =
        runDesktopComposeUiTest(width = 600, height = 300) {
            val clicked = mutableListOf<String?>()
            val tallies = listOf(
                ChatReactions.ReactionTally("❤️", 3, true),
                ChatReactions.ReactionTally("🔥", 1, false),
                ChatReactions.ReactionTally("👍", 2, false),
                ChatReactions.ReactionTally("😂", 1, false),
                ChatReactions.ReactionTally("😮", 1, false),
            )
            setContent {
                GizaTheme {
                    ReactionPillsRow(
                        tallies = tallies,
                        onPillClick = { clicked += it },
                    )
                }
            }

            waitForIdle()
            onNodeWithText("❤️").assertExists()
            onNodeWithText("3").assertExists()
            onNodeWithText("+1").assertExists()

            onNodeWithText("❤️").performClick()
            onNodeWithText("+1").performClick()
            waitForIdle()

            assertEquals(listOf("❤️", null), clicked)
        }

    @Test
    fun `quick reaction bar triggers emoji selection and more picker`() =
        runDesktopComposeUiTest(width = 600, height = 240) {
            val picked = mutableListOf<String>()
            var moreClicks = 0
            setContent {
                GizaTheme {
                    QuickReactionBar(
                        selectedEmojis = setOf("❤️"),
                        onSelectEmoji = { picked += it },
                        onOpenMore = { moreClicks++ },
                    )
                }
            }

            waitForIdle()
            onNodeWithText("🔥").assertDoesNotExist()
            onNodeWithText("👍").performClick()
            onNodeWithContentDescription("Add reaction").performClick()
            waitForIdle()

            assertEquals(listOf("👍"), picked)
            assertEquals(1, moreClicks)
        }

    @Test
    fun `hover actions with onReact preserve card bounds and invoke onReact`() =
        runDesktopComposeUiTest(width = 480, height = 300) {
            var hovered by mutableStateOf(false)
            var reactClicks = 0

            setContent {
                GizaTheme {
                    Box(modifier = Modifier.fillMaxWidth().testTag("host")) {
                        Card(modifier = Modifier.fillMaxWidth().testTag("card")) {
                            Column(modifier = Modifier.padding(MaterialTheme.spacing.space125)) {
                                Text("Message text")
                            }
                        }
                        FloatingMessageHoverActions(
                            visible = hovered,
                            alignment = Alignment.TopEnd,
                            onReact = { reactClicks++ },
                            onCopy = {},
                        )
                    }
                }
            }

            waitForIdle()
            val hostBefore = onNodeWithTag("host").getBoundsInRoot()
            val cardBefore = onNodeWithTag("card").getBoundsInRoot()

            hovered = true
            waitForIdle()

            assertEquals(hostBefore, onNodeWithTag("host").getBoundsInRoot())
            assertEquals(cardBefore, onNodeWithTag("card").getBoundsInRoot())

            onNodeWithContentDescription("Add reaction").performClick()
            waitForIdle()
            assertEquals(1, reactClicks)
        }

    @Test
    fun `insertEmojiIntoComposer inserts at cursor and advances selection`() {
        val state = TextFieldState(
            initialText = "hello world",
            initialSelection = TextRange(5),
        )
        insertEmojiIntoComposer(state, "🚀")
        assertEquals("hello🚀 world", state.text.toString())
        assertEquals(TextRange(5 + "🚀".length), state.selection)
    }

    @Test
    fun `emoji picker searches and invokes callback on pick`() =
        runDesktopComposeUiTest(width = 500, height = 600) {
            val picked = mutableListOf<String>()
            setContent {
                GizaTheme {
                    EmojiPickerContent(
                        recentEmojis = listOf("🔥"),
                        onEmojiPicked = { picked += it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            waitForIdle()
            onNodeWithText("Search emojis").performTextInput("rocket")
            waitForIdle()
            onNodeWithText("🚀").performClick()
            waitForIdle()

            assertEquals(listOf("🚀"), picked)
        }

    @Test
    fun `system color emoji font loads cleanly on desktop when present`() {
        val file = findSystemEmojiFontFile()
        if (file != null) {
            assertNotNull(EmojiFontFamily, "EmojiFontFamily should resolve when system emoji font exists at ${file.path}")
        }
    }
}
