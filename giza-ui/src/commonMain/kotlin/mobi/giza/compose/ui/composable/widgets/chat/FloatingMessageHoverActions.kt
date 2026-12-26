package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.add_reaction
import mobi.giza.compose.resources.copy_message
import mobi.giza.compose.resources.reply
import mobi.giza.compose.resources.reply_in_thread
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

internal const val FLOATING_HOVER_ACTIONS_TAG = "floating_hover_actions"

/**
 * Shared floating action pill with 48dp Material 3 IconButton touch targets.
 */
@Composable
private fun FloatingMessageActionPill(
    onReact: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReplyInThread: (() -> Unit)?,
    onCopy: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.testTag(FLOATING_HOVER_ACTIONS_TAG),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 3.dp,
        shadowElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onReact != null) {
                IconButton(onClick = onReact) {
                    Icon(
                        imageVector = Icons.Outlined.AddReaction,
                        contentDescription = stringResource(Res.string.add_reaction),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (onReply != null) {
                IconButton(onClick = onReply) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Reply,
                        contentDescription = stringResource(Res.string.reply),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (onReplyInThread != null) {
                IconButton(onClick = onReplyInThread) {
                    Icon(
                        imageVector = Icons.Outlined.Forum,
                        contentDescription = stringResource(Res.string.reply_in_thread),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (onCopy != null) {
                IconButton(onClick = onCopy) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = stringResource(Res.string.copy_message),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * Full-width hoverable message row that places the hover action pill BESIDE the message
 * bubble whenever horizontal gutter space permits, with zero layout shift and zero overlap
 * on short/medium bubbles. Falls back to the outer top corner only on wide bubbles that fill
 * the row.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MessageBubbleWithHoverActions(
    isUserMessage: Boolean,
    isHovered: Boolean,
    isActionsMenuOpen: Boolean,
    interactionSource: MutableInteractionSource,
    onReact: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onReplyInThread: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    bubbleContent: @Composable BoxScope.() -> Unit,
) {
    val hasActions = onReact != null || onReply != null || onReplyInThread != null || onCopy != null
    val visible = hasActions && isHovered && !isActionsMenuOpen
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val gap = MaterialTheme.spacing.space75
    val singleLineSlack = MaterialTheme.spacing.space200
    val rowTint = if (hasActions && isHovered) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
    } else {
        Color.Transparent
    }

    Layout(
        contents = listOf(
            { Box(content = bubbleContent) },
            {
                AnimatedVisibility(
                    visible = visible,
                    enter = fadeIn(effects),
                    exit = fadeOut(effects),
                ) {
                    FloatingMessageActionPill(
                        onReact = onReact,
                        onReply = onReply,
                        onReplyInThread = onReplyInThread,
                        onCopy = onCopy,
                    )
                }
            },
        ),
        modifier = modifier
            .fillMaxWidth()
            .background(rowTint, MaterialTheme.shapes.medium)
            .hoverable(interactionSource),
    ) { (bubbleMeasurables, barMeasurables), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val bubblePlaceable = bubbleMeasurables.first().measure(loose)
        val barPlaceable = barMeasurables.firstOrNull()?.measure(loose)
        val rowWidth = constraints.maxWidth.coerceAtLeast(bubblePlaceable.width)
        val bubbleH = bubblePlaceable.height
        val bubbleX = if (isUserMessage) (rowWidth - bubblePlaceable.width).coerceAtLeast(0) else 0
        val gapPx = gap.roundToPx()
        val slackPx = singleLineSlack.roundToPx()

        layout(rowWidth, bubbleH) {
            bubblePlaceable.placeRelative(x = bubbleX, y = 0)
            if (barPlaceable != null && barPlaceable.width > 0 && barPlaceable.height > 0) {
                val barW = barPlaceable.width
                val barH = barPlaceable.height
                val besideX = if (isUserMessage) {
                    bubbleX - gapPx - barW
                } else {
                    bubbleX + bubblePlaceable.width + gapPx
                }
                val fitsBeside = if (isUserMessage) besideX >= 0 else besideX + barW <= rowWidth
                val barX = if (fitsBeside) {
                    besideX
                } else if (isUserMessage) {
                    0
                } else {
                    (rowWidth - barW).coerceAtLeast(0)
                }
                val barY = if (fitsBeside && bubbleH <= barH + slackPx) {
                    ((bubbleH - barH) / 2).coerceAtLeast(0)
                } else {
                    0
                }
                barPlaceable.placeRelative(x = barX, y = barY)
            }
        }
    }
}

/**
 * Zero-layout-shift hover action pill overlaid on a full-width card (e.g. thread panel cards).
 *
 * Uses [BoxScope.matchParentSize] so toggling [visible] never changes the host
 * card's measured width or height, while preserving full 48dp Material 3 touch
 * targets for each action button.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BoxScope.FloatingMessageHoverActions(
    visible: Boolean,
    alignment: Alignment,
    onReact: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onReplyInThread: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val hasActions = onReact != null || onReply != null || onReplyInThread != null || onCopy != null
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()

    Box(
        modifier = modifier
            .matchParentSize()
            .padding(MaterialTheme.spacing.space50),
        contentAlignment = alignment,
    ) {
        AnimatedVisibility(
            visible = visible && hasActions,
            enter = fadeIn(effects),
            exit = fadeOut(effects),
        ) {
            FloatingMessageActionPill(
                onReact = onReact,
                onReply = onReply,
                onReplyInThread = onReplyInThread,
                onCopy = onCopy,
                modifier = Modifier.wrapContentSize(align = alignment, unbounded = true),
            )
        }
    }
}
