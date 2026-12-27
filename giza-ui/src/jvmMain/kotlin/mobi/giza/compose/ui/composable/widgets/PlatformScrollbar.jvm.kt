package mobi.giza.compose.ui.composable.widgets

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun VerticalLazyListScrollbar(
    listState: LazyListState,
    modifier: Modifier,
    reverseLayout: Boolean,
) {
    val baseStyle = LocalScrollbarStyle.current
    val colorScheme = MaterialTheme.colorScheme
    VerticalScrollbar(
        adapter = rememberScrollbarAdapter(scrollState = listState),
        modifier = modifier,
        reverseLayout = reverseLayout,
        style = baseStyle.copy(
            unhoverColor = colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
            hoverColor = colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
        ),
    )
}
