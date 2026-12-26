package mobi.giza.compose.nostr.media

import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * ThumbHash: a few dozen bytes that stand for an image, drawn as a small blurred picture while the
 * image itself is fetched. docs/p2p-media-webtorrent.md, D13.
 *
 * A port of the reference `rgbaToThumbHash` and `thumbHashToRGBA` (Evan Wallace's thumbhash,
 * MIT), kept to them exactly: `ThumbHashTest` pins both against the reference's output. Two details are
 * JavaScript's and matter for that: `Math.round` rounds a half up, and a pixel is truncated into
 * its byte, not rounded.
 */
object ThumbHash {
    /** A decoded preview: [width] by [height] pixels, four bytes each, RGBA, not premultiplied. */
    class Image(val width: Int, val height: Int, val rgba: ByteArray)

    /** The most a hash can say: a header and the coefficients of its largest layout. */
    private const val MAX_BYTES = 25

    /**
     * [text] as it travels in an `imeta` tag, decoded, or null when it is none. The spec leaves the
     * encoding open; base64 is what is sent, with or without padding, and hex is accepted too.
     *
     * Every hex digit is a base64 character too, so text of hex digits alone, of even length, is
     * read as hex: base64 that happens to be only hex digits is vanishingly unlikely at a hash's
     * length (each character has a 22-in-64 chance), and hex read as base64 is a wrong picture.
     */
    fun decode(text: String): Image? = bytesOf(text)?.let(::toRgba)

