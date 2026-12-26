package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter

/**
 * Deterministic Compose [Painter] that renders a Jdenticon geometric identicon directly onto
 * the Compose canvas without SVG serialization or external dependencies.
 */
class IdenticonPainter(
    seed: String,
    private val backgroundColor: Color,
    private val padding: Float = DEFAULT_CIRCULAR_PADDING,
) : Painter() {

    companion object {
        /** Leaves margin around the 4x4 square so circular clipping never cuts corner cells. */
        const val DEFAULT_CIRCULAR_PADDING: Float = 0.14f
    }

    internal val spec: IdenticonSpec = buildIdenticonSpec(
        seed = seed,
        isDarkBackground = backgroundColor.luminance() < 0.5f,
    )

    private var painterAlpha: Float = DefaultAlpha
    private var painterColorFilter: ColorFilter? = null
    private var cachedSize: Size = Size.Unspecified
    private var cachedLayers: List<Pair<Color, Path>> = emptyList()

    override val intrinsicSize: Size = Size.Unspecified

    override fun applyAlpha(alpha: Float): Boolean {
        painterAlpha = alpha
        return true
    }

    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean {
        painterColorFilter = colorFilter
        return true
    }

    override fun DrawScope.onDraw() {
        if (size.width <= 0f || size.height <= 0f) return

        drawRect(
            color = backgroundColor,
            alpha = painterAlpha,
            colorFilter = painterColorFilter,
        )

        val layers = layersFor(size)
        for ((color, path) in layers) {
            drawPath(
                path = path,
                color = color,
                alpha = painterAlpha,
                colorFilter = painterColorFilter,
            )
        }
    }

    private fun layersFor(drawSize: Size): List<Pair<Color, Path>> {
        if (cachedSize == drawSize && cachedLayers.isNotEmpty()) {
            return cachedLayers
        }

        val built = ArrayList<Pair<Color, Path>>(3)
        renderIdenticonLayers(
            spec = spec,
            width = drawSize.width,
            height = drawSize.height,
            padding = padding,
        ) { layerColor ->
            val path = Path().apply { fillType = PathFillType.NonZero }
            built.add(layerColor to path)
            PathIdenticonCanvas(path)
        }
        cachedSize = drawSize
        cachedLayers = built
        return built
    }

    private class PathIdenticonCanvas(private val path: Path) : IdenticonCanvas {
        override fun addPolygon(points: List<Offset>) {
            if (points.isEmpty()) return
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) {
                path.lineTo(points[i].x, points[i].y)
            }
            path.close()
        }

        override fun addCircle(topLeft: Offset, diameter: Float, counterClockwise: Boolean) {
            if (diameter <= 0f) return
            val direction = if (counterClockwise) {
                Path.Direction.CounterClockwise
            } else {
                Path.Direction.Clockwise
            }
            path.addOval(
                oval = Rect(offset = topLeft, size = Size(diameter, diameter)),
                direction = direction,
            )
        }
    }
}

@Composable
fun rememberIdenticonPainter(
    seed: String,
    backgroundColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    padding: Float = IdenticonPainter.DEFAULT_CIRCULAR_PADDING,
): IdenticonPainter = remember(seed, backgroundColor, padding) {
    IdenticonPainter(
        seed = seed,
        backgroundColor = backgroundColor,
        padding = padding,
    )
}
