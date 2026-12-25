package mobi.giza.compose.ui.platform

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap
import mobi.giza.compose.nostr.media.ImageHints
import mobi.giza.compose.nostr.media.MediaSanitizer
import mobi.giza.compose.nostr.media.Orientation
import mobi.giza.compose.nostr.media.ThumbHash

// Decoding a picture to describe it needs Compose's image decoder, so this half of ImageHints lives
// beside the screens and reaches the engine through PresentationServices.describeImage
// (docs/giza-library.md, Phase 2).

object ImageHintsOf {
    /**
     * [bytes]' hints when they are a picture this platform decodes, and null otherwise: the file
     * then goes without them, as it would from a client that makes none. Decoded off the main
     * thread, scaled to fit [ThumbHash.MAX_ENCODE_SIDE] with smoothing, and hashed from that.
     */
    suspend fun of(bytes: ByteArray, mediaType: String): ImageHints? {
        if (!mediaType.startsWith("image/")) return null
        return withContext(Dispatchers.Default) {
            try {
                // Skia, on desktop and iOS, turns a JPEG upright as it decodes it; Android's
                // decoder hands over the pixels as stored, so the turn is still to make.
                val orientation = if (decodedImagesAreUpright) 1 else MediaSanitizer.jpegOrientation(bytes)
                hintsOf(bytes.decodeToImageBitmap(), orientation)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Not a picture this platform reads, or one too large to hold: no hints.
                null
            }
        }
    }

    /**
     * [image]'s hints, once turned by [orientation], Exif's 1 to 8: the size and preview of the
     * photo as it is shown, not as it is stored.
     */
    internal fun hintsOf(image: ImageBitmap, orientation: Int = 1): ImageHints? {
        if (image.width <= 0 || image.height <= 0) return null
        val scale = ThumbHash.MAX_ENCODE_SIDE.toFloat() / max(image.width, image.height)
        val small = if (scale >= 1f) {
            image
        } else {
            val width = max(1, (image.width * scale).roundToInt())
            val height = max(1, (image.height * scale).roundToInt())
            ImageBitmap(width, height).also { target ->
                Canvas(target).drawImageRect(
                    image = image,
                    srcSize = IntSize(image.width, image.height),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(width, height),
                    paint = Paint().apply { filterQuality = FilterQuality.High },
                )
            }
        }
        val argb = IntArray(small.width * small.height)
        small.readPixels(argb)
        val rgba = ByteArray(argb.size * 4)
        argb.forEachIndexed { i, pixel ->
            rgba[i * 4] = (pixel shr 16).toByte()
            rgba[i * 4 + 1] = (pixel shr 8).toByte()
            rgba[i * 4 + 2] = pixel.toByte()
            rgba[i * 4 + 3] = (pixel ushr 24).toByte()
        }
        val upright = Orientation.apply(rgba, small.width, small.height, orientation)
        val turned = orientation in 5..8
        return ImageHints(
            dim = if (turned) "${image.height}x${image.width}" else "${image.width}x${image.height}",
            thumbhash = ThumbHash.toText(ThumbHash.encode(upright.width, upright.height, upright.rgba)),
        )
    }
}

/** Whether this platform's image decoder turns a JPEG by its Exif orientation as it decodes it. */
internal expect val decodedImagesAreUpright: Boolean
