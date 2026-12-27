package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IdenticonGeneratorTest {

    private class RecordingCanvas : IdenticonCanvas {
        val polygons = mutableListOf<List<Offset>>()
        val circles = mutableListOf<Triple<Offset, Float, Boolean>>()

        override fun addPolygon(points: List<Offset>) {
            polygons += points
        }

        override fun addCircle(topLeft: Offset, diameter: Float, counterClockwise: Boolean) {
            circles += Triple(topLeft, diameter, counterClockwise)
        }
    }

    @Test
    fun `normalize keeps valid hex strings and SHA-256 hashes non-hex or short seeds`() {
        val pubkeyUpper = "3BF0C63FCB93463407AF97A5E5EE64FA883D107EF9E558472C4EB9AAAEFA459D"
        assertEquals(pubkeyUpper.lowercase(), IdenticonHash.normalize(pubkeyUpper))
        assertEquals("0123456789a", IdenticonHash.normalize("0123456789A"))

        val hashedEmpty = IdenticonHash.normalize("")
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hashedEmpty)
        assertEquals(hashedEmpty, IdenticonHash.normalize(""))

        val hashedTenCharHex = IdenticonHash.normalize("0123456789")
        assertEquals(64, hashedTenCharHex.length)
        assertNotEquals("0123456789", hashedTenCharHex)

        val hashedShort = IdenticonHash.normalize("deadbeef")
        assertEquals(64, hashedShort.length)
        assertNotEquals("deadbeef", hashedShort)

        val hashedAlice = IdenticonHash.normalize("Alice")
        assertEquals(64, hashedAlice.length)
        assertEquals(hashedAlice, IdenticonHash.normalize("Alice"))

        val hashedNpub = IdenticonHash.normalize("npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6")
        assertEquals(64, hashedNpub.length)
        assertNotEquals(hashedAlice, hashedNpub)
    }

    @Test
    fun `buildIdenticonSpec is deterministic and avoids conflicting color pairs`() {
        val pubkeyA = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        val pubkeyB = "82341f882b6eabcd2ba7f1ef90aad961cf074af15b9ef44a09f9d2a8fbfbe6a2"

        assertEquals(
            buildIdenticonSpec(pubkeyA, isDarkBackground = false),
            buildIdenticonSpec(pubkeyA, isDarkBackground = false),
        )
        assertNotEquals(
            buildIdenticonSpec(pubkeyA, isDarkBackground = false),
            buildIdenticonSpec(pubkeyB, isDarkBackground = false),
        )

        val lightPalette = IdenticonPalette.forHash(pubkeyA, isDarkBackground = false)
        val darkPalette = IdenticonPalette.forHash(pubkeyA, isDarkBackground = true)
        assertTrue(darkPalette.darkGray.luminance() > lightPalette.darkGray.luminance())
        assertTrue(darkPalette.midColor.luminance() > lightPalette.midColor.luminance())
        assertTrue(darkPalette.lightColor.luminance() > lightPalette.lightColor.luminance())

        // Sweep hashes that force (0,4), (4,0), (2,3), and (3,2) color conflicts at indices 8..10.
        for (a in 0..4) {
            for (b in 0..4) {
                for (c in 0..4) {
                    val hash = "01234567" + a.toString(16) + b.toString(16) + c.toString(16) + "0".repeat(53)
                    val palette = IdenticonPalette.forHash(hash, isDarkBackground = false)
                    val spec = buildIdenticonSpec(hash, isDarkBackground = false)
                    assertEquals(3, spec.layerColors.size)
                    val hasDarkPair = palette.darkGray in spec.layerColors && palette.darkColor in spec.layerColors
                    val hasLightPair = palette.lightGray in spec.layerColors && palette.lightColor in spec.layerColors
                    assertFalse(hasDarkPair, "Conflicting dark gray/color pair for $hash")
                    assertFalse(hasLightPair, "Conflicting light gray/color pair for $hash")
                }
            }
        }
    }

    @Test
    fun `renderIdenticonLayers guards degenerate sizes and keeps all 18 shapes in bounds`() {
        val sampleSpec = buildIdenticonSpec("3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d", isDarkBackground = false)

        val zeroTargets = mutableListOf<RecordingCanvas>()
        renderIdenticonLayers(sampleSpec, width = 0f, height = 100f, padding = 0.14f) {
            RecordingCanvas().also { zeroTargets += it }
        }
        renderIdenticonLayers(sampleSpec, width = 100f, height = -5f, padding = 0.14f) {
            RecordingCanvas().also { zeroTargets += it }
        }
        renderIdenticonLayers(sampleSpec, width = Float.NaN, height = 100f, padding = 0.14f) {
            RecordingCanvas().also { zeroTargets += it }
        }
        renderIdenticonLayers(sampleSpec, width = Float.POSITIVE_INFINITY, height = 100f, padding = 0.14f) {
            RecordingCanvas().also { zeroTargets += it }
        }
        assertTrue(zeroTargets.isEmpty())

        val nanPaddingTargets = mutableListOf<RecordingCanvas>()
        renderIdenticonLayers(sampleSpec, width = 128f, height = 128f, padding = Float.NaN) {
            RecordingCanvas().also { nanPaddingTargets += it }
        }
        assertEquals(3, nanPaddingTargets.size)
        for (canvas in nanPaddingTargets) {
            for (poly in canvas.polygons) {
                for (pt in poly) {
                    assertTrue(pt.x in 0f..128f && pt.y in 0f..128f, "NaN padding produced out-of-bounds vertex $pt")
                }
            }
        }

        val width = 128f
        val height = 128f
        for (centerIdx in 0 until CENTER_SHAPE_COUNT) {
            for (outerIdx in 0 until OUTER_SHAPE_COUNT) {
                val hash = buildString {
                    append('0')
                    append(centerIdx.toString(16))
                    append(outerIdx.toString(16))
                    append((centerIdx + outerIdx).mod(4).toString(16))
                    append(((outerIdx + 1) % OUTER_SHAPE_COUNT).toString(16))
                    append(centerIdx.mod(4).toString(16))
                    append("6789abcdef".repeat(6).take(58))
                }
                val spec = buildIdenticonSpec(hash, isDarkBackground = false)
                assertEquals(centerIdx, spec.centerShapeIndex)
                assertEquals(outerIdx, spec.sideShapeIndex)

                val targets = mutableListOf<Pair<Color, RecordingCanvas>>()
                renderIdenticonLayers(spec, width = width, height = height, padding = IdenticonPainter.DEFAULT_CIRCULAR_PADDING) { color ->
                    RecordingCanvas().also { targets += color to it }
                }
                assertEquals(3, targets.size)

                val totalPrimitives = targets.sumOf { it.second.polygons.size + it.second.circles.size }
                assertTrue(totalPrimitives > 0, "Expected shapes for center=$centerIdx outer=$outerIdx")

                for ((_, canvas) in targets) {
                    for (poly in canvas.polygons) {
                        assertTrue(poly.size >= 3)
                        for (pt in poly) {
                            assertTrue(pt.x in 0f..width, "Polygon x=${pt.x} out of bounds for center=$centerIdx")
                            assertTrue(pt.y in 0f..height, "Polygon y=${pt.y} out of bounds for center=$centerIdx")
                        }
                    }
                    for ((topLeft, diameter, _) in canvas.circles) {
                        assertTrue(diameter > 0f)
                        assertTrue(topLeft.x >= 0f && topLeft.x + diameter <= width + 0.01f)
                        assertTrue(topLeft.y >= 0f && topLeft.y + diameter <= height + 0.01f)
                    }
                }
            }
        }
    }
}
