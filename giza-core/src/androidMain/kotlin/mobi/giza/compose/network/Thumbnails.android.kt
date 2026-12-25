package mobi.giza.compose.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

/**
 * `BitmapFactory` with the bounds read first and the decode sampled down by a power of two, so
 * a large photograph never occupies its full size in memory.
 */
internal actual fun platformThumbnailEncoder(): ThumbnailEncoder = ThumbnailEncoder { bytes ->
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (!Thumbnails.isDecodable(width, height)) return@runCatching null

        var sample = 1
        val target = mobi.giza.compose.nostr.LinkPreviews.SENDER_MAX_IMAGE_EDGE
        while (maxOf(width, height) / (sample * 2) >= target) sample *= 2
        val source = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return@runCatching null
        try {
            Thumbnails.encodeWithin(source.width, source.height) { w, h, quality ->
                val scaled = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                try {
                    // JPEG has no alpha: a transparent logo is drawn over white, not black.
                    val canvas = Canvas(scaled)
                    canvas.drawColor(OPAQUE_WHITE)
                    canvas.drawBitmap(
                        source,
                        Rect(0, 0, source.width, source.height),
                        Rect(0, 0, w, h),
                        Paint(Paint.FILTER_BITMAP_FLAG),
                    )
                    ByteArrayOutputStream().use { out ->
                        if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) null else out.toByteArray()
                    }
                } finally {
                    scaled.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }.getOrNull()
}

private const val OPAQUE_WHITE = -0x1 // 0xFFFFFFFF, ARGB
