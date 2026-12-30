package mobi.giza.compose.mesh.wire

import com.vitorpamplona.crypto.curve25519.X25519
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a hostile peer can put on the air, and what the codec does with it (Phase 1). */
class MeshWireAdversarialJvmTest {

    private val sender = MeshId.fit(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))

    private fun frame(type: Int = MessageType.MESSAGE, payload: ByteArray = "hello mesh".encodeToByteArray()) =
        MeshPacket(type = type, ttl = 7, timestamp = 1_709_600_000_000, senderId = sender, payload = payload)

    @Test
    fun `every truncation of a valid frame is refused, never thrown as anything else`() {
        val bytes = frame(payload = ByteArray(300) { (it % 7).toByte() }).encodeUnpadded()
        for (n in 0 until bytes.size) {
            assertNull(MeshPacket.decodeOrNull(bytes.copyOf(n)), "a frame cut to $n bytes decoded")
        }
    }

    @Test
    fun `a length field past the type ceiling is refused before allocating`() {
        // A v2 announce claiming a 2 GiB payload: the ceiling is 4 KiB.
        val bytes = MeshPacket(
            version = 2, type = MessageType.ANNOUNCE, ttl = 7, timestamp = 0, senderId = sender, payload = ByteArray(8),
        ).encodeUnpadded()
        bytes[12] = 0x7F; bytes[13] = 0xFF.toByte(); bytes[14] = 0xFF.toByte(); bytes[15] = 0xFF.toByte()
        assertFailsWith<MeshWireException> { MeshPacket.decode(bytes) }
    }

    @Test
    fun `a compression bomb is refused by its ratio before inflating`() {
        // Claims 65,535 bytes from a 4-byte stream: more than DEFLATE's 1032:1.
        val bytes = byteArrayOf(1, MessageType.MESSAGE.toByte(), 7) + ByteArray(8) +
            byteArrayOf(PacketFlags.IS_COMPRESSED.toByte(), 0, 6) + sender.toByteArray() +
            byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + byteArrayOf(0x63, 0x60, 0x18, 0x05)
        val e = assertFailsWith<MeshWireException> { MeshPacket.decode(bytes) }
        assertEquals("impossible compression ratio", e.message)
    }

    @Test
    fun `a stream that inflates to a different size than declared is refused`() {
        val payload = ByteArray(400) { 'a'.code.toByte() }
        val good = frame(payload = payload).encodeUnpadded()
        assertTrue(good[11].toInt() and PacketFlags.IS_COMPRESSED != 0, "the payload was meant to compress")
        // Declare one byte fewer than the stream holds.
        val lying = good.copyOf()
        lying[22 + 0] = 0x01; lying[22 + 1] = 0x8F.toByte()
        assertFailsWith<MeshWireException> { MeshPacket.decode(lying) }
    }

    @Test
    fun `a TLV that overruns its payload is refused, in the announce and the peer state`() {
        assertFailsWith<MeshWireException> { Announce.decode(byteArrayOf(0x01, 0x10, 0x61)) }
        assertFailsWith<MeshWireException> { AuthenticatedPeerState.decode(byteArrayOf(0x01, 0x02, 0x20)) }
    }

    @Test
    fun `an announce whose sender id does not derive from its key is caught`() {
        val noise = X25519.generateKeyPair().publicKey
        val announce = Announce("mallory", noise, MeshSigningKey.generate().publicKey)
        assertTrue(announce.derivesTo(MeshId.ofNoiseKey(noise)))
        assertFalse(announce.derivesTo(sender), "an announce for someone else's id was accepted")
    }

    @Test
    fun `a signature covers everything but TTL and RSR`() {
        val key = MeshSigningKey.generate()
        val signed = PacketSigning.sign(frame(type = MessageType.ANNOUNCE), key)
        assertTrue(PacketSigning.verify(signed, key.publicKey))
        // A relay decrements TTL and may set RSR: still valid.
        assertTrue(PacketSigning.verify(MeshPacket.decode(signed.copy(ttl = 3, isRsr = true).encodeUnpadded()), key.publicKey))
        // Any other change is not.
        val tampered = MeshPacket(
            type = signed.type, ttl = signed.ttl, timestamp = signed.timestamp + 1, senderId = signed.senderId,
            payload = signed.payload, signature = signed.signature,
        )
        assertFalse(PacketSigning.verify(tampered, key.publicKey))
        assertFalse(PacketSigning.verify(signed, MeshSigningKey.generate().publicKey))
    }

    @Test
    fun `a signed compressed frame verifies from its received bytes after a relay re-encodes it`() {
        val key = MeshSigningKey.generate()
        val payload = ByteArray(500) { (it % 3).toByte() }
        val signed = PacketSigning.sign(frame(payload = payload), key)
        val relayed = MeshPacket.decode(MeshPacket.decode(signed.encode()).copy(ttl = 6).encode())
        assertTrue(relayed.wirePayload!!.compressed)
        assertTrue(PacketSigning.verify(relayed, key.publicKey))
    }

    @Test
    fun `a signing key survives its seed`() {
        val key = MeshSigningKey.generate()
        val again = MeshSigningKey.fromSeed(key.seed())
        assertContentEquals(key.publicKey, again.publicKey)
        assertTrue(PacketSigning.verify(PacketSigning.sign(frame(), again), key.publicKey))
    }

    @Test
    fun `fragments reassemble in any order, and inconsistent totals are dropped`() {
        val data = ByteArray(2_000) { it.toByte() }
        val id = MeshId.fit(byteArrayOf(9))
        val frags = assertNotNull(Fragment.split(data, id, MessageType.NOISE_ENCRYPTED, 300))
        val r = FragmentReassembler()
        var whole: ByteArray? = null
        for (f in frags.reversed()) r.add(sender, f, 0)?.let { whole = it }
        assertContentEquals(data, whole)

        val liar = Fragment(id, 0, 99, MessageType.NOISE_ENCRYPTED, ByteArray(10))
        r.add(sender, Fragment(id, 1, 3, MessageType.NOISE_ENCRYPTED, ByteArray(10)), 0)
        assertNull(r.add(sender, liar, 0))
        assertNull(r.add(sender, Fragment(id, 5, 3, MessageType.NOISE_ENCRYPTED, ByteArray(1)), 0), "index past total")
        assertNull(Fragment.split(ByteArray(10), id, 0, 0))
    }

    @Test
    fun `a flood of fresh streams cannot evict a live one`() {
        val r = FragmentReassembler()
        val victimId = MeshId.fit(byteArrayOf(0x7E))
        r.add(sender, Fragment(victimId, 0, 2, MessageType.NOISE_ENCRYPTED, byteArrayOf(1)), 1_000)
        repeat(FragmentReassembler.MAX_STREAMS * 2) { i ->
            val attacker = MeshId.fit(byteArrayOf(0x55, (i shr 8).toByte(), i.toByte()))
            r.add(attacker, Fragment(attacker, 0, 2, MessageType.NOISE_ENCRYPTED, byteArrayOf(0)), 1_500)
        }
        assertTrue(r.streams <= FragmentReassembler.MAX_STREAMS)
        val done = r.add(sender, Fragment(victimId, 1, 2, MessageType.NOISE_ENCRYPTED, byteArrayOf(2)), 1_600)
        assertContentEquals(byteArrayOf(1, 2), done, "the live stream was evicted by the flood")
    }

    @Test
    fun `idle and over-age streams are swept`() {
        val r = FragmentReassembler()
        r.add(sender, Fragment(sender, 0, 2, 0, byteArrayOf(1)), 0)
        r.sweep(FragmentReassembler.STREAM_IDLE_TIMEOUT_MS - 1)
        assertEquals(1, r.streams)
        r.sweep(FragmentReassembler.STREAM_IDLE_TIMEOUT_MS)
        assertEquals(0, r.streams)
    }

    @Test
    fun `Giza's marker rides in the announce and stock decoding keeps it`() {
        val a = Announce("x", ByteArray(32) { 1 }, ByteArray(32) { 2 }).withGizaMarker()
        val d = Announce.decode(a.encode())
        assertTrue(d.isGiza)
        assertContentEquals(a.encode(), d.encode())
        assertFalse(Announce.decode(Announce("x", ByteArray(32), ByteArray(32)).encode()).isGiza)
    }

    @Test
    fun `an unassigned Noise payload type is dropped, Giza's is known`() {
        assertNull(NoisePayloadType.split(byteArrayOf(0x04, 1)))
        assertEquals(NoisePayloadType.GIZA, NoisePayloadType.split(byteArrayOf(0x47, 1))?.first)
    }
}
