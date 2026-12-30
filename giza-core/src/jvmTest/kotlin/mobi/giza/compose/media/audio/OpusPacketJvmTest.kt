package mobi.giza.compose.media.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** RFC 6716, section 3.1: how long a packet plays, from its TOC byte. */
class OpusPacketJvmTest {
    private fun toc(config: Int, code: Int) = ((config shl 3) or code).toByte()

    @Test
    fun `frame sizes by mode and frame counts by code`() {
        assertEquals(960, OpusPacket.samplesPerChannel(byteArrayOf(toc(1, 0))))       // SILK 20 ms
        assertEquals(2880, OpusPacket.samplesPerChannel(byteArrayOf(toc(3, 0))))      // SILK 60 ms
        assertEquals(960, OpusPacket.samplesPerChannel(byteArrayOf(toc(13, 0))))      // hybrid 20 ms
        assertEquals(120, OpusPacket.samplesPerChannel(byteArrayOf(toc(16, 0))))      // CELT 2.5 ms
        assertEquals(1920, OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 1))))     // two CELT 20 ms frames
        assertEquals(1920, OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 2), 0)))
        assertEquals(2880, OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 3), 3)))  // three, code 3
    }

    @Test
    fun `malformed packets have no length`() {
        assertNull(OpusPacket.samplesPerChannel(ByteArray(0)))
        assertNull(OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 3))))
        assertNull(OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 3), 0)))
        assertNull(OpusPacket.samplesPerChannel(byteArrayOf(toc(31, 3), 7)))        // 140 ms is past the limit
    }
}
