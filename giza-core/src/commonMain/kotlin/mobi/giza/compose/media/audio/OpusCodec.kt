package mobi.giza.compose.media.audio

/**
 * Opus, as the platform provides it: Concentus on Android and the desktop, nothing yet on iOS.
 * docs/voice-messages.md, D3. The engine only needs these shapes; the screens' platform layer
 * supplies the implementations.
 */
interface OpusEncoder : AutoCloseable {
    /** The rate PCM is fed at: 48 kHz, or 16 kHz where a microphone offers nothing better. */
    val sampleRate: Int

    /** The encoder's delay in samples at [sampleRate], which a decoder drops as pre-skip. */
    val lookahead: Int

    /** One 20 ms mono frame, [sampleRate] / 50 samples, as one Opus packet. */
    fun encode(frame: ShortArray): ByteArray
}

interface OpusDecoder : AutoCloseable {
    val channels: Int

    /** One packet as interleaved PCM at 48 kHz, [channels] channels. */
    fun decode(packet: ByteArray): ShortArray
}

interface OpusCodecs {
    fun encoder(sampleRate: Int, bitrate: Int = DEFAULT_BITRATE): OpusEncoder

    fun decoder(channels: Int): OpusDecoder

    companion object {
        /** Speech in VOIP mode at about 24 kbit/s: about 180 KB a minute (D3). */
        const val DEFAULT_BITRATE = 24_000
    }
}

/** How long an Opus packet plays, from its TOC byte (RFC 6716, section 3.1). */
object OpusPacket {
    /** Samples per channel at 48 kHz, or null for a packet that is not well formed. */
    fun samplesPerChannel(packet: ByteArray): Int? {
        if (packet.isEmpty()) return null
        val toc = packet[0].toInt() and 0xff
        val config = toc shr 3
        val frameSize = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config % 4]
            config < 16 -> intArrayOf(480, 960)[config % 2]
            else -> intArrayOf(120, 240, 480, 960)[config % 4]
        }
        val frames = when (toc and 0x03) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size < 2) return null else packet[1].toInt() and 0x3f
        }
        val samples = frameSize * frames
        return if (frames == 0 || samples > MAX_SAMPLES) null else samples
    }

    /** 120 ms, the longest packet the format allows. */
    const val MAX_SAMPLES = 5760
}
