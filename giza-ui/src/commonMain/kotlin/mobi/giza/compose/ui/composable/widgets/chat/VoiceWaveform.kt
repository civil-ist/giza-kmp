package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import mobi.giza.compose.ui.theme.spacing

/**
 * A voice message's loudness as bars, the part already heard drawn in [playedColor] and the rest
 * in [restColor]: two roles, no alpha. docs/voice-messages.md, D2 and D6.
 *
 * With [onSeek], a tap or a drag moves playback, and a screen reader sees it as a slider it can
 * set; without, it only draws.
 */
@Composable
internal fun VoiceWaveform(
    values: List<Int>,
    progress: Float,
    playedColor: Color,
    restColor: Color,
    modifier: Modifier = Modifier,
    seekLabel: String? = null,
    onSeek: ((Float) -> Unit)? = null,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val bars = values.ifEmpty { List(48) { 0 } }
    var interactive = modifier.fillMaxWidth().height(MaterialTheme.spacing.space400)
    // The caller makes a new lambda each time it recomposes, which playback does ten times a
    // second; keyed on it, a drag would start over under the finger.
    val seek by rememberUpdatedState(onSeek)
    if (onSeek != null) {
        fun fractionAt(x: Float, width: Int): Float {
            val fraction = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
            return if (rtl) 1f - fraction else fraction
        }
        interactive = interactive
            .pointerInput(rtl) { detectTapGestures { seek?.invoke(fractionAt(it.x, size.width)) } }
            .pointerInput(rtl) {
                detectHorizontalDragGestures { change, _ -> seek?.invoke(fractionAt(change.position.x, size.width)) }
            }
            .semantics {
                seekLabel?.let { contentDescription = it }
                progressBarRangeInfo = ProgressBarRangeInfo(progress.coerceIn(0f, 1f), 0f..1f)
                setProgress { target ->
                    onSeek(target.coerceIn(0f, 1f))
                    true
                }
            }
    }
    val gapBetweenBars = MaterialTheme.spacing.space25
    Canvas(modifier = interactive) {
        val gap = gapBetweenBars.toPx()
        val count = bars.size
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1f)
        val minHeight = barWidth.coerceAtMost(size.height)
        val playedUpTo = progress.coerceIn(0f, 1f) * count
        bars.forEachIndexed { index, value ->
            val height = (value.coerceIn(0, 100) / 100f * size.height).coerceAtLeast(minHeight)
            val slot = if (rtl) count - 1 - index else index
            val x = slot * (barWidth + gap)
            drawRoundRect(
                color = if (index < playedUpTo) playedColor else restColor,
                topLeft = Offset(x, (size.height - height) / 2f),
                size = Size(barWidth, height),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}

/** A voice message's length as `m:ss`, the way a clock reads it in every language the app has. */
internal fun formatVoiceDuration(millis: Long): String {
    val seconds = (millis.coerceAtLeast(0) / 1000)
    val minutes = seconds / 60
    val rest = seconds % 60
    return minutes.toString() + ":" + rest.toString().padStart(2, '0')
}
