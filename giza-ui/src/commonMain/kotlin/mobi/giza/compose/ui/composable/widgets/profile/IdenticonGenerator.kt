/*
 * Jdenticon geometric identicon generator ported to pure Kotlin Multiplatform + Compose.
 *
 * Adapted from Jdenticon (https://github.com/dmester/jdenticon) and
 * jdenticon-kotlin (https://github.com/WycliffeAssociates/jdenticon-kotlin),
 * both licensed under the MIT License:
 *
 * Copyright (c) 2014-2024 Daniel Mester
 * Copyright (c) 2018 Wycliffe Associates
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 */

package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import com.vitorpamplona.crypto.sha2.sha256
import mobi.giza.compose.extensions.toHex
import kotlin.math.floor
import kotlin.math.min

internal object IdenticonHash {
    // Jdenticon requires at least 11 hexadecimal characters (indices 0..10 and last 7).
    private val VALID_HEX_REGEX = Regex("^[0-9a-fA-F]{11,}$")

    /**
     * Returns a normalized lowercase hexadecimal string of at least 11 characters.
     *
     * 64-char Nostr hex public keys take the direct-hex fast path matching upstream Jdenticon
     * byte-for-byte; any non-hex or shorter seed (such as an empty string or `npub`) is
     * deterministically hashed with SHA-256.
     */
    fun normalize(seed: String): String {
        return if (VALID_HEX_REGEX.matches(seed)) {
            seed.lowercase()
        } else {
            sha256(seed.encodeToByteArray()).toHex()
        }
    }
}

internal data class IdenticonPalette(
    val darkGray: Color,
    val midColor: Color,
    val lightGray: Color,
    val lightColor: Color,
    val darkColor: Color,
) {
    fun asList(): List<Color> = listOf(darkGray, midColor, lightGray, lightColor, darkColor)

    companion object {
        // Perceived middle-lightness correctors across the 6 hue sectors (wrapping 0 == 6).
        private val HUE_LIGHTNESS_CORRECTORS = floatArrayOf(0.55f, 0.50f, 0.50f, 0.46f, 0.60f, 0.55f, 0.55f)

        fun forHash(hash: String, isDarkBackground: Boolean): IdenticonPalette {
            val hueTurns = hash.substring(hash.length - 7).toInt(16).toFloat() / 0x0fffffff.toFloat()
            val hueDegrees = (hueTurns * 360f) % 360f

            val saturation: Float
            val colorMin: Float
            val colorMax: Float
            val grayMin: Float
            val grayMax: Float

            if (isDarkBackground) {
                saturation = 0.56f
                colorMin = 0.48f
                colorMax = 0.82f
                grayMin = 0.42f
                grayMax = 0.82f
            } else {
                saturation = 0.52f
                colorMin = 0.38f
                colorMax = 0.72f
                grayMin = 0.26f
                grayMax = 0.66f
            }

            val midColorLightness = colorMin + 0.5f * (colorMax - colorMin)

            return IdenticonPalette(
                darkGray = Color.hsl(hue = 0f, saturation = 0f, lightness = grayMin.coerceIn(0f, 1f)),
                midColor = correctedHsl(hueTurns, hueDegrees, saturation, midColorLightness),
                lightGray = Color.hsl(hue = 0f, saturation = 0f, lightness = grayMax.coerceIn(0f, 1f)),
                lightColor = correctedHsl(hueTurns, hueDegrees, saturation, colorMax),
                darkColor = correctedHsl(hueTurns, hueDegrees, saturation, colorMin),
            )
        }

        private fun correctedHsl(
            hueTurns: Float,
            hueDegrees: Float,
            saturation: Float,
            lightness: Float,
        ): Color {
            val correctorIdx = floor(hueTurns * 6f + 0.5f).toInt().coerceIn(0, HUE_LIGHTNESS_CORRECTORS.lastIndex)
            val corrector = HUE_LIGHTNESS_CORRECTORS[correctorIdx]
            val adjusted = if (lightness < 0.5f) {
                lightness * corrector * 2f
            } else {
                corrector + (lightness - 0.5f) * (1f - corrector) * 2f
            }
            return Color.hsl(
                hue = hueDegrees.coerceIn(0f, 359.999f),
                saturation = saturation.coerceIn(0f, 1f),
                lightness = adjusted.coerceIn(0f, 1f),
            )
        }
    }
}

