package mobi.giza.compose.ui.composable.widgets

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Renders a platform-appropriate vertical scrollbar for a [LazyListState]:
 * a visible interactive scrollbar on JVM Desktop, and a no-op on touch platforms.
 */
@Composable
expect fun VerticalLazyListScrollbar(
    listState: LazyListState,
    modifier: Modifier = Modifier,
)
