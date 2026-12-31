package mobi.giza.compose.ui.composable.widgets.chat

import mobi.giza.compose.setHostedContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.database.model.BroadcastNostrEventReceipt
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageRecipient
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * UI tests for [MessageInfoSheetContent] verifying **Send again** visibility/clicks for
 * failed-only and in-flight/sent outgoing messages and the empty-recipients fallback.
 */
@OptIn(ExperimentalTestApi::class)
class MessageInfoSheetJvmTest {
    private val sender = "0".repeat(64)
    private val alice = "a".repeat(64)
    private val aliceWrap = "1".repeat(64)
    private val roomId = "r".repeat(64)
    private val sentAt = Instant.fromEpochSeconds(1_800_000_000)

    private fun baseMessage(
        requests: List<BroadcastNostrEventRequest>,
        receipts: List<BroadcastNostrEventReceipt> = emptyList(),
        recipients: List<ChatMessageRecipient> = listOf(
            ChatMessageRecipient(
                chatMessageId = 1L,
                recipientPublicKey = alice,
                wrapNostrEventId = aliceWrap,
            ),
        ),
        isUserMessage: Boolean = true,
        createdAt: Instant = sentAt,
        savedAt: Instant = createdAt,
    ) = LocalChatMessage(
        chatMessage = ChatMessage(
            id = 1L,
            senderPublicKey = sender,
            isUserMessage = isUserMessage,
            giftWrapPayloadId = "p".repeat(64),
            marmotGroupEventId = null,
            marmotInnerEventId = null,
            chatRoomId = roomId,
            content = "hello",
            createdAt = createdAt,
            savedAt = savedAt,
        ),
        profile = null,
        broadcastNostrEventReceipts = receipts,
        broadcastNostrEventRequests = requests,
        recipients = recipients,
    )

    @Test
    fun `failed-only outgoing message shows Not sent and Send again triggers callback`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            var sendAgainClicks = 0
            val message = baseMessage(
                requests = listOf(
                    BroadcastNostrEventRequest(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        status = BroadcastStatus.FAILED,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
            )

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(
                            message = message,
                            nameFor = { "Alice" },
                            onSendAgain = { sendAgainClicks += 1 },
                        )
                    }
                }
            }

            waitForIdle()
            onAllNodesWithText("Not sent").onFirst().assertExists()
            onNodeWithText("Send again").assertExists().performClick()
            assertEquals(1, sendAgainClicks)
        }

    /** docs/nip17-inbox-routing.md, Phase 6: a recipient whose inbox is unknown is told apart. */
    @Test
    fun `a recipient whose inbox was not found says so, and one whose was says nothing`() =
        runDesktopComposeUiTest(width = 500, height = 900) {
            val inboxUnknown = "We haven't found where they read messages. It goes there once we do."
            val message = baseMessage(
                requests = listOf(
                    BroadcastNostrEventRequest(id = 1L, nostrEventId = aliceWrap, status = BroadcastStatus.PENDING, relayURL = "wss://relay.example.com"),
                ),
            )
            var unknown by androidx.compose.runtime.mutableStateOf(setOf(alice))
            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(
                            message = message,
                            nameFor = { "Alice" },
                            onSendAgain = {},
                            recipientsWithoutInbox = unknown,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(inboxUnknown).assertExists()

            unknown = emptySet()
            waitForIdle()
            onNodeWithText(inboxUnknown).assertDoesNotExist()
        }

    /** docs/message-timestamps.md, Phase 4: somebody else's message, heard late, says when it arrived. */
    @Test
    fun `a received message that arrived late says when, and shows no delivery`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            val late = baseMessage(
                requests = emptyList(),
                recipients = emptyList(),
                isUserMessage = false,
                savedAt = sentAt + 3.hours,
            )

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(message = late, nameFor = { "Alice" }, onSendAgain = {})
                    }
                }
            }

            waitForIdle()
            onNodeWithText("Sent ", substring = true).assertExists()
            onNodeWithText("Received ", substring = true).assertExists()
            onNodeWithText("Recipients").assertDoesNotExist()
            onNodeWithText("Send again").assertDoesNotExist()
        }

    @Test
    fun `a message that arrived within the minute says only when it was sent`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            val onTime = baseMessage(requests = emptyList(), recipients = emptyList(), isUserMessage = false, savedAt = sentAt + 60.seconds)

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(message = onTime, nameFor = { "Alice" }, onSendAgain = {})
                    }
                }
            }

            waitForIdle()
            onNodeWithText("Sent ", substring = true).assertExists()
            onNodeWithText("Received ", substring = true).assertDoesNotExist()
        }

    @Test
    fun `pending or sent outgoing message hides Send again`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            val pending = baseMessage(
                requests = listOf(
                    BroadcastNostrEventRequest(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        status = BroadcastStatus.PENDING,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
            )

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(
                            message = pending,
                            nameFor = { "Alice" },
                            onSendAgain = {},
                        )
                    }
                }
            }

            waitForIdle()
            onAllNodesWithText("Sending").onFirst().assertExists()
            onNodeWithText("Send again").assertDoesNotExist()
        }

    @Test
    fun `sent outgoing message hides Send again`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            val sent = baseMessage(
                requests = listOf(
                    BroadcastNostrEventRequest(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        status = BroadcastStatus.PUBLISHED,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
                receipts = listOf(
                    BroadcastNostrEventReceipt(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        isAccepted = true,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
            )

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(
                            message = sent,
                            nameFor = { "Alice" },
                            onSendAgain = {},
                        )
                    }
                }
            }

            waitForIdle()
            onAllNodesWithText("Sent").onFirst().assertExists()
            onNodeWithText("Send again").assertDoesNotExist()
        }

    @Test
    fun `legacy outgoing message without recipients shows empty state`() =
        runDesktopComposeUiTest(width = 500, height = 700) {
            val legacy = baseMessage(
                requests = listOf(
                    BroadcastNostrEventRequest(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        status = BroadcastStatus.PUBLISHED,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
                receipts = listOf(
                    BroadcastNostrEventReceipt(
                        id = 1L,
                        nostrEventId = aliceWrap,
                        isAccepted = true,
                        relayURL = "wss://relay.example.com",
                    ),
                ),
                recipients = emptyList(),
            )

            setHostedContent {
                GizaTheme {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        MessageInfoSheetContent(
                            message = legacy,
                            nameFor = { "Alice" },
                            onSendAgain = {},
                        )
                    }
                }
            }

            waitForIdle()
            onNodeWithText("Test app didn't record who this message was for. It was sent before Test app kept track.")
                .assertExists()
        }
}
