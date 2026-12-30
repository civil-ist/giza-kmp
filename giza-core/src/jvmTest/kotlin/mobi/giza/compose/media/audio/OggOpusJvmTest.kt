package mobi.giza.compose.media.audio

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** docs/voice-messages.md, D3: the Ogg container Giza writes and reads. */
class OggOpusJvmTest {

    private fun packets(count: Int, random: Random = Random(7)) = List(count) { ByteArray(random.nextInt(1, 700)) { random.nextInt().toByte() } }

    @Test
    fun `packets round trip through pages - with the pre-skip and the trimmed end`() {
        val packets = packets(173)
        val writer = OggOpusWriter(preSkip = 312, serial = 42)
        packets.forEach { writer.add(it, 960) }
        val recorded = 173L * 960 - 500
        val file = writer.finish(recordedSamples = recorded)

        val stream = OggOpusReader.read(file)
        assertEquals(1, stream.channels)
        assertEquals(312, stream.preSkip)
        assertEquals(48_000, stream.inputSampleRate)
        assertEquals(packets.size, stream.packets.size)
        packets.zip(stream.packets).forEach { (sent, read) -> assertContentEquals(sent, read) }
        assertEquals(recorded, stream.playableSamples)
        assertEquals(recorded * 1000 / 48_000, stream.durationMillis)
    }

    @Test
    fun `a packet longer than a segment - and one that is an exact multiple of 255 - survive`() {
        val packets = listOf(ByteArray(255) { 1 }, ByteArray(510) { 2 }, ByteArray(1) { 3 }, ByteArray(4000) { 4 })
        val writer = OggOpusWriter(preSkip = 0, packetsPerPage = 2)
        packets.forEach { writer.add(it, 960) }
        val stream = OggOpusReader.read(writer.finish())
        assertEquals(packets.size, stream.packets.size)
        packets.zip(stream.packets).forEach { (sent, read) -> assertContentEquals(sent, read) }
    }

    @Test
    fun `a file cut at a page boundary is refused - every page before it passes its CRC`() {
        val file = OggOpusWriter(preSkip = 312, packetsPerPage = 10).apply { repeat(60) { add(byteArrayOf(it.toByte(), 9), 960) } }.finish()
        val lastPage = file.lastPageStart()
        assertTrue(lastPage > 0)
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(file.copyOf(lastPage)) }
    }

    @Test
    fun `a page of empty packets is refused rather than held`() {
        val good = OggOpusWriter(preSkip = 312, serial = 5).apply { add(byteArrayOf(1), 960) }.finish()
        val headers = good.copyOf(good.lastPageStart())
        // A page of 255 zero-length segments, CRC and all: 255 packets for 282 bytes.
        val empty = OggOpus.page(OggOpus.FLAG_EOS, 960, 5, 2, List(255) { 0 }, ByteArray(0))
        assertEquals(OggOpus.HEADER_SIZE + 255, empty.size)
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(headers + empty) }
    }

    @Test
    fun `the tags name no app - device or time`() {
        val file = OggOpusWriter(preSkip = 312).apply { add(byteArrayOf(1), 960) }.finish()
        val text = file.decodeToString()
        assertTrue("OpusTags" in text)
        assertTrue(text.contains("OpusTags\u0004\u0000\u0000\u0000opus\u0000\u0000\u0000\u0000"))
    }

    @Test
    fun `a page whose CRC is wrong is refused`() {
        val file = OggOpusWriter(preSkip = 312).apply { repeat(60) { add(byteArrayOf(it.toByte(), 9), 960) } }.finish()
        val broken = file.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(broken) }
    }

    @Test
    fun `truncation - a second stream and missing headers are refused`() {
        val file = OggOpusWriter(preSkip = 312, serial = 1).apply { repeat(60) { add(byteArrayOf(it.toByte(), 9), 960) } }.finish()
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(file.copyOf(file.size - 3)) }
        val other = OggOpusWriter(preSkip = 312, serial = 2).apply { add(byteArrayOf(1), 960) }.finish()
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(file + other) }
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read(ByteArray(0)) }
        assertFailsWith<OggOpusReader.Malformed> { OggOpusReader.read("not ogg at all".encodeToByteArray()) }
    }

    @Test
    fun `random bytes never throw anything but Malformed`() {
        val random = Random(99)
        val good = OggOpusWriter(preSkip = 312).apply { repeat(80) { add(ByteArray(random.nextInt(1, 300)), 960) } }.finish()
        repeat(2_000) {
            val mutated = good.copyOf()
            repeat(random.nextInt(1, 6)) { mutated[random.nextInt(mutated.size)] = random.nextInt().toByte() }
            runCatching { OggOpusReader.read(mutated) }.exceptionOrNull()?.let { assertTrue(it is OggOpusReader.Malformed, "threw $it") }
        }
    }

    @Test
    fun `the CRC matches Ogg's reference value`() {
        // Ogg's CRC is CRC-32/POSIX without the final xor, so its check value over "123456789" is
        // POSIX's 0x765E7680 inverted. This pins the polynomial and the bit order rather than
        // only agreeing with itself.
        assertEquals(0x00000000, OggOpus.crc(ByteArray(0)))
        assertEquals(0x89A1897F.toInt(), OggOpus.crc("123456789".encodeToByteArray()))
    }

    /** Where the last `OggS` begins: the stream's final page. */
    private fun ByteArray.lastPageStart(): Int {
        for (at in size - 4 downTo 0) {
            if (this[at] == 'O'.code.toByte() && this[at + 1] == 'g'.code.toByte() && this[at + 2] == 'g'.code.toByte() && this[at + 3] == 'S'.code.toByte()) return at
        }
        return -1
    }
}
