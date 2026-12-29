package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlin.time.Instant
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.nostr.ChatReplies
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.scroll_to_bottom
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * The way back to the newest message of a reversed list, shown once the reader has scrolled up,
 * with a count of what arrived since (docs/thread-message-rendering.md, Phase 5). The room's
 * transcript and a thread both use it: in either list, index 0 is the bottom.
 *
 * The count is of [visibleMessages] that were not there when the reader left the bottom and are
 * no older than the newest that was.
 */
@Composable
internal fun JumpToLatest(
    listState: LazyListState,
    visibleMessages: List<LocalChatMessage>,
    modifier: Modifier = Modifier,
) {
    val coroutineScope = rememberCoroutineScope()
    val isScrolledUp by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
        }
    }
    var baselineInitialized by remember { mutableStateOf(false) }
    var baselineMessageIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var baselineNewestCreatedAt by remember { mutableStateOf<Instant?>(null) }
    val unreadWhileScrolledUp by remember(
        visibleMessages,
        isScrolledUp,
        baselineInitialized,
        baselineMessageIds,
        baselineNewestCreatedAt,
    ) {
        derivedStateOf {
            if (!isScrolledUp || !baselineInitialized) {
                0
            } else {
                ChatReplies.countUnreadSinceBaseline(
                    visibleMessages = visibleMessages,
                    baselineMessageIds = baselineMessageIds,
                    baselineNewestCreatedAt = baselineNewestCreatedAt,
                )
            }
        }
    }
    LaunchedEffect(isScrolledUp, visibleMessages) {
        if (!isScrolledUp || !baselineInitialized) {
            baselineMessageIds = visibleMessages.mapTo(mutableSetOf()) { it.chatMessage.id }
            baselineNewestCreatedAt = visibleMessages.maxOfOrNull { it.chatMessage.createdAt }
            baselineInitialized = true
        }
    }

    if (!isScrolledUp) return
    SmallFloatingActionButton(
        onClick = { coroutineScope.launch { listState.animateScrollToItem(0) } },
        modifier = modifier.padding(MaterialTheme.spacing.space150),
    ) {
        if (unreadWhileScrolledUp > 0) {
            BadgedBox(badge = { Badge { Text(text = unreadWhileScrolledUp.toString()) } }) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(Res.string.scroll_to_bottom),
                )
            }
        } else {
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = stringResource(Res.string.scroll_to_bottom),
            )
        }
    }
}
