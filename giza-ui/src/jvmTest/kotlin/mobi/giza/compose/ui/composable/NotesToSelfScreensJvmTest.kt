package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.ui.composable.widgets.chat.ChatMessageBody
import mobi.giza.compose.ui.composable.widgets.chat.copyChatText
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageNostrEventRelation
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.NotesToSelf
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.composable.widgets.chat.MessageInfoSheetContent
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState

/** docs/notes-to-self.md, Phase 3: what the notes room's screens show, and what they leave out. */
@OptIn(ExperimentalTestApi::class)
class NotesToSelfScreensJvmTest {

    private val user = KeyPair().pubKey.toHexKey()
    private val notesRoomId = NotesToSelf.roomIdFor(user)
    private val notesRoom = LocalChatRoom(
        chatRoom = ChatRoom(id = notesRoomId, userPublicKey = user, subject = null, description = null, mlsGroupState = null),
    )

    @Test
    fun `the notes room's details are its expiry and where notes are kept, and nothing of a group`() {
        var opened: Route? = null
        runDesktopComposeUiTest(width = 400, height = 1200) {
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        Box(modifier = Modifier.fillMaxSize()) {
                            ChatRoomDetailScreen(
                                activeUserPublicKey = user,
                                chatRoomId = notesRoomId,
                                relayHint = null,
                                initialChatRoomDetailUIState = ChatRoomDetailUIState.Loaded(localChatRoom = notesRoom),
                                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                                onNavigateToRoute = { opened = it },
                                onPopBackToRoute = {},
                                onNavigateBack = {},
                            )
                        }
                    }
                }
            }

            onNodeWithText("Notes to self").assertIsDisplayed()
            onNodeWithText("Where notes are kept").assertIsDisplayed()
            assertEquals(0, onAllNodesWithTextCount("Members"))
            assertEquals(0, onAllNodesWithTextCount("Leave group"))

            onNodeWithText("Disappearing messages").assertIsDisplayed().performClick()
            assertEquals(DisappearingMessagesRoute(user, notesRoomId), opened)
        }
    }

    @Test
    fun `a note's info says saved and lists no recipients`() {
        val note = LocalChatMessage(
            chatMessage = ChatMessage(
                id = 1,
                senderPublicKey = user,
                isUserMessage = true,
                giftWrapPayloadId = "p".repeat(64),
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = notesRoomId,
                content = "milk",
                createdAt = kotlin.time.Clock.System.now(),
            ),
            profile = null,
            // Written on another device and fetched from a relay.
            chatMessageNostrEventRelation = ChatMessageNostrEventRelation(chatMessageId = 1, nostrEventId = "w".repeat(64)),
        )
        runDesktopComposeUiTest(width = 400, height = 1200) {
            setContent {
                GizaTheme {
                    MessageInfoSheetContent(message = note, nameFor = { it }, onSendAgain = {}, isNotesToSelf = true)
                }
            }

            onNodeWithText("Saved").assertIsDisplayed()
            assertEquals(0, onAllNodesWithTextCount("Recipients"))
        }
    }

    @Test
    fun `code-block copy in notes to self schedules clipboard expiry and still clears after immediate navigation`() {
        val fakeClipboard = InMemoryClipboardManager()
        val survivingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runDesktopComposeUiTest(width = 400, height = 800) {
                var showingNotes by mutableStateOf(true)
                setContent {
                    GizaTheme {
                        ProvideSnackbarHost {
                            CompositionLocalProvider(LocalClipboardManager provides fakeClipboard) {
                                if (showingNotes) {
                                    ChatMessageBody(
                                        content = "```kotlin\nval secret = 42\n```",
                                        resolveName = { it },
                                        isNotesToSelf = true,
                                        onCopyText = { text ->
                                            copyChatText(
                                                clipboardManager = fakeClipboard,
                                                text = text,
                                                isNotesToSelf = true,
                                                expiryAfter = 100.milliseconds,
                                                expiryScope = survivingScope,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                onNodeWithContentDescription("Copy code").performClick()
                assertEquals("val secret = 42", fakeClipboard.getText()?.text)

                // Navigate away immediately; the process-scoped expiry must still clear the clipboard.
                showingNotes = false
                waitForIdle()
                runBlocking {
                    withTimeout(2_000) {
                        while (fakeClipboard.getText()?.text?.isNotEmpty() == true) {
                            delay(20)
                        }
                    }
                }
                assertEquals("", fakeClipboard.getText()?.text)
            }
        } finally {
            survivingScope.cancel()
        }
    }

    @Test
    fun `selection container is disabled for notes to self and enabled for ordinary rooms`() {
        val fakeClipboard = InMemoryClipboardManager()
        val recordingClipboard = RecordingClipboard()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runDesktopComposeUiTest(width = 400, height = 800) {
                var isNotes by mutableStateOf(true)
                setContent {
                    GizaTheme {
                        ProvideSnackbarHost {
                            CompositionLocalProvider(
                                LocalClipboard provides recordingClipboard,
                                LocalClipboardManager provides fakeClipboard,
                            ) {
                                ChatMessageBody(
                                    content = "sensitive note text",
                                    resolveName = { it },
                                    isNotesToSelf = isNotes,
                                    onCopyText = { text ->
                                        copyChatText(
                                            clipboardManager = fakeClipboard,
                                            text = text,
                                            isNotesToSelf = isNotes,
                                            expiryAfter = 100.milliseconds,
                                            expiryScope = scope,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                val copyModifier = if (System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)) {
                    Key.MetaLeft
                } else {
                    Key.CtrlLeft
                }

                // Drag-select + copy on a note to self must NOT copy plaintext (no SelectionContainer).
                onNodeWithText("sensitive note text").performMouseInput {
                    moveTo(Offset(left + 2f, center.y))
                    press()
                    moveTo(Offset(right - 2f, center.y))
                    release()
                }
                onNodeWithText("sensitive note text").performKeyInput {
                    withKeyDown(copyModifier) { pressKey(Key.C) }
                }
                waitForIdle()
                assertEquals(null, recordingClipboard.lastCopiedText, "Notes to self must not allow selection/keyboard copy")
                assertEquals(null, fakeClipboard.getText(), "Notes to self must not write to legacy clipboard manager")

                // Switch to an ordinary room: SelectionContainer wraps the text and selection copy works.
                isNotes = false
                waitForIdle()
                onNodeWithText("sensitive note text").performMouseInput {
                    moveTo(Offset(left + 2f, center.y))
                    press()
                    moveTo(Offset(right - 2f, center.y))
                    release()
                }
                onNodeWithText("sensitive note text").performKeyInput {
                    withKeyDown(copyModifier) { pressKey(Key.C) }
                }
                waitForIdle()
                assertTrue(
                    recordingClipboard.lastCopiedText?.contains("sensitive note text") == true,
                    "Ordinary rooms must retain selection/keyboard copy (got: ${recordingClipboard.lastCopiedText})",
                )

                // Copying from an ordinary room does not schedule note clipboard expiry.
                copyChatText(fakeClipboard, "ordinary message", isNotesToSelf = false, expiryAfter = 50.milliseconds, expiryScope = scope)
                assertEquals("ordinary message", fakeClipboard.getText()?.text)
                runBlocking { delay(150) }
                assertEquals("ordinary message", fakeClipboard.getText()?.text)
                assertFalse(isNotes)
            }
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private class RecordingClipboard : Clipboard {
        private var currentEntry: ClipEntry? = null
        var lastCopiedText: String? = null
            private set

        override val nativeClipboard: Any = java.awt.datatransfer.Clipboard("notes-to-self-test")

        override suspend fun getClipEntry(): ClipEntry? = currentEntry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            currentEntry = clipEntry
            val transferable = clipEntry?.nativeClipEntry as? Transferable
            lastCopiedText = if (transferable?.isDataFlavorSupported(DataFlavor.stringFlavor) == true) {
                transferable.getTransferData(DataFlavor.stringFlavor) as? String
            } else {
                null
            }
        }
    }

    private class InMemoryClipboardManager : ClipboardManager {
        private var current: AnnotatedString? = null
        override fun setText(annotatedString: AnnotatedString) {
            current = annotatedString
        }
        override fun getText(): AnnotatedString? = current
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size
}
