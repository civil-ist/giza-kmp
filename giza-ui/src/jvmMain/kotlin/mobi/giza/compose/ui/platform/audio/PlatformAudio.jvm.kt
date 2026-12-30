package mobi.giza.compose.ui.platform.audio

import co.touchlab.kermit.Logger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import mobi.giza.compose.media.audio.OpusCodecs

/** The desktop records and plays through Java Sound, with Concentus for Opus (docs/voice-messages.md, D3). */
actual val platformAudio: PlatformAudio? = DesktopAudio

@androidx.compose.runtime.Composable
actual fun rememberPlatformAudio(): PlatformAudio? = platformAudio

private object DesktopAudio : PlatformAudio {
    override val codecs: OpusCodecs = ConcentusCodecs

    private fun format(rate: Int) = AudioFormat(rate.toFloat(), 16, 1, true, false)

    override fun openCapture(onInterrupted: () -> Unit): AudioCapture? {
        for (rate in intArrayOf(48_000, 16_000)) {
            val line = runCatching {
                AudioSystem.getTargetDataLine(format(rate)).apply { open(format(rate), rate / 5 * 2) }
            }.getOrNull() ?: continue
            return DesktopCapture(line, rate, onInterrupted)
        }
        Logger.withTag("PlatformAudio").w("No microphone could be opened")
        return null
    }

    override fun openSink(onInterrupted: () -> Unit): PcmSink? = runCatching {
        val rate = 48_000
        val line = AudioSystem.getSourceDataLine(format(rate)).apply {
            open(format(rate), rate / 10 * 2)
            start()
        }
        DesktopSink(line, rate)
    }.onFailure { Logger.withTag("PlatformAudio").w("No audio output: ${it.message}") }.getOrNull()
}

private class DesktopCapture(
    private val line: TargetDataLine,
    override val sampleRate: Int,
    private val onInterrupted: () -> Unit,
) : AudioCapture {
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Held while [start]'s callback runs, so [stop] returns only once it can run no more. */
    private val delivering = Any()

    override fun start(onPcm: (ShortArray, Int) -> Unit) {
        check(thread == null) { "already started" }
        running = true
        line.start()
        thread = Thread({
            val bytes = ByteArray(sampleRate / 50 * 2)
            val samples = ShortArray(bytes.size / 2)
            var idle = 0
            while (running) {
                val read = runCatching { line.read(bytes, 0, bytes.size) }.getOrDefault(-1)
                if (read < 0 || !line.isOpen) break
                if (read == 0) {
                    // A line that blocks gives nothing only when it has stopped delivering.
                    if (++idle >= MAX_IDLE_READS) break
                    Thread.sleep(IDLE_PAUSE_MILLIS)
                    continue
                }
                idle = 0
                val count = read / 2
                for (i in 0 until count) samples[i] = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
                synchronized(delivering) { if (running) onPcm(samples, count) }
            }
            // The microphone went away under a recording nobody stopped: stop where it is (D4).
            if (running) onInterrupted()
        }, "voice-capture").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        synchronized(delivering) { running = false }
        runCatching { line.stop() }
        thread?.join(1_000)
        thread = null
    }

    override fun close() {
        stop()
        line.close()
    }

    private companion object {
        /** Half a second of a microphone giving nothing. */
        const val MAX_IDLE_READS = 50
        const val IDLE_PAUSE_MILLIS = 10L
    }
}

private class DesktopSink(private val line: SourceDataLine, override val sampleRate: Int) : PcmSink {
    private var bytes = ByteArray(0)

    override fun write(pcm: ShortArray, count: Int) {
        if (bytes.size < count * 2) bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val value = pcm[i].toInt()
            bytes[2 * i] = value.toByte()
            bytes[2 * i + 1] = (value shr 8).toByte()
        }
        line.write(bytes, 0, count * 2)
    }

    override fun flush() = line.flush()

    override fun close() {
        runCatching { line.stop() }
        line.close()
    }
}
