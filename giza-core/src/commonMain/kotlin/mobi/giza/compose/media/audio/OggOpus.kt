package mobi.giza.compose.media.audio

import kotlin.random.Random

/**
 * Opus in Ogg (RFC 7845), written and read by Giza's own code. docs/voice-messages.md, D3.
 *
 * Giza writes the container itself so no platform recorder can put a creation time or a device's
 * name into a voice message: the `OpusTags` header carries a fixed vendor string and no comments.
 * One logical stream, mono or stereo, channel mapping family 0, 48 kHz granule positions.
 */
object OggOpus {
    /** Opus always counts at 48 kHz, whatever rate it was fed. */
    const val GRANULE_RATE = 48_000

    /** The vendor string every recording carries: it names no app, platform or library version. */
    const val VENDOR = "opus"

    /** The largest file the reader parses, a little over the automatic-fetch limit. */
    const val MAX_FILE_BYTES = 26 * 1024 * 1024

    internal const val HEADER_SIZE = 27
    private val CAPTURE = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())
    internal val OPUS_HEAD = "OpusHead".encodeToByteArray()
    internal val OPUS_TAGS = "OpusTags".encodeToByteArray()

    internal const val FLAG_CONTINUED = 0x01
    internal const val FLAG_BOS = 0x02
    internal const val FLAG_EOS = 0x04

    /** Ogg's CRC-32: polynomial 0x04c11db7, not reflected, starting at 0, no final xor. */
    private val CRC_TABLE = IntArray(256) { index ->
        var r = index shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
        r
    }

    internal fun crc(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var crc = 0
        for (i in from until to) {
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (bytes[i].toInt() and 0xff)) and 0xff]
        }
        return crc
    }

    internal fun capturedAt(bytes: ByteArray, at: Int): Boolean =
        at + 4 <= bytes.size && (0 until 4).all { bytes[at + it] == CAPTURE[it] }

    internal fun page(
        flags: Int,
        granule: Long,
        serial: Int,
        sequence: Int,
        lacing: List<Int>,
        body: ByteArray,
    ): ByteArray {
        require(lacing.size <= 255) { "an Ogg page holds at most 255 segments" }
        val page = ByteArray(HEADER_SIZE + lacing.size + body.size)
        CAPTURE.copyInto(page, 0)
        page[4] = 0
        page[5] = flags.toByte()
        page.putLong(6, granule)
        page.putInt(14, serial)
        page.putInt(18, sequence)
        page.putInt(22, 0)
        page[26] = lacing.size.toByte()
        lacing.forEachIndexed { i, value -> page[HEADER_SIZE + i] = value.toByte() }
        body.copyInto(page, HEADER_SIZE + lacing.size)
        page.putInt(22, crc(page))
        return page
    }

    /** The lacing values of one packet: 255 for each full segment, then the rest, which may be 0. */
    internal fun lacingOf(length: Int): List<Int> = List(length / 255) { 255 } + (length % 255)

    internal fun opusHead(channels: Int, preSkip: Int, inputSampleRate: Int): ByteArray {
        val head = ByteArray(19)
        OPUS_HEAD.copyInto(head)
        head[8] = 1
        head[9] = channels.toByte()
        head.putShort(10, preSkip)
        head.putInt(12, inputSampleRate)
        head.putShort(16, 0)
        head[18] = 0
        return head
    }

    internal fun opusTags(): ByteArray {
        val vendor = VENDOR.encodeToByteArray()
        val tags = ByteArray(8 + 4 + vendor.size + 4)
        OPUS_TAGS.copyInto(tags)
        tags.putInt(8, vendor.size)
        vendor.copyInto(tags, 12)
        tags.putInt(12 + vendor.size, 0)
        return tags
    }
}

/**
 * Writes one Opus stream into Ogg pages, packet by packet. [preSkip] is the encoder's lookahead
 * at 48 kHz, which a decoder drops from the start. Call [finish] with how many samples were
 * really recorded, so the last page trims the padding the encoder added to its final frame.
 */
