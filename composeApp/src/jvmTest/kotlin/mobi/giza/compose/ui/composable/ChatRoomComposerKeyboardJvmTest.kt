package mobi.giza.compose.ui.composable

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ChatRoomComposerKeyboardJvmTest {

    @Test
    fun `enter sends message and shift plus enter inserts a newline`() =
        runDesktopComposeUiTest(600, 200) {
            val state = TextFieldState("hello")
            val sent = mutableListOf<String>()

            setContent {
                GizaTheme {
                    OutlinedTextField(
                        modifier = Modifier
                            .testTag("composer")
                            .onPreviewKeyEvent { keyEvent ->
                                handleDesktopComposerKeyEvent(
                                    event = keyEvent,
                                    textFieldState = state,
                                    onSend = {
                                        sent += state.text.toString()
                                        state.clearText()
                                    },
                                )
                            },
                        state = state,
                    )
                }
            }

            val field = onNodeWithTag("composer")
            field.performClick()

            // Shift+Enter inserts a newline without sending.
            field.performKeyInput {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.Enter)
                }
            }
            waitForIdle()
            assertEquals(emptyList(), sent)
            assertEquals("hello\n", state.text.toString())

            // Append second line then press Enter -> sends full multiline message.
            state.edit { append("world") }
            waitForIdle()

            field.performKeyInput {
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertEquals(listOf("hello\nworld"), sent)
            assertEquals("", state.text.toString())

            // Enter on blank field does not send or add blank lines.
            field.performKeyInput {
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertEquals(listOf("hello\nworld"), sent)
            assertEquals("", state.text.toString())
        }
}
