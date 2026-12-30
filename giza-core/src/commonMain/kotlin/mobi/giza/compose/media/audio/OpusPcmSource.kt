package mobi.giza.compose.media.audio

import kotlinx.coroutines.CancellationException

/**
 * An Ogg Opus stream decoded a packet at a time to mono PCM at 48 kHz, with the pre-skip and the
 * end trimmed and a seek anywhere. docs/voice-messages.md, D3 and D6.
 *
 * Decoding a packet at a time keeps a fifteen-minute message from becoming 80 MB of PCM. A seek
 * starts a fresh decoder [PRE_ROLL_SAMPLES] before the target and throws that much away, as
 * RFC 7845 asks, so the decoder has converged by the time anything is heard.
 */
class OpusPcmSource(
    private val stream: OggOpusStream,
    private val newDecoder: (channels: Int) -> OpusDecoder,
) : AutoCloseable {
    /** Where each packet starts, in decoded samples at 48 kHz, pre-skip included; one more for the end. */
    private val starts: LongArray

    /** Samples that play, after the pre-skip and before the end the last granule names. */
    val totalSamples: Long = stream.playableSamples

    val durationMillis: Long get() = totalSamples * 1000 / OggOpus.GRANULE_RATE

    private var decoder: OpusDecoder? = null
    private var next = 0

    /** Decoded samples before this absolute index are dropped: the pre-skip, or a seek's pre-roll. */
    private var keepFrom = 0L

    /** The playable sample the next [read] begins at. */
    var position: Long = 0
        private set

    init {
        starts = LongArray(stream.packets.size + 1)
        stream.packets.forEachIndexed { i, packet ->
            val samples = OpusPacket.samplesPerChannel(packet) ?: throw OggOpusReader.Malformed("packet $i is not Opus")
            starts[i + 1] = starts[i] + samples
        }
        // The granule may trim the last packet but never run past what the packets hold: a larger
        // one is a duration nobody can play, and a position that never arrives.
        if (stream.finalGranule > starts.last()) throw OggOpusReader.Malformed("the stream claims more than its packets hold")
        seek(0)
    }

    /** Moves to playable sample [sample], clamped to the stream. */
    fun seek(sample: Long) {
        val target = sample.coerceIn(0, totalSamples)
        val absolute = stream.preSkip + target
        val from = (absolute - PRE_ROLL_SAMPLES).coerceAtLeast(0)
        // The last packet starting at or before where decoding has to begin.
        var index = starts.binarySearchFloor(from).coerceIn(0, stream.packets.size)
        if (index == stream.packets.size && index > 0) index--
        decoder?.close()
        decoder = newDecoder(stream.channels)
        next = index
        keepFrom = absolute
        position = target
    }

    /** The next stretch of PCM, or null at the end. */
    fun read(): ShortArray? {
        val end = stream.finalGranule
        while (next < stream.packets.size) {
            val start = starts[next]
            if (start >= end) break
            // A packet can carry a valid table of contents over a body the decoder rejects; that
            // is a malformed file, not a crash (docs/voice-messages.md, D3).
            val decoded = try {
                downmix(requireNotNull(decoder).decode(stream.packets[next]))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw OggOpusReader.Malformed("packet $next does not decode: ${e.message}")
            }
            next++
            val from = (keepFrom - start).coerceIn(0, decoded.size.toLong()).toInt()
            val to = (end - start).coerceIn(0, decoded.size.toLong()).toInt()
            if (to <= from) continue
            val kept = decoded.copyOfRange(from, to)
            position = (start + to - stream.preSkip).coerceIn(0, totalSamples)
            return kept
        }
        position = totalSamples
        return null
    }

    private fun downmix(pcm: ShortArray): ShortArray {
        val channels = stream.channels
        if (channels == 1) return pcm
        return ShortArray(pcm.size / channels) { i ->
            var sum = 0
            for (c in 0 until channels) sum += pcm[i * channels + c]
            (sum / channels).toShort()
        }
    }

    /** Every sample's peak per 20 ms frame, decoded once, for a file that came without a waveform. */
    fun framePeaks(): List<Float> {
        val peaks = ArrayList<Float>()
        seek(0)
        var carry = ShortArray(0)
        while (true) {
            val chunk = read() ?: break
            var pcm = if (carry.isEmpty()) chunk else carry + chunk
            var at = 0
            while (pcm.size - at >= FRAME) {
                peaks += Waveform.peakOf(pcm, at, FRAME)
                at += FRAME
            }
            carry = pcm.copyOfRange(at, pcm.size)
        }
        if (carry.isNotEmpty()) peaks += Waveform.peakOf(carry)
        seek(0)
        return peaks
    }

    override fun close() {
        decoder?.close()
        decoder = null
    }

    companion object {
        /** 80 ms, RFC 7845's recommendation for a decoder to converge after a seek. */
        const val PRE_ROLL_SAMPLES = 3840L

        private const val FRAME = 960
    }
}

/** The index of the last element at or below [value] in a sorted array, or 0. */
private fun LongArray.binarySearchFloor(value: Long): Int {
    var low = 0
    var high = size - 1
    var found = 0
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (this[mid] <= value) {
            found = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return found
}