class OggOpusWriter(
    private val channels: Int = 1,
    private val preSkip: Int,
    private val inputSampleRate: Int = OggOpus.GRANULE_RATE,
    private val serial: Int = Random.nextInt(),
    /** Packets per page; fifty 20 ms packets make a page a second long. */
    private val packetsPerPage: Int = 50,
) {
    private val out = ByteBuilder()
    private var sequence = 0
    private var granule = 0L
    private val pending = mutableListOf<ByteArray>()
    private var pendingSamples = 0L
    private var finished = false

    init {
        require(channels in 1..2) { "mono or stereo only" }
        require(preSkip in 0..0xffff) { "pre-skip out of range" }
        out.add(OggOpus.page(OggOpus.FLAG_BOS, 0, serial, sequence++, OggOpus.lacingOf(19), OggOpus.opusHead(channels, preSkip, inputSampleRate)))
        val tags = OggOpus.opusTags()
        out.add(OggOpus.page(0, 0, serial, sequence++, OggOpus.lacingOf(tags.size), tags))
    }

    /** Adds one Opus packet that decodes to [samples] samples per channel at 48 kHz. */
    fun add(packet: ByteArray, samples: Int) {
        check(!finished) { "this stream is finished" }
        require(packet.isNotEmpty() && packet.size < 255 * 64) { "not an Opus packet" }
        val segments = pending.sumOf { OggOpus.lacingOf(it.size).size }
        if (pending.size >= packetsPerPage || segments + OggOpus.lacingOf(packet.size).size > 255) flush(eos = false, endGranule = null)
        pending += packet
        pendingSamples += samples
    }

    /**
     * The whole file. [recordedSamples] is how many samples per channel the recording had, at 48
     * kHz; the last page's granule is held to it, so the decoder drops the final frame's padding.
     */
    fun finish(recordedSamples: Long? = null): ByteArray {
        check(!finished) { "this stream is finished" }
        finished = true
        val end = recordedSamples?.let { (preSkip + it).coerceAtMost(granule + pendingSamples) }
        flush(eos = true, endGranule = end)
        return out.toByteArray()
    }

    private fun flush(eos: Boolean, endGranule: Long?) {
        if (pending.isEmpty() && !eos) return
        granule += pendingSamples
        val pageGranule = endGranule ?: granule
        val lacing = pending.flatMap { OggOpus.lacingOf(it.size) }
        val body = ByteBuilder().apply { pending.forEach { add(it) } }.toByteArray()
        out.add(OggOpus.page(if (eos) OggOpus.FLAG_EOS else 0, pageGranule, serial, sequence++, lacing, body))
        pending.clear()
        pendingSamples = 0
    }
}

/** One Opus stream read out of Ogg. */
class OggOpusStream(
    val channels: Int,
    val preSkip: Int,
    val inputSampleRate: Int,
    val packets: List<ByteArray>,
    /** The last page's granule position: decoded samples per channel at 48 kHz, pre-skip included. */
    val finalGranule: Long,
) {
    /** How many samples per channel a decoder should keep, after the pre-skip and end trimming. */
    val playableSamples: Long get() = (finalGranule - preSkip).coerceAtLeast(0)

    val durationMillis: Long get() = playableSamples * 1000 / OggOpus.GRANULE_RATE
}

object OggOpusReader {
    class Malformed(message: String) : Exception(message)

