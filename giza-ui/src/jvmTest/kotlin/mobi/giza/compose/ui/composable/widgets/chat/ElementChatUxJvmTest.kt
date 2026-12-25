package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.ui.composable.handleDesktopComposerKeyEvent
import mobi.giza.compose.ui.composable.insertEmojiShortcodeIntoComposer
import mobi.giza.compose.ui.composable.wrapComposerSelection
import mobi.giza.compose.ui.emoji.EmojiCatalog
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.spacing

@OptIn(ExperimentalTestApi::class)
class ElementChatUxJvmTest {

    @Test
    fun `reaction pills row renders inline add reaction trigger when onAddReaction is provided`() =
        runDesktopComposeUiTest(width = 600, height = 240) {
            var addClicks = 0
            setContent {
                GizaTheme {
                    ReactionPillsRow(
                        tallies = listOf(ChatReactions.ReactionTally("👍", 2, false)),
                        onPillClick = {},
                        onAddReaction = { addClicks++ },
                    )
                }
            }

            waitForIdle()
            onNodeWithContentDescription("Add reaction").assertExists().performClick()
            waitForIdle()
            assertEquals(1, addClicks)
        }

    @Test
    fun `hover action bar separates inline reply and reply in thread actions`() =
        runDesktopComposeUiTest(width = 640, height = 240) {
            var replyClicks = 0
            var threadClicks = 0
            setContent {
                GizaTheme {
                    Box(modifier = Modifier.fillMaxSize().padding(MaterialTheme.spacing.space200)) {
                        MessageBubbleWithHoverActions(
                            isUserMessage = false,
                            isHovered = true,
                            isActionsMenuOpen = false,
                            interactionSource = MutableInteractionSource(),
                            onReact = {},
                            onReply = { replyClicks++ },
                            onReplyInThread = { threadClicks++ },
                            onCopy = {},
                        ) {
                            Card {
                                Text(
                                    text = "Short message",
                                    modifier = Modifier.padding(MaterialTheme.spacing.space125),
                                )
                            }
                        }
                    }
                }
            }

            waitForIdle()
            onNodeWithContentDescription("Reply").assertExists().performClick()
            onNodeWithContentDescription("Reply in thread").assertExists().performClick()
            waitForIdle()
            assertEquals(1, replyClicks)
            assertEquals(1, threadClicks)
        }

    @Test
    fun `wrapComposerSelection wraps selected text and centers collapsed delimiter`() {
        val state = TextFieldState("hello world", TextRange(6, 11))
        assertTrue(wrapComposerSelection(state, "**"))
        assertEquals("hello **world**", state.text.toString())
        assertEquals(TextRange(8, 13), state.selection)

        val empty = TextFieldState("hi ", TextRange(3))
        assertTrue(wrapComposerSelection(empty, "`"))
        assertEquals("hi ``", empty.text.toString())
        assertEquals(TextRange(4), empty.selection)
    }

    @Test
    fun `insertEmojiShortcodeIntoComposer replaces active token mid-word and before space cleanly`() {
        val state = TextFieldState("let's ship :roc", TextRange(15))
        val query = EmojiCatalog.activeShortcodeQuery(state.text, state.selection.start)!!
        insertEmojiShortcodeIntoComposer(state, query, "🚀")
        assertEquals("let's ship 🚀 ", state.text.toString())
        assertEquals(TextRange(14), state.selection)

        val midWord = TextFieldState("let's ship :rocket", TextRange(15))
        val midQuery = EmojiCatalog.activeShortcodeQuery(midWord.text, midWord.selection.start)!!
        insertEmojiShortcodeIntoComposer(midWord, midQuery, "🚀")
        assertEquals("let's ship 🚀 ", midWord.text.toString())
        assertEquals(TextRange(14), midWord.selection)

        val beforeSpace = TextFieldState("let's ship :roc world", TextRange(15))
        val spaceQuery = EmojiCatalog.activeShortcodeQuery(beforeSpace.text, beforeSpace.selection.start)!!
        insertEmojiShortcodeIntoComposer(beforeSpace, spaceQuery, "🚀")
        assertEquals("let's ship 🚀 world", beforeSpace.text.toString())
        assertEquals(TextRange(14), beforeSpace.selection)
    }

    @Test
    fun `desktop keyboard shortcuts handle Ctrl B I E and Escape cancellation`() =
        runDesktopComposeUiTest(width = 600, height = 240) {
            val state = TextFieldState("bold", TextRange(0, 4))
            var cancelled = 0
            var canCancel = true

            setContent {
                GizaTheme {
                    OutlinedTextField(
                        modifier = Modifier
                            .testTag("composer")
                            .onPreviewKeyEvent { keyEvent ->
                                handleDesktopComposerKeyEvent(
                                    event = keyEvent,
                                    textFieldState = state,
                                    onSend = {},
                                    onCancelComposerMode = {
                                        if (canCancel) {
                                            cancelled++
                                            canCancel = false
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                )
                            },
                        state = state,
                    )
                }
            }

            val field = onNodeWithTag("composer")
            field.performClick()
            waitForIdle()

            // Re-select since clicking moves caret.
            state.edit { selection = TextRange(0, 4) }
            field.performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    pressKey(Key.B)
                }
            }
            waitForIdle()
            assertEquals("**bold**", state.text.toString())

            state.edit { selection = TextRange(0, length) }
            field.performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    pressKey(Key.I)
                }
            }
            waitForIdle()
            assertEquals("***bold***", state.text.toString())

            state.edit { selection = TextRange(0, length) }
            field.performKeyInput {
                withKeyDown(Key.CtrlLeft) {
                    pressKey(Key.E)
                }
            }
            waitForIdle()
            assertEquals("`***bold***`", state.text.toString())

            field.performKeyInput {
                pressKey(Key.Escape)
            }
            waitForIdle()
            assertEquals(1, cancelled)

            field.performKeyInput {
                pressKey(Key.Escape)
            }
            waitForIdle()
            assertEquals(1, cancelled)
        }
}
