package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.copy_message
import mobi.giza.compose.resources.reply_in_thread
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Zero-layout-shift hover action pill overlaid on a chat message card.
 *
 * Uses [BoxScope.matchParentSize] so toggling [visible] never changes the host
 * bubble's measured width or height, while preserving full 48dp Material 3 touch
 * targets for each action button. Place `.hoverable(...)` on an ancestor [Box]
 * that wraps both the message card and this overlay so moving the pointer onto
 * the pill keeps the hover state active without flicker.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BoxScope.FloatingMessageHoverActions(
    visible: Boolean,
    alignment: Alignment,
    onReplyInThread: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val hasActions = onReplyInThread != null || onCopy != null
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
            Surface(
                modifier = Modifier.wrapContentSize(align = alignment, unbounded = true),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                tonalElevation = 3.dp,
                shadowElevation = 2.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onReplyInThread != null) {
                        IconButton(onClick = onReplyInThread) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Reply,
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
    }
}