internal data class IdenticonSpec(
    val hash: String,
    val layerColors: List<Color>,
    val sideShapeIndex: Int,
    val sideRotation: Int,
    val cornerShapeIndex: Int,
    val cornerRotation: Int,
    val centerShapeIndex: Int,
)

internal fun buildIdenticonSpec(seed: String, isDarkBackground: Boolean): IdenticonSpec {
    val hash = IdenticonHash.normalize(seed)
    val availableColors = IdenticonPalette.forHash(hash, isDarkBackground).asList()

    val selectedColorIndexes = ArrayList<Int>(3)
    for (i in 0 until 3) {
        var index = hash[8 + i].digitToInt(16) % availableColors.size
        // Disallow dark-gray + dark-color (0, 4) and light-gray + light-color (2, 3) pairs.
        if (hasConflictingColor(index, selectedColorIndexes, 0, 4) ||
            hasConflictingColor(index, selectedColorIndexes, 2, 3)
        ) {
            index = 1
        }
        selectedColorIndexes.add(index)
    }

    return IdenticonSpec(
        hash = hash,
        layerColors = selectedColorIndexes.map { availableColors[it] },
        sideShapeIndex = hash[2].digitToInt(16) % OUTER_SHAPE_COUNT,
        sideRotation = hash[3].digitToInt(16),
        cornerShapeIndex = hash[4].digitToInt(16) % OUTER_SHAPE_COUNT,
        cornerRotation = hash[5].digitToInt(16),
        centerShapeIndex = hash[1].digitToInt(16) % CENTER_SHAPE_COUNT,
    )
}

private fun hasConflictingColor(candidate: Int, selected: List<Int>, first: Int, second: Int): Boolean {
    return (candidate == first || candidate == second) && (first in selected || second in selected)
}

internal interface IdenticonCanvas {
    fun addPolygon(points: List<Offset>)
    fun addCircle(topLeft: Offset, diameter: Float, counterClockwise: Boolean)
}

internal class IdenticonTransform(
    private val x: Float,
    private val y: Float,
    private val size: Float,
    rotation: Int,
) {
    private val rotationQuadrant: Int = ((rotation % 4) + 4) % 4

    fun transformPoint(px: Float, py: Float, w: Float = 0f, h: Float = 0f): Offset {
        val right = x + size
        val bottom = y + size
        return when (rotationQuadrant) {
            1 -> Offset(right - py - h, y + px)
            2 -> Offset(right - px - w, bottom - py - h)
            3 -> Offset(x + py, bottom - px - w)
            else -> Offset(x + px, y + py)
        }
    }

    companion object {
        val NONE = IdenticonTransform(0f, 0f, 0f, 0)
    }
}

internal class IdenticonGraphics(private val target: IdenticonCanvas) {
    var transform: IdenticonTransform = IdenticonTransform.NONE

    fun addPolygon(points: List<Offset>, invert: Boolean = false) {
        val transformed = ArrayList<Offset>(points.size)
        if (!invert) {
            for (i in points.indices) {
                transformed.add(transform.transformPoint(points[i].x, points[i].y))
            }
        } else {
            for (i in points.indices.reversed()) {
                transformed.add(transform.transformPoint(points[i].x, points[i].y))
            }
        }
        target.addPolygon(transformed)
    }

    fun addCircle(x: Float, y: Float, size: Float, invert: Boolean = false) {
        val topLeft = transform.transformPoint(x, y, size, size)
        target.addCircle(topLeft, size, invert)
    }

    fun addRectangle(x: Float, y: Float, w: Float, h: Float, invert: Boolean = false) {
        addPolygon(
            listOf(
                Offset(x, y),
                Offset(x + w, y),
                Offset(x + w, y + h),
                Offset(x, y + h),
            ),
            invert,
        )
    }

