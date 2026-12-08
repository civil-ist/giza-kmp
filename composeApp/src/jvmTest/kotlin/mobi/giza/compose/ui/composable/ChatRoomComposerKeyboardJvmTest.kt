package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun `tapping transcript and navigating back clear composer focus and hide keyboard`() =
        runDesktopComposeUiTest(600, 400) {
            val state = TextFieldState()
            var isFocused = false
            var navigatedBack = false
            var hideCalls = 0
            val fakeKeyboard = object : SoftwareKeyboardController {
                override fun show() {}
                override fun hide() {
                    hideCalls++
                }
            }

            setContent {
                GizaTheme {
                    CompositionLocalProvider(LocalSoftwareKeyboardController provides fakeKeyboard) {
                        val dismissKeyboard = rememberDismissKeyboard()
                        Column(modifier = Modifier.fillMaxSize()) {
                            NavigateBackButton {
                                dismissKeyboard()
                                navigatedBack = true
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .testTag("transcript")
                                    .dismissKeyboardOnTapAndDrag(
                                        dismissKeyboard = dismissKeyboard,
                                        nestedScrollConnection = dismissKeyboardOnDragConnection(dismissKeyboard),
                                    ),
                            )
                            OutlinedTextField(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("composer")
                                    .onFocusChanged { isFocused = it.isFocused },
                                state = state,
                            )
                        }
                    }
                }
            }

            onNodeWithTag("composer").performClick()
            waitForIdle()
            assertTrue(isFocused)

            onNodeWithTag("transcript").performClick()
            waitForIdle()
            assertFalse(isFocused, "tapping transcript must clear composer focus")
            assertEquals(1, hideCalls)

            onNodeWithTag("composer").performClick()
            waitForIdle()
            assertTrue(isFocused)

            onNodeWithContentDescription("Back").performClick()
            waitForIdle()
            assertFalse(isFocused, "back button must clear composer focus")
            assertEquals(2, hideCalls)
            assertTrue(navigatedBack)
        }

    @Test
    fun `drag nested scroll dismisses keyboard on UserInput only`() {
        var dismissed = 0
        val connection = dismissKeyboardOnDragConnection { dismissed++ }

        assertEquals(Offset.Zero, connection.onPreScroll(Offset(0f, -12f), NestedScrollSource.SideEffect))
        assertEquals(0, dismissed, "programmatic scroll must not dismiss the keyboard")

        assertEquals(Offset.Zero, connection.onPreScroll(Offset(0f, -12f), NestedScrollSource.UserInput))
        assertEquals(1, dismissed, "user vertical drag must dismiss the keyboard")
    }
}
