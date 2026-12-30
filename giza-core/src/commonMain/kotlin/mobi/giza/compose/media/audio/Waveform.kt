package mobi.giza.compose.media.audio

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A recording's loudness in equal slices, as integers from 0 to 100, for NIP-A0's `waveform`
 * field. docs/voice-messages.md, D2.
 *
 * Each slice is the peak of the frames it covers, on a square-root scale so quiet speech still
 * shows, and scaled so the loudest slice is 100. A recording that never rises above
 * [SILENCE] is drawn flat rather than stretched into noise.
 */
object Waveform {
    /** Peaks below about -50 dBFS count as silence. */
    const val SILENCE = 0.003f

    /** The peak of [count] samples from [offset], from 0 to 1. */
    fun peakOf(pcm: ShortArray, offset: Int = 0, count: Int = pcm.size - offset): Float {
        var peak = 0
        for (i in offset until offset + count) {
            val value = abs(pcm[i].toInt())
            if (value > peak) peak = value
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    /** [slices] values from per-frame [peaks], each from 0 to 1. Empty input gives a flat line. */
    fun fromPeaks(peaks: List<Float>, slices: Int): List<Int> {
        require(slices > 0)
        if (peaks.isEmpty()) return List(slices) { 0 }
        val sliced = List(slices) { slice ->
            val from = (slice.toLong() * peaks.size / slices).toInt()
            val to = maxOf(from + 1, ((slice + 1).toLong() * peaks.size / slices).toInt()).coerceAtMost(peaks.size)
            var peak = 0f
            for (i in from.coerceAtMost(peaks.size - 1) until to) if (peaks[i] > peak) peak = peaks[i]
            peak
        }
        val loudest = sliced.max()
        if (loudest < SILENCE) return List(slices) { 0 }
        val scale = sqrt(loudest)
        return sliced.map { (sqrt(it.coerceAtLeast(0f)) / scale * 100f).roundToInt().coerceIn(0, 100) }
    }

    /** [slices] values from mono PCM, a peak per [frameSize] samples. */
    fun fromPcm(pcm: ShortArray, slices: Int, frameSize: Int = 960): List<Int> {
        val peaks = ArrayList<Float>(pcm.size / frameSize + 1)
        var at = 0
        while (at < pcm.size) {
            val count = minOf(frameSize, pcm.size - at)
            peaks += peakOf(pcm, at, count)
            at += count
        }
        return fromPeaks(peaks, slices)
    }
}
