package mobi.giza.compose.ui.platform.audio

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusSignal
import mobi.giza.compose.media.audio.OpusCodecs
import mobi.giza.compose.media.audio.OpusDecoder
import mobi.giza.compose.media.audio.OpusEncoder
import mobi.giza.compose.media.audio.OpusPacket

/**
 * Opus through Concentus, a pure-Java port of libopus (docs/voice-messages.md, D3). The same file
 * is in androidMain and jvmMain: giza-ui has no source set shared by the two alone.
 */
internal object ConcentusCodecs : OpusCodecs {
    /** A middle complexity: Concentus is slower than native libopus, and speech needs little. */
    private const val COMPLEXITY = 5

    override fun encoder(sampleRate: Int, bitrate: Int): OpusEncoder = object : OpusEncoder {
        private val encoder = io.github.jaredmdobson.concentus.OpusEncoder(sampleRate, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
            setBitrate(bitrate)
            setSignalType(OpusSignal.OPUS_SIGNAL_VOICE)
            setComplexity(COMPLEXITY)
            setUseVBR(true)
        }
        private val out = ByteArray(MAX_PACKET_BYTES)

        override val sampleRate: Int = sampleRate
        override val lookahead: Int get() = encoder.lookahead

        override fun encode(frame: ShortArray): ByteArray {
            val length = encoder.encode(frame, 0, frame.size, out, 0, out.size)
            return out.copyOf(length)
        }

        override fun close() = Unit
    }

    override fun decoder(channels: Int): OpusDecoder = object : OpusDecoder {
        private val decoder = io.github.jaredmdobson.concentus.OpusDecoder(48_000, channels)
        private val pcm = ShortArray(OpusPacket.MAX_SAMPLES * channels)

        override val channels: Int = channels

        override fun decode(packet: ByteArray): ShortArray {
            val samples = decoder.decode(packet, 0, packet.size, pcm, 0, OpusPacket.MAX_SAMPLES, false)
            return pcm.copyOf(samples * channels)
        }

        override fun close() = Unit
    }

    /** RFC 6716's largest frame. */
    private const val MAX_PACKET_BYTES = 1275
}