    fun addTriangle(x: Float, y: Float, w: Float, h: Float, rotation: Int, invert: Boolean = false) {
        val points = arrayListOf(
            Offset(x + w, y),
            Offset(x + w, y + h),
            Offset(x, y + h),
            Offset(x, y),
        )
        points.removeAt(((rotation % 4) + 4) % 4)
        addPolygon(points, invert)
    }

    fun addRhombus(x: Float, y: Float, w: Float, h: Float, invert: Boolean = false) {
        addPolygon(
            listOf(
                Offset(x + w / 2f, y),
                Offset(x + w, y + h / 2f),
                Offset(x + w / 2f, y + h),
                Offset(x, y + h / 2f),
            ),
            invert,
        )
    }
}

private typealias IdenticonShape = (graphics: IdenticonGraphics, cell: Float, index: Int) -> Unit

private val CENTER_SHAPES: List<IdenticonShape> = listOf(
    { g, cell, _ ->
        val k = cell * 0.42f
        g.addPolygon(
            listOf(
                Offset(0f, 0f),
                Offset(cell, 0f),
                Offset(cell, cell - k * 2f),
                Offset(cell - k, cell),
                Offset(0f, cell),
            ),
        )
    },
    { g, cell, _ ->
        val w = floor(cell * 0.5f)
        val h = floor(cell * 0.8f)
        g.addTriangle(cell - w, 0f, w, h, 2)
    },
    { g, cell, _ ->
        val s = floor(cell / 3f)
        g.addRectangle(s, s, cell - s, cell - s)
    },
    { g, cell, _ ->
        var inner = cell * 0.1f
        inner = when {
            inner > 1f -> floor(inner)
            inner > 0.5f -> 1f
            else -> inner
        }
        val outer = when {
            cell < 6f -> 1f
            cell < 8f -> 2f
            else -> floor(cell * 0.25f)
        }
        g.addRectangle(outer, outer, cell - inner - outer, cell - inner - outer)
    },
    { g, cell, _ ->
        val m = floor(cell * 0.15f)
        val s = floor(cell * 0.5f)
        g.addCircle(cell - s - m, cell - s - m, s)
    },
    { g, cell, _ ->
        val inner = cell * 0.1f
        val alignedOuter = floor(inner * 4f)
        g.addRectangle(0f, 0f, cell, cell)
        g.addPolygon(
            listOf(
                Offset(alignedOuter, alignedOuter),
                Offset(cell - inner, alignedOuter),
                Offset(alignedOuter + (cell - alignedOuter - inner) / 2f, cell - inner),
            ),
            invert = true,
        )
    },
    { g, cell, _ ->
        g.addPolygon(
            listOf(
                Offset(0f, 0f),
                Offset(cell, 0f),
                Offset(cell, cell * 0.7f),
                Offset(cell * 0.4f, cell * 0.4f),
                Offset(cell * 0.7f, cell),
                Offset(0f, cell),
            ),
        )
    },
    { g, cell, _ ->
        g.addTriangle(cell / 2f, cell / 2f, cell / 2f, cell / 2f, 3)
    },
    { g, cell, _ ->
        g.addRectangle(0f, 0f, cell, cell / 2f)
        g.addRectangle(0f, cell / 2f, cell / 2f, cell / 2f)
        g.addTriangle(cell / 2f, cell / 2f, cell / 2f, cell / 2f, 1)
    },
    { g, cell, _ ->
        var inner = cell * 0.14f
        inner = if (cell < 8f) inner else floor(inner)
        val outer = when {
            cell < 4f -> 1f
            cell < 6f -> 2f
            else -> floor(cell * 0.35f)
        }
        g.addRectangle(0f, 0f, cell, cell)
        g.addRectangle(outer, outer, cell - outer - inner, cell - outer - inner, invert = true)
    },
    { g, cell, _ ->
        val inner = cell * 0.12f
        val outer = inner * 3f
        g.addRectangle(0f, 0f, cell, cell)
        g.addCircle(outer, outer, cell - inner - outer, invert = true)
    },
    { g, cell, _ ->
        g.addTriangle(cell / 2f, cell / 2f, cell / 2f, cell / 2f, 3)
    },
    { g, cell, _ ->
        val m = cell * 0.25f
        g.addRectangle(0f, 0f, cell, cell)
        g.addRhombus(m, m, cell - m, cell - m, invert = true)
    },
    { g, cell, index ->
        val m = cell * 0.4f
        val s = cell * 1.2f
        if (index == 0) {
            g.addCircle(m, m, s)
        }
    },
)

