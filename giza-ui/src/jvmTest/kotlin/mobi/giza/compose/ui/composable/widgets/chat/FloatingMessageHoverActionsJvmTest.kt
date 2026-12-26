package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.spacing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies that [FloatingMessageHoverActions] never shifts the measured width or
 * height of its host message card when toggled on hover, and that clicking its
 * overlay actions invokes the requested callback without clicking through to the
 * underlying card.
 */
@OptIn(ExperimentalTestApi::class)
class FloatingMessageHoverActionsJvmTest {

    @Test
    fun `toggling hover actions causes zero layout shift on a full-width thread card`() =
        runDesktopComposeUiTest(width = 420, height = 400) {
            var hovered by mutableStateOf(false)

            setContent {
                GizaTheme {
                    Box(modifier = Modifier.fillMaxWidth().testTag(HostTag)) {
                        Card(modifier = Modifier.fillMaxWidth().testTag(CardTag)) {
                            Column(modifier = Modifier.padding(MaterialTheme.spacing.space125)) {
                                Text("pr-kimi", style = MaterialTheme.typography.labelMedium)
                                Text("Short reply", style = MaterialTheme.typography.bodyMedium)
                                Text("21:55 03 Dec 2026", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        FloatingMessageHoverActions(
                            visible = hovered,
                            alignment = Alignment.TopEnd,
                            onCopy = {},
                        )
                    }
                }
            }

            waitForIdle()
            val hostBefore = onNodeWithTag(HostTag).getBoundsInRoot()
            val cardBefore = onNodeWithTag(CardTag).getBoundsInRoot()

            hovered = true
            waitForIdle()

            val hostAfter = onNodeWithTag(HostTag).getBoundsInRoot()
            val cardAfter = onNodeWithTag(CardTag).getBoundsInRoot()

            assertEquals(hostBefore, hostAfter, "Host Box bounds must not shift on hover")
            assertEquals(cardBefore, cardAfter, "Card bounds must not shift on hover")
        }

    @Test
    fun `toggling hover actions causes zero layout shift on a compact bubble and routes clicks`() =
        runDesktopComposeUiTest(width = 600, height = 400) {
            var hovered by mutableStateOf(false)
            var replyClicks = 0
            var copyClicks = 0
            var cardClicks = 0

            setContent {
                GizaTheme {
                    Box(modifier = Modifier.testTag(HostTag)) {
                        Card(
                            modifier = Modifier
                                .widthIn(max = 480.dp)
                                .testTag(CardTag),
                            onClick = { cardClicks++ },
                        ) {
                            Column(modifier = Modifier.padding(MaterialTheme.spacing.space125)) {
                                Text("ok", style = MaterialTheme.typography.bodyMedium)
                                Text("22:15 03 Dec 2026", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        FloatingMessageHoverActions(
                            visible = hovered,
                            alignment = Alignment.TopStart,
                            onReplyInThread = { replyClicks++ },
                            onCopy = { copyClicks++ },
                        )
                    }
                }
            }

            waitForIdle()
            val hostBefore = onNodeWithTag(HostTag).getBoundsInRoot()
            val cardBefore = onNodeWithTag(CardTag).getBoundsInRoot()

            hovered = true
            waitForIdle()

            assertEquals(hostBefore, onNodeWithTag(HostTag).getBoundsInRoot(), "Compact bubble host must not resize")
            assertEquals(cardBefore, onNodeWithTag(CardTag).getBoundsInRoot(), "Compact bubble card must not resize")

            onNodeWithContentDescription("Reply in thread").performClick()
            onNodeWithContentDescription("Copy message").performClick()
            waitForIdle()

            assertEquals(1, replyClicks, "Reply hover action should fire")
            assertEquals(1, copyClicks, "Copy hover action should fire")
            assertEquals(0, cardClicks, "Clicking hover actions must not click through to the card")
        }

    @Test
    fun `no empty hover pill is rendered when both action callbacks are null`() =
        runDesktopComposeUiTest(width = 420, height = 300) {
            setContent {
                GizaTheme {
                    Box(modifier = Modifier.fillMaxWidth().testTag(HostTag)) {
                        Card(modifier = Modifier.fillMaxWidth().testTag(CardTag)) {
                            Text("Read-only notice", modifier = Modifier.padding(MaterialTheme.spacing.space125))
                        }
                        FloatingMessageHoverActions(
                            visible = true,
                            alignment = Alignment.TopEnd,
                            onReplyInThread = null,
                            onCopy = null,
                        )
                    }
                }
            }

            waitForIdle()
            onNodeWithContentDescription("Reply in thread").assertDoesNotExist()
            onNodeWithContentDescription("Copy message").assertDoesNotExist()
        }

    @Test
    fun `incoming bubble places hover bar beside card with zero overlap and zero layout shift`() =
        runDesktopComposeUiTest(width = 720, height = 300) {
            var hovered by mutableStateOf(false)
            var reactClicks = 0
            var cardClicks = 0

            setContent {
                GizaTheme {
                    val interactionSource = remember { MutableInteractionSource() }
                    MessageBubbleWithHoverActions(
                        isUserMessage = false,
                        isHovered = hovered,
                        isActionsMenuOpen = false,
                        interactionSource = interactionSource,
                        onReact = { reactClicks++ },
                        onReplyInThread = {},
                        onCopy = {},
                        modifier = Modifier.testTag(HostTag),
                    ) {
                        Card(
                            modifier = Modifier.widthIn(max = 520.dp).wrapContentWidth().testTag(CardTag),
                            onClick = { cardClicks++ },
                        ) {
                            Column(modifier = Modifier.padding(MaterialTheme.spacing.space125)) {
                                Text("hi", style = MaterialTheme.typography.bodyMedium)
                                Text("18:10 16 Dec 2026", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            waitForIdle()
            val hostBefore = onNodeWithTag(HostTag).getBoundsInRoot()
            val cardBefore = onNodeWithTag(CardTag).getBoundsInRoot()

            hovered = true
            waitForIdle()

            val hostAfter = onNodeWithTag(HostTag).getBoundsInRoot()
            val cardAfter = onNodeWithTag(CardTag).getBoundsInRoot()
            val barBounds = onNodeWithTag(FLOATING_HOVER_ACTIONS_TAG).getBoundsInRoot()

            assertEquals(hostBefore, hostAfter, "Row host must not shift on hover")
            assertEquals(cardBefore, cardAfter, "Incoming card must not shift on hover")
            assertTrue(
                barBounds.left >= cardAfter.right,
                "Hover bar (${barBounds.left}) must sit to the right of incoming card (${cardAfter.right}) without overlapping",
            )

            onNodeWithContentDescription("Add reaction").performClick()
            waitForIdle()
            assertEquals(1, reactClicks)
            assertEquals(0, cardClicks)
        }

    @Test
    fun `outgoing bubble places hover bar to the left with zero overlap`() =
        runDesktopComposeUiTest(width = 720, height = 300) {
            setContent {
                GizaTheme {
                    val interactionSource = remember { MutableInteractionSource() }
                    MessageBubbleWithHoverActions(
                        isUserMessage = true,
                        isHovered = true,
                        isActionsMenuOpen = false,
                        interactionSource = interactionSource,
                        onReact = {},
                        onReplyInThread = {},
                        onCopy = {},
                        modifier = Modifier.testTag(HostTag),
                    ) {
                        Card(
                            modifier = Modifier.widthIn(max = 520.dp).wrapContentWidth().testTag(CardTag),
                        ) {
                            Column(modifier = Modifier.padding(MaterialTheme.spacing.space125)) {
                                Text("test desktop", style = MaterialTheme.typography.bodyMedium)
                                Text("18:09 16 Dec 2026", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            waitForIdle()
            val cardBounds = onNodeWithTag(CardTag).getBoundsInRoot()
            val barBounds = onNodeWithTag(FLOATING_HOVER_ACTIONS_TAG).getBoundsInRoot()

            assertTrue(
                barBounds.right <= cardBounds.left,
                "Hover bar (${barBounds.right}) must sit to the left of outgoing card (${cardBounds.left}) without overlapping",
            )
        }

    private companion object {
        const val HostTag = "hover_host"
        const val CardTag = "hover_card"
    }
}