    /**
     * Reads one Ogg Opus stream. Every page's CRC is checked, the first must be `OpusHead` alone
     * and the second `OpusTags`, and nothing larger than [OggOpus.MAX_FILE_BYTES] is read. A file
     * multiplexing several streams is refused; a voice message has one.
     */
    fun read(bytes: ByteArray): OggOpusStream {
        if (bytes.size > OggOpus.MAX_FILE_BYTES) throw Malformed("too large")
        val packets = mutableListOf<ByteArray>()
        var partial: ByteBuilder? = null
        var at = 0
        var serial: Int? = null
        var expectedSequence = 0
        var lastGranule = -1L
        var sawEos = false
        while (at < bytes.size) {
            if (sawEos) throw Malformed("data after the end of the stream")
            if (!OggOpus.capturedAt(bytes, at)) throw Malformed("no page at $at")
            if (at + OggOpus.HEADER_SIZE > bytes.size) throw Malformed("truncated page header")
            if (bytes[at + 4].toInt() != 0) throw Malformed("unknown Ogg version")
            val flags = bytes[at + 5].toInt() and 0xff
            val granule = bytes.getLong(at + 6)
            val pageSerial = bytes.getInt(at + 14)
            val sequence = bytes.getInt(at + 18)
            val storedCrc = bytes.getInt(at + 22)
            val segments = bytes[at + 26].toInt() and 0xff
            val lacingStart = at + OggOpus.HEADER_SIZE
            if (lacingStart + segments > bytes.size) throw Malformed("truncated lacing")
            var bodySize = 0
            for (i in 0 until segments) bodySize += bytes[lacingStart + i].toInt() and 0xff
            val bodyStart = lacingStart + segments
            val end = bodyStart + bodySize
            if (end > bytes.size) throw Malformed("truncated page")

            val copy = bytes.copyOfRange(at, end)
            copy.putInt(22, 0)
            if (OggOpus.crc(copy) != storedCrc) throw Malformed("page $sequence fails its CRC")
            if (serial == null) {
                if (flags and OggOpus.FLAG_BOS == 0) throw Malformed("the first page does not begin a stream")
                serial = pageSerial
            } else if (pageSerial != serial) {
                throw Malformed("more than one logical stream")
            }
            if (sequence != expectedSequence) throw Malformed("page $sequence out of order")
            expectedSequence++
            if (flags and OggOpus.FLAG_CONTINUED != 0 && partial == null) throw Malformed("continues a packet that never began")
            if (flags and OggOpus.FLAG_CONTINUED == 0 && partial != null) throw Malformed("a packet was cut off")

            var offset = bodyStart
            for (i in 0 until segments) {
                val length = bytes[lacingStart + i].toInt() and 0xff
                // No Opus packet is empty, and 255 of them in a page of 282 bytes would cost far
                // more to hold than to send.
                if (length == 0 && partial == null) throw Malformed("an empty packet")
                val builder = partial ?: ByteBuilder(minOf(length + 1, 1024)).also { partial = it }
                builder.add(bytes, offset, length)
                offset += length
                if (builder.size > MAX_PACKET_BYTES) throw Malformed("a packet is too large")
                if (length < 255) {
                    if (packets.size >= MAX_PACKETS + 2) throw Malformed("too many packets")
                    packets += builder.toByteArray()
                    partial = null
                }
            }
            if (granule != -1L) lastGranule = granule
            if (flags and OggOpus.FLAG_EOS != 0) sawEos = true
            at = end
        }
        if (partial != null) throw Malformed("the last packet was cut off")
        // A file cut at a page boundary passes every CRC; only the last page's flag says it ends.
        if (!sawEos) throw Malformed("the stream never ends")
        if (packets.size < 2) throw Malformed("no Opus headers")

        val head = packets[0]
        if (head.size < 19 || !head.startsWith(OggOpus.OPUS_HEAD)) throw Malformed("no OpusHead")
        if ((head[8].toInt() and 0xf0) != 0) throw Malformed("an Opus header version this does not read")
        val channels = head[9].toInt() and 0xff
        if (channels !in 1..2) throw Malformed("$channels channels")
        if (head[18].toInt() != 0) throw Malformed("a channel mapping this does not read")
        val preSkip = head.getShort(10)
        val inputSampleRate = head.getInt(12)
        if (!packets[1].startsWith(OggOpus.OPUS_TAGS)) throw Malformed("no OpusTags")
        if (lastGranule < 0) throw Malformed("no granule position")
        // Bounded by the packets when they are decoded (OpusPcmSource); bounded here so the
        // arithmetic over it cannot overflow.
        if (lastGranule > MAX_GRANULE) throw Malformed("the stream claims more than a file can hold")
        return OggOpusStream(channels, preSkip, inputSampleRate, packets.drop(2), lastGranule)
    }

    /** RFC 6716 bounds a packet at 1275 bytes per frame and 120 ms; this is comfortably above. */
    private const val MAX_PACKET_BYTES = 255 * 64

    /**
     * An hour of 20 ms packets, four times the longest recording (D4); half an hour at 10 ms. A
     * bound on what is held, so it counts packets rather than time: a stream of 2.5 ms frames,
     * which no voice encoder writes, is refused past seven and a half minutes.
     */
    internal const val MAX_PACKETS = 180_000

    /** Every packet at Opus's longest, 120 ms: no honest granule is larger. */
    private const val MAX_GRANULE = MAX_PACKETS * 5_760L
}

internal class ByteBuilder(initialCapacity: Int = 1024) {
    private var buffer = ByteArray(initialCapacity.coerceAtLeast(1))
    var size = 0
        private set

    fun add(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        ensure(size + length)
        bytes.copyInto(buffer, size, offset, offset + length)
        size += length
    }

    private fun ensure(capacity: Int) {
        if (capacity <= buffer.size) return
        var next = buffer.size
        while (next < capacity) next *= 2
        buffer = buffer.copyOf(next)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.putShort(at: Int, value: Int) {
    this[at] = value.toByte()
    this[at + 1] = (value ushr 8).toByte()
}

private fun ByteArray.putInt(at: Int, value: Int) {
    for (i in 0 until 4) this[at + i] = (value ushr (8 * i)).toByte()
}

private fun ByteArray.putLong(at: Int, value: Long) {
    for (i in 0 until 8) this[at + i] = (value ushr (8 * i)).toByte()
}

private fun ByteArray.getShort(at: Int): Int = (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)

private fun ByteArray.getInt(at: Int): Int {
    var value = 0
    for (i in 0 until 4) value = value or ((this[at + i].toInt() and 0xff) shl (8 * i))
    return value
}

private fun ByteArray.getLong(at: Int): Long {
    var value = 0L
    for (i in 0 until 8) value = value or ((this[at + i].toLong() and 0xff) shl (8 * i))
    return value
}
