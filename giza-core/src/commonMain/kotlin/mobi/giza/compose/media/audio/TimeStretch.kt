package mobi.giza.compose.media.audio

import kotlin.math.abs

/**
 * Plays speech faster without raising its pitch: the speed-up half of Bill Cox's Sonic algorithm
 * (Apache 2.0), which ExoPlayer also uses. docs/voice-messages.md, D3 and D6.
 *
 * It finds the voice's pitch period by average magnitude difference, then drops whole periods,
 * cross-fading the one before into the one after, so the waveform stays continuous and the pitch
 * stays where it was. Only speeds above 1 are needed, so slowing down is not implemented.
 */
class TimeStretch(private val sampleRate: Int, val speed: Float) {
    private val minPeriod = sampleRate / MAX_PITCH_HZ
    private val maxPeriod = sampleRate / MIN_PITCH_HZ
    private val maxRequired = 2 * maxPeriod
    private val skip = (sampleRate / AMDF_RATE).coerceAtLeast(1)

    private var input = ShortArray(maxRequired * 4)
    private var inputCount = 0
    private val output = ShortList()
    private var remainingInputToCopy = 0
    private val downsampled = ShortArray(maxRequired / skip + 1)

    init {
        require(speed >= 1f && speed <= 4f) { "speed $speed is outside 1 to 4" }
    }

    /** Takes [count] samples and returns what can be played of them so far. */
    fun process(samples: ShortArray, count: Int = samples.size): ShortArray {
        if (speed == 1f) return samples.copyOf(count)
        append(samples, count)
        changeSpeed()
        return output.drain()
    }

    /** Whatever is still held, passed through unchanged: at most two pitch periods. */
    fun flush(): ShortArray {
        if (speed == 1f) return ShortArray(0)
        output.add(input, 0, inputCount)
        inputCount = 0
        remainingInputToCopy = 0
        return output.drain()
    }

    private fun append(samples: ShortArray, count: Int) {
        if (inputCount + count > input.size) input = input.copyOf(maxOf(input.size * 2, inputCount + count))
        samples.copyInto(input, inputCount, 0, count)
        inputCount += count
    }

    private fun changeSpeed() {
        if (inputCount < maxRequired) return
        var position = 0
        do {
            if (remainingInputToCopy > 0) {
                position += copyInputToOutput(position)
            } else {
                val period = findPitchPeriod(position)
                position += period + skipPitchPeriod(position, period)
            }
        } while (position + maxRequired <= inputCount)
        input.copyInto(input, 0, position, inputCount)
        inputCount -= position
    }

    private fun copyInputToOutput(position: Int): Int {
        val count = minOf(maxRequired, remainingInputToCopy)
        output.add(input, position, count)
        remainingInputToCopy -= count
        return count
    }

    /** Drops one [period], cross-fading into the next; returns how many samples it wrote. */
    private fun skipPitchPeriod(position: Int, period: Int): Int {
        val newSamples = if (speed >= 2f) {
            (period / (speed - 1f)).toInt()
        } else {
            remainingInputToCopy = (period * (2f - speed) / (speed - 1f)).toInt()
            period
        }
        for (t in 0 until newSamples) {
            val down = input[position + t].toInt()
            val up = input[position + period + t].toInt()
            output.add(((down * (newSamples - t) + up * t) / newSamples).toShort())
        }
        return newSamples
    }

    private fun findPitchPeriod(position: Int): Int {
        if (skip == 1) return amdf(input, position, minPeriod, maxPeriod)
        val count = maxRequired / skip
        for (i in 0 until count) {
            var sum = 0
            val base = position + i * skip
            for (j in 0 until skip) sum += input[base + j]
            downsampled[i] = (sum / skip).toShort()
        }
        val coarse = amdf(downsampled, 0, (minPeriod / skip).coerceAtLeast(1), maxPeriod / skip)
        val low = (coarse * skip - 4 * skip).coerceAtLeast(minPeriod)
        val high = (coarse * skip + 4 * skip).coerceAtMost(maxPeriod)
        return amdf(input, position, low, high)
    }

    private fun amdf(samples: ShortArray, start: Int, low: Int, high: Int): Int {
        var best = 0
        var bestDiff = 0L
        for (period in low..high) {
            var diff = 0L
            for (i in 0 until period) diff += abs(samples[start + i] - samples[start + i + period])
            // Weighted by period, as Sonic does, so a multiple of the true period does not win.
            if (best == 0 || diff * best < bestDiff * period) {
                bestDiff = diff
                best = period
            }
        }
        return best
    }

    private class ShortList {
        private var data = ShortArray(4096)
        private var size = 0

        fun add(value: Short) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun add(from: ShortArray, offset: Int, count: Int) {
            if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
            from.copyInto(data, size, offset, offset + count)
            size += count
        }

        fun drain(): ShortArray = data.copyOf(size).also { size = 0 }
    }

    companion object {
        const val MIN_PITCH_HZ = 65
        const val MAX_PITCH_HZ = 400

        /** The rate the coarse pitch search runs at. */
        private const val AMDF_RATE = 4000

        val SPEEDS = listOf(1f, 1.5f, 2f)
    }
}
