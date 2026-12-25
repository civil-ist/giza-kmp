package mobi.giza.compose.nostr.media

/**
 * What a picture says about itself before it is fetched: `dim`, its size, and `thumbhash`, the
 * blurred preview a receiver draws meanwhile. docs/p2p-media-webtorrent.md, D13.
 */
data class ImageHints(val dim: String, val thumbhash: String)

/** Exif's eight orientations, applied to RGBA pixels: what turns the stored image into the one shown. */
object Orientation {
    class Pixels(val width: Int, val height: Int, val rgba: ByteArray)

    /**
     * [rgba], [width] by [height], turned by [orientation]: 2 mirrored, 3 turned half round, 4
     * flipped, 5 transposed, 6 turned a quarter clockwise, 7 transversed, 8 a quarter anticlockwise.
     * 5 to 8 swap the sides. Anything else is left as it is.
     */
    fun apply(rgba: ByteArray, width: Int, height: Int, orientation: Int): Pixels {
        if (orientation !in 2..8) return Pixels(width, height, rgba)
        val swaps = orientation >= 5
        val outW = if (swaps) height else width
        val outH = if (swaps) width else height
        val out = ByteArray(rgba.size)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val (sx, sy) = when (orientation) {
                    2 -> (width - 1 - x) to y
                    3 -> (width - 1 - x) to (height - 1 - y)
                    4 -> x to (height - 1 - y)
                    5 -> y to x
                    6 -> y to (height - 1 - x)
                    7 -> (width - 1 - y) to (height - 1 - x)
                    else -> (width - 1 - y) to x
                }
                rgba.copyInto(out, (y * outW + x) * 4, (sy * width + sx) * 4, (sy * width + sx) * 4 + 4)
            }
        }
        return Pixels(outW, outH, out)
    }
}
