package mobi.giza.compose.mesh.wire

import okio.Buffer
import okio.Deflater
import okio.DeflaterSink
import okio.Inflater
import okio.InflaterSource
import okio.buffer

/**
 * Payload compression (spec §3). A payload is compressed when it is at least 100 bytes long and
 * fewer than 90% of its first 256 byte values are distinct, and the stream is kept only when it is
 * strictly shorter. The stream is raw DEFLATE: no zlib header, no checksum.
 *
 * DEFLATE is not canonical: two encoders give different bytes for one input. That matters because
 * stock bitchat iOS checks a signature by compressing the payload again with Apple's encoder, which
 * is reference zlib at level 5 (spec §12 ★). [compress] asks the platform for exactly that: okio's
 * deflater is `java.util.zip` on the JVM and Android and the system `libz` on iOS. Whether each one
 * reproduces Apple's stream is Phase 0 check 10, and [MeshCompressionVectorsJvmTest] pins the JVM.
 */
object MeshCompression {
    const val THRESHOLD_BYTES: Int = 100

    /** Apple's `COMPRESSION_ZLIB`, measured byte for byte by Sonar. */
    const val LEVEL: Int = 5

    fun shouldCompress(payload: ByteArray): Boolean {
        if (payload.size < THRESHOLD_BYTES) return false
        val seen = BooleanArray(256)
        var unique = 0
        for (b in payload) {
            val v = b.toInt() and 0xFF
            if (!seen[v]) {
                seen[v] = true
                unique++
            }
        }
        val sample = minOf(payload.size, 256)
        return unique.toDouble() / sample.toDouble() < 0.9
    }

    /** Raw DEFLATE at [LEVEL], or null when the payload is too short or the stream would not be shorter. */
    fun compress(payload: ByteArray): ByteArray? {
        if (payload.size < THRESHOLD_BYTES) return null
        val out = Buffer()
        DeflaterSink(out, Deflater(LEVEL, true)).buffer().use { it.write(payload) }
        val stream = out.readByteArray()
        if (stream.isEmpty() || stream.size >= payload.size) return null
        return stream
    }

    /**
     * Inflates [compressed] to exactly [originalSize] bytes, reading at most one byte past it, so an
     * over-long stream is caught without unbounded allocation. Raw DEFLATE first; a zlib-wrapped
     * stream is accepted too, as bitchat-android accepts it. Null for anything else.
     */
    fun decompress(compressed: ByteArray, originalSize: Int): ByteArray? {
        if (compressed.isEmpty() || originalSize <= 0) return null
        inflateExact(compressed, originalSize, nowrap = true)?.let { return it }
        if (looksLikeZlib(compressed)) return inflateExact(compressed, originalSize, nowrap = false)
        return null
    }

    private fun inflateExact(compressed: ByteArray, originalSize: Int, nowrap: Boolean): ByteArray? = try {
        val source = InflaterSource(Buffer().write(compressed), Inflater(nowrap))
        val out = Buffer()
        val limit = originalSize.toLong() + 1
        source.use {
            while (out.size < limit) {
                val read = it.read(out, limit - out.size)
                if (read == -1L) break
            }
        }
        if (out.size == originalSize.toLong()) out.readByteArray() else null
    } catch (_: Exception) {
        null
    }

    private fun looksLikeZlib(data: ByteArray): Boolean {
        if (data.size < 2) return false
        val cmf = data[0].toInt() and 0xFF
        val flg = data[1].toInt() and 0xFF
        return (cmf and 0x0F) == 8 && (cmf shr 4) <= 7 && ((cmf shl 8) or flg) % 31 == 0
    }
}
