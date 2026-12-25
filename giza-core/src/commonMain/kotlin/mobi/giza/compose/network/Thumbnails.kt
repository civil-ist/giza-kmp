package mobi.giza.compose.network

import mobi.giza.compose.nostr.LinkPreviews

/**
 * Turns a page's image into the thumbnail a link preview carries: JPEG, at most
 * [LinkPreviews.SENDER_MAX_IMAGE_EDGE] on the long side and [LinkPreviews.MAX_IMAGE_BYTES] in
 * all. Re-encoding even an image that is already small is what strips its EXIF and anything
 * else the site embedded. docs/link-previews.md, D4.
 */
fun interface ThumbnailEncoder {
    /** The thumbnail of [bytes], or null if they are not an image this platform can safely decode. */
    fun encode(bytes: ByteArray): LinkPreviews.Image?
}

internal object Thumbnails {
    /** An image larger than this on a side, or in all, is refused before it is decoded. */
    const val MAX_SOURCE_EDGE = 8_192
    const val MAX_SOURCE_PIXELS = 40_000_000L

    /** JPEG qualities tried in turn until the thumbnail fits. */
    val QUALITIES = listOf(80, 70, 60, 50, 40, 30)

    /** After the lowest quality, the edge shrinks by this much and the qualities are tried again. */
    const val SHRINK_STEP = 0.75
    const val MAX_SHRINKS = 5 // 600 px down to about 140 px

    fun isDecodable(width: Int, height: Int): Boolean =
        width in 1..MAX_SOURCE_EDGE && height in 1..MAX_SOURCE_EDGE &&
            width.toLong() * height.toLong() <= MAX_SOURCE_PIXELS

    /** [width] x [height] scaled to fit [maxEdge] on the long side, never scaled up. */
    fun fit(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    /**
     * The first encoding of the source that fits [maxBytes]: each quality at full size, then
     * the same at a smaller edge. [render] draws the source at a size and encodes it at a quality.
     */
    fun encodeWithin(
        width: Int,
        height: Int,
        maxEdge: Int = LinkPreviews.SENDER_MAX_IMAGE_EDGE,
        maxBytes: Int = LinkPreviews.MAX_IMAGE_BYTES,
        render: (targetWidth: Int, targetHeight: Int, quality: Int) -> ByteArray?,
    ): LinkPreviews.Image? {
        var edge = maxEdge
        repeat(MAX_SHRINKS + 1) {
            val (w, h) = fit(width, height, edge)
            for (quality in QUALITIES) {
                val bytes = render(w, h, quality) ?: return null
                if (bytes.size <= maxBytes) return LinkPreviews.Image("image/jpeg", bytes, w, h)
            }
            edge = (edge * SHRINK_STEP).toInt()
        }
        return null
    }
}

/** This platform's encoder. iOS has none yet: it cannot fetch a page to preview (D8, Phase 7). */
internal expect fun platformThumbnailEncoder(): ThumbnailEncoder