    /** The hash's bytes from [text], by the rule [decode] gives; null when it is neither. */
    fun bytesOf(text: String): ByteArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 2 * MAX_BYTES) return null
        val looksHex = trimmed.length % 2 == 0 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (looksHex) return Torrents.hexToBytes(trimmed.lowercase())
        return runCatching { Base64.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(trimmed) }.getOrNull()
    }

    /** The width over the height the hash was made from, roughly: what to reserve before anything is drawn. */
    fun approximateAspectRatio(hash: ByteArray): Float {
        require(hash.size >= 5)
        val header = hash[3].u()
        val hasAlpha = hash[2].u() and 0x80 != 0
        val isLandscape = hash[4].u() and 0x80 != 0
        val lx = if (isLandscape) (if (hasAlpha) 5 else 7) else header and 7
        val ly = if (isLandscape) header and 7 else (if (hasAlpha) 5 else 7)
        return lx.toFloat() / ly
    }

    /**
     * [hash] drawn, at most 32 pixels on its longer side; null when it is too short to be one, or
     * when its header says a side of nothing. A peer writes the hash, and a header whose layout
     * nibble is 0 makes a ratio of 0 or infinity, which would draw a bitmap of no pixels.
     */
    fun toRgba(hash: ByteArray): Image? = runCatching { decodeOrThrow(hash) }.getOrNull()
        ?.takeIf { it.width > 0 && it.height > 0 && it.width <= 32 && it.height <= 32 && it.rgba.size == it.width * it.height * 4 }

    private fun decodeOrThrow(hash: ByteArray): Image {
        require(hash.size >= 5)
        val header24 = hash[0].u() or (hash[1].u() shl 8) or (hash[2].u() shl 16)
        val header16 = hash[3].u() or (hash[4].u() shl 8)
        val lDc = (header24 and 63) / 63.0
        val pDc = ((header24 shr 6) and 63) / 31.5 - 1
        val qDc = ((header24 shr 12) and 63) / 31.5 - 1
        val lScale = ((header24 shr 18) and 31) / 31.0
        val hasAlpha = (header24 shr 23) != 0
        val pScale = ((header16 shr 3) and 63) / 63.0
        val qScale = ((header16 shr 9) and 63) / 63.0
        val isLandscape = (header16 shr 15) != 0
        val lx = max(3, if (isLandscape) (if (hasAlpha) 5 else 7) else header16 and 7)
        val ly = max(3, if (isLandscape) header16 and 7 else (if (hasAlpha) 5 else 7))
        val aDc = if (hasAlpha) (hash[5].u() and 15) / 15.0 else 1.0
        val aScale = if (hasAlpha) (hash[5].u() shr 4) / 15.0 else 0.0

        // The varying factors, saturation boosted by 1.25 to make up for quantization.
        val acStart = if (hasAlpha) 6 else 5
        var acIndex = 0
        fun channel(nx: Int, ny: Int, scale: Double): DoubleArray {
            val ac = ArrayList<Double>()
            for (cy in 0 until ny) {
                var cx = if (cy > 0) 0 else 1
                while (cx * ny < nx * (ny - cy)) {
                    val nibble = (hash[acStart + (acIndex shr 1)].u() shr ((acIndex and 1) shl 2)) and 15
                    ac += (nibble / 7.5 - 1) * scale
                    acIndex++
                    cx++
                }
            }
            return ac.toDoubleArray()
        }
        val lAc = channel(lx, ly, lScale)
        val pAc = channel(3, 3, pScale * 1.25)
        val qAc = channel(3, 3, qScale * 1.25)
        val aAc = if (hasAlpha) channel(5, 5, aScale) else DoubleArray(0)

        val ratio = approximateAspectRatio(hash).toDouble()
        val w = roundHalfUp(if (ratio > 1) 32.0 else 32 * ratio)
        val h = roundHalfUp(if (ratio > 1) 32 / ratio else 32.0)
        val rgba = ByteArray(w * h * 4)
        val fx = DoubleArray(max(lx, if (hasAlpha) 5 else 3))
        val fy = DoubleArray(max(ly, if (hasAlpha) 5 else 3))
        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                var l = lDc
                var p = pDc
                var q = qDc
                var a = aDc
                for (cx in fx.indices) fx[cx] = cos(PI / w * (x + 0.5) * cx)
                for (cy in fy.indices) fy[cy] = cos(PI / h * (y + 0.5) * cy)

                var j = 0
                for (cy in 0 until ly) {
                    val fy2 = fy[cy] * 2
                    var cx = if (cy > 0) 0 else 1
                    while (cx * ly < lx * (ly - cy)) {
                        l += lAc[j] * fx[cx] * fy2
                        cx++
                        j++
                    }
                }
                j = 0
                for (cy in 0 until 3) {
                    val fy2 = fy[cy] * 2
                    var cx = if (cy > 0) 0 else 1
                    while (cx < 3 - cy) {
                        val f = fx[cx] * fy2
                        p += pAc[j] * f
                        q += qAc[j] * f
                        cx++
                        j++
                    }
                }
                if (hasAlpha) {
                    j = 0
                    for (cy in 0 until 5) {
                        val fy2 = fy[cy] * 2
                        var cx = if (cy > 0) 0 else 1
                        while (cx < 5 - cy) {
                            a += aAc[j] * fx[cx] * fy2
                            cx++
                            j++
                        }
                    }
                }

                val b = l - 2.0 / 3 * p
                val r = (3 * l - b + q) / 2
                val g = r - q
                rgba[i] = channelByte(r)
                rgba[i + 1] = channelByte(g)
                rgba[i + 2] = channelByte(b)
                rgba[i + 3] = channelByte(a)
                i += 4
            }
        }
        return Image(w, h, rgba)
    }

    /** The largest image [encode] takes on either side: more is slower and says no more. */
    const val MAX_ENCODE_SIDE = 100

    /**
     * The hash of a [width] by [height] image, its pixels as RGBA bytes, not premultiplied: the
     * reference `rgbaToThumbHash`, kept to it exactly, as [toRgba] is.
     */
    fun encode(width: Int, height: Int, rgba: ByteArray): ByteArray {
        require(width in 1..MAX_ENCODE_SIDE && height in 1..MAX_ENCODE_SIDE) { "${width}x$height doesn't fit in ${MAX_ENCODE_SIDE}x$MAX_ENCODE_SIDE" }
        require(rgba.size == width * height * 4) { "expected ${width * height * 4} bytes of RGBA, got ${rgba.size}" }
        val count = width * height

        // The average colour, weighted by alpha.
        var avgR = 0.0
        var avgG = 0.0
        var avgB = 0.0
        var avgA = 0.0
        for (i in 0 until count) {
            val j = i * 4
            val alpha = rgba[j + 3].u() / 255.0
            avgR += alpha / 255 * rgba[j].u()
            avgG += alpha / 255 * rgba[j + 1].u()
            avgB += alpha / 255 * rgba[j + 2].u()
            avgA += alpha
        }
        if (avgA != 0.0) {
            avgR /= avgA
            avgG /= avgA
            avgB /= avgA
        }

        val hasAlpha = avgA < count
        val lLimit = if (hasAlpha) 5 else 7
        val longer = max(width, height)
        val lx = max(1, roundHalfUp(lLimit.toDouble() * width / longer))
        val ly = max(1, roundHalfUp(lLimit.toDouble() * height / longer))
        val l = DoubleArray(count)
        val p = DoubleArray(count)
        val q = DoubleArray(count)
        val a = DoubleArray(count)

        // RGBA to LPQA, composited over the average colour.
        for (i in 0 until count) {
            val j = i * 4
            val alpha = rgba[j + 3].u() / 255.0
            val r = avgR * (1 - alpha) + alpha / 255 * rgba[j].u()
            val g = avgG * (1 - alpha) + alpha / 255 * rgba[j + 1].u()
            val b = avgB * (1 - alpha) + alpha / 255 * rgba[j + 2].u()
            l[i] = (r + g + b) / 3
            p[i] = (r + g) / 2 - b
            q[i] = r - g
            a[i] = alpha
        }

        class Encoded(val dc: Double, val ac: DoubleArray, val scale: Double)

        // The DCT, into a constant term and varying terms normalized to [0, 1].
        fun channel(values: DoubleArray, nx: Int, ny: Int): Encoded {
            var dc = 0.0
            val ac = ArrayList<Double>()
            var scale = 0.0
            val fx = DoubleArray(width)
            for (cy in 0 until ny) {
                var cx = 0
                while (cx * ny < nx * (ny - cy)) {
                    var f = 0.0
                    for (x in 0 until width) fx[x] = cos(PI / width * cx * (x + 0.5))
                    for (y in 0 until height) {
                        val fy = cos(PI / height * cy * (y + 0.5))
                        for (x in 0 until width) f += values[x + y * width] * fx[x] * fy
                    }
                    f /= count
                    if (cx > 0 || cy > 0) {
                        ac += f
                        scale = max(scale, kotlin.math.abs(f))
                    } else {
                        dc = f
                    }
                    cx++
                }
            }
            val normalized = if (scale != 0.0) DoubleArray(ac.size) { 0.5 + 0.5 / scale * ac[it] } else ac.toDoubleArray()
            return Encoded(dc, normalized, scale)
        }
        val lE = channel(l, max(3, lx), max(3, ly))
        val pE = channel(p, 3, 3)
        val qE = channel(q, 3, 3)
        val aE = if (hasAlpha) channel(a, 5, 5) else null

        val isLandscape = width > height
        val header24 = roundHalfUp(63 * lE.dc) or
            (roundHalfUp(31.5 + 31.5 * pE.dc) shl 6) or
            (roundHalfUp(31.5 + 31.5 * qE.dc) shl 12) or
            (roundHalfUp(31 * lE.scale) shl 18) or
            ((if (hasAlpha) 1 else 0) shl 23)
        val header16 = (if (isLandscape) ly else lx) or
            (roundHalfUp(63 * pE.scale) shl 3) or
            (roundHalfUp(63 * qE.scale) shl 9) or
            ((if (isLandscape) 1 else 0) shl 15)
        val hash = mutableListOf(header24 and 255, (header24 shr 8) and 255, header24 shr 16, header16 and 255, header16 shr 8)
        val acStart = if (hasAlpha) 6 else 5
        if (aE != null) hash += roundHalfUp(15 * aE.dc) or (roundHalfUp(15 * aE.scale) shl 4)

        var acIndex = 0
        for (ac in listOfNotNull(lE.ac, pE.ac, qE.ac, aE?.ac)) {
            for (f in ac) {
                val at = acStart + (acIndex shr 1)
                while (hash.size <= at) hash += 0
                hash[at] = hash[at] or (roundHalfUp(15 * f) shl ((acIndex and 1) shl 2))
                acIndex++
            }
        }
        return ByteArray(hash.size) { hash[it].toByte() }
    }

    /** [hash] as it goes in an `imeta` tag: base64, padded. */
    fun toText(hash: ByteArray): String = Base64.encode(hash)

    private fun Byte.u(): Int = toInt() and 0xFF

    /** JavaScript's `Math.round`: a half goes up. */
    private fun roundHalfUp(value: Double): Int = floor(value + 0.5).toInt()

    /** As the reference stores it: clamped to the byte, then truncated into it. */
    private fun channelByte(value: Double): Byte = max(0.0, 255 * min(1.0, value)).toInt().toByte()
}
