package mobi.giza.compose.network

import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/**
 * Skia, which Compose for desktop already ships. The codec reads the size without decoding, so
 * an image declaring a huge canvas is refused before any pixel memory is taken.
 */
internal actual fun platformThumbnailEncoder(): ThumbnailEncoder = ThumbnailEncoder { bytes ->
    runCatching {
        val (width, height) = Codec.makeFromData(Data.makeFromBytes(bytes)).use { it.width to it.height }
        if (!Thumbnails.isDecodable(width, height)) return@runCatching null
        Image.makeFromEncoded(bytes).use { source ->
            Thumbnails.encodeWithin(source.width, source.height) { w, h, quality ->
                Surface.makeRasterN32Premul(w, h).use { surface ->
                    // JPEG has no alpha: a transparent logo is drawn over white, not black.
                    surface.canvas.clear(OPAQUE_WHITE)
                    surface.canvas.drawImageRect(
                        source,
                        Rect.makeWH(source.width.toFloat(), source.height.toFloat()),
                        Rect.makeWH(w.toFloat(), h.toFloat()),
                        FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
                        null,
                        true,
                    )
                    surface.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.JPEG, quality)?.bytes }
                }
            }
        }
    }.getOrNull()
}

private const val OPAQUE_WHITE = -0x1 // 0xFFFFFFFF, ARGB