private val OUTER_SHAPES: List<IdenticonShape> = listOf(
    { g, cell, _ -> g.addTriangle(0f, 0f, cell, cell, 0) },
    { g, cell, _ -> g.addTriangle(0f, cell / 2f, cell, cell / 2f, 0) },
    { g, cell, _ -> g.addRhombus(0f, 0f, cell, cell) },
    { g, cell, _ ->
        val m = cell / 6f
        g.addCircle(m, m, cell - 2f * m)
    },
)

internal val CENTER_SHAPE_COUNT: Int = CENTER_SHAPES.size
internal val OUTER_SHAPE_COUNT: Int = OUTER_SHAPES.size

private val SIDE_POSITIONS: Array<IntArray> = arrayOf(
    intArrayOf(1, 0),
    intArrayOf(2, 0),
    intArrayOf(2, 3),
    intArrayOf(1, 3),
    intArrayOf(0, 1),
    intArrayOf(3, 1),
    intArrayOf(3, 2),
    intArrayOf(0, 2),
)

private val CORNER_POSITIONS: Array<IntArray> = arrayOf(
    intArrayOf(0, 0),
    intArrayOf(3, 0),
    intArrayOf(3, 3),
    intArrayOf(0, 3),
)

private val CENTER_POSITIONS: Array<IntArray> = arrayOf(
    intArrayOf(1, 1),
    intArrayOf(2, 1),
    intArrayOf(2, 2),
    intArrayOf(1, 2),
)

internal fun renderIdenticonLayers(
    spec: IdenticonSpec,
    width: Float,
    height: Float,
    padding: Float,
    createTarget: (Color) -> IdenticonCanvas,
) {
    if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return

    val minDim = min(width, height)
    val clampedPadding = if (padding.isFinite()) padding.coerceIn(0f, 0.45f) else 0f
    val paddingPx = floor(minDim * clampedPadding)
    val innerSize = minDim - paddingPx * 2f
    val cell = if (innerSize >= 4f) floor(innerSize / 4f) else innerSize / 4f
    val originX = floor((width - cell * 4f) / 2f)
    val originY = floor((height - cell * 4f) / 2f)

    renderShapeLayer(
        color = spec.layerColors[0],
        shape = OUTER_SHAPES[spec.sideShapeIndex],
        startRotation = spec.sideRotation,
        positions = SIDE_POSITIONS,
        originX = originX,
        originY = originY,
        cell = cell,
        createTarget = createTarget,
    )
    renderShapeLayer(
        color = spec.layerColors[1],
        shape = OUTER_SHAPES[spec.cornerShapeIndex],
        startRotation = spec.cornerRotation,
        positions = CORNER_POSITIONS,
        originX = originX,
        originY = originY,
        cell = cell,
        createTarget = createTarget,
    )
    renderShapeLayer(
        color = spec.layerColors[2],
        shape = CENTER_SHAPES[spec.centerShapeIndex],
        startRotation = 0,
        positions = CENTER_POSITIONS,
        originX = originX,
        originY = originY,
        cell = cell,
        createTarget = createTarget,
    )
}

private fun renderShapeLayer(
    color: Color,
    shape: IdenticonShape,
    startRotation: Int,
    positions: Array<IntArray>,
    originX: Float,
    originY: Float,
    cell: Float,
    createTarget: (Color) -> IdenticonCanvas,
) {
    val graphics = IdenticonGraphics(createTarget(color))
    for (i in positions.indices) {
        val pos = positions[i]
        graphics.transform = IdenticonTransform(
            x = originX + pos[0] * cell,
            y = originY + pos[1] * cell,
            size = cell,
            rotation = (startRotation + i) % 4,
        )
        shape(graphics, cell, i)
    }
}
