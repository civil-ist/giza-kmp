package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.chat.KeepThreadAnchoredOnViewportShrink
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
                                    .dismissKeyboardOnTap(dismissKeyboard),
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
    fun `scrolling transcript keeps keyboard open while tapping dismisses it`() =
        runDesktopComposeUiTest(600, 400) {
            val state = TextFieldState()
            var isFocused = false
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
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .testTag("transcript-list")
                                    .dismissKeyboardOnTap(dismissKeyboard),
                            ) {
                                items(30) { idx ->
                                    Text(
                                        text = "Message $idx",
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    )
                                }
                            }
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

            onNodeWithTag("transcript-list").performTouchInput {
                swipeDown()
            }
            waitForIdle()
            assertTrue(isFocused, "scrolling transcript must keep composer focused")
            assertEquals(0, hideCalls, "scrolling transcript must not hide keyboard")

            onNodeWithTag("transcript-list").performClick()
            waitForIdle()
            assertFalse(isFocused, "tapping transcript must clear composer focus")
            assertEquals(1, hideCalls)
        }

    @Test
    fun `shrinking thread viewport keeps latest reply visible when at bottom`() =
        runDesktopComposeUiTest(600, 600) {
            var listHeight by mutableStateOf(480.dp)

            setContent {
                GizaTheme {
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = 19)
                    KeepThreadAnchoredOnViewportShrink(
                        listState = listState,
                        resetKey = "thread-root",
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(listHeight)
                            .testTag("thread-list"),
                    ) {
                        items(20) { idx ->
                            Text(
                                text = "Reply $idx",
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            )
                        }
                    }
                }
            }

            onNodeWithText("Reply 19").assertIsDisplayed()

            // Simulate software keyboard opening and shrinking the thread viewport.
            listHeight = 200.dp
            waitForIdle()

            onNodeWithText("Reply 19").assertIsDisplayed()
        }

    @Test
    fun `shrinking thread viewport does not jump to bottom when reading older history`() =
        runDesktopComposeUiTest(600, 600) {
            var listHeight by mutableStateOf(480.dp)

            setContent {
                GizaTheme {
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = 0)
                    KeepThreadAnchoredOnViewportShrink(
                        listState = listState,
                        resetKey = "thread-root",
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(listHeight)
                            .testTag("thread-list"),
                    ) {
                        items(20) { idx ->
                            Text(
                                text = "Reply $idx",
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            )
                        }
                    }
                }
            }

            onNodeWithText("Reply 0").assertIsDisplayed()

            listHeight = 200.dp
            waitForIdle()

            onNodeWithText("Reply 0").assertIsDisplayed()
        }

    @Test
    fun `room top bar is hidden only when a full-screen thread is open`() {
        assertTrue(shouldShowRoomTopBar(hasActiveThread = false, availableWidth = 400.dp))
        assertTrue(shouldShowRoomTopBar(hasActiveThread = false, availableWidth = 900.dp))
        assertFalse(shouldShowRoomTopBar(hasActiveThread = true, availableWidth = 400.dp))
        assertTrue(shouldShowRoomTopBar(hasActiveThread = true, availableWidth = 760.dp))
        assertTrue(shouldShowRoomTopBar(hasActiveThread = true, availableWidth = 900.dp))
    }
}
