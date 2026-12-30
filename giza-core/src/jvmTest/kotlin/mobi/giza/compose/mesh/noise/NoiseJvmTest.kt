package mobi.giza.compose.mesh.noise

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.hexToBytesOrNull
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Noise XX against the specification's own test vector (cacophony, resources/noise-vectors), which
 * is Phase 0 check 3, and bitchat's transport framing and replay window (spec §9).
 */
class NoiseJvmTest {

    private fun hex(s: String): ByteArray = s.hexToBytesOrNull() ?: fail("not hex: $s")

    @Test
    fun `the cacophony vector for Noise_XX_25519_ChaChaPoly_SHA256`() {
        val text = javaClass.getResource("/noise-vectors/xx_25519_chachapoly_sha256.json")?.readText() ?: fail("vector missing")
        val v = Json.parseToJsonElement(text).jsonObject.getValue("vector").jsonObject
        fun s(k: String) = hex(v.getValue(k).jsonPrimitive.content)
        assertEquals(NoiseHandshake.PROTOCOL_NAME, v.getValue("protocol_name").jsonPrimitive.content)

        val initiator = NoiseHandshake.withEphemeral(
            true, NoiseKeyPair.fromPrivate(s("init_static")), NoiseKeyPair.fromPrivate(s("init_ephemeral")), s("init_prologue"),
        )
        val responder = NoiseHandshake.withEphemeral(
            false, NoiseKeyPair.fromPrivate(s("resp_static")), NoiseKeyPair.fromPrivate(s("resp_ephemeral")), s("resp_prologue"),
        )
        val messages = v.getValue("messages").jsonArray.map {
            hex(it.jsonObject.getValue("payload").jsonPrimitive.content) to hex(it.jsonObject.getValue("ciphertext").jsonPrimitive.content)
        }
        for (i in 0 until 3) {
            val (payload, ciphertext) = messages[i]
            val (writer, reader) = if (i % 2 == 0) initiator to responder else responder to initiator
            assertContentEquals(ciphertext, writer.writeMessage(payload), "handshake message $i")
            assertContentEquals(payload, reader.readMessage(ciphertext), "handshake payload $i")
        }
        assertTrue(initiator.isFinished && responder.isFinished)
        assertContentEquals(s("handshake_hash"), initiator.handshakeHash)
        assertContentEquals(s("handshake_hash"), responder.handshakeHash)
        assertContentEquals(responder.let { NoiseKeyPair.fromPrivate(s("resp_static")).publicKey }, initiator.remoteStatic)

        // Transport: the vector's ciphertext is plain Noise; bitchat prefixes the nonce.
        val sessions = mapOf(true to initiator.finish(), false to responder.finish())
        for (i in 3 until messages.size) {
            val (payload, ciphertext) = messages[i]
            val senderIsInitiator = i % 2 == 0
            val framed = sessions.getValue(senderIsInitiator).encrypt(payload)
            assertContentEquals(ciphertext, framed.copyOfRange(4, framed.size), "transport message $i")
            assertContentEquals(payload, sessions.getValue(!senderIsInitiator).decrypt(framed), "transport payload $i")
        }
    }

    private fun pair(): Pair<NoiseSession, NoiseSession> {
        val a = NoiseHandshake.initiator(NoiseKeyPair.generate())
        val b = NoiseHandshake.responder(NoiseKeyPair.generate())
        b.readMessage(a.writeMessage())
        a.readMessage(b.writeMessage())
        b.readMessage(a.writeMessage())
        return a.finish() to b.finish()
    }

    @Test
    fun `bitchat's framing carries the nonce, big-endian, before the ciphertext`() {
        val (a, b) = pair()
        repeat(3) { n ->
            val m = a.encrypt("hi".encodeToByteArray())
            assertContentEquals(byteArrayOf(0, 0, 0, n.toByte()), m.copyOfRange(0, 4))
            assertEquals(4 + 2 + 16, m.size)
            assertContentEquals("hi".encodeToByteArray(), b.decrypt(m))
        }
    }

    @Test
    fun `lost and reordered frames are accepted once each, replays never`() {
        val (a, b) = pair()
        val frames = List(10) { a.encrypt(byteArrayOf(it.toByte())) }
        assertContentEquals(byteArrayOf(5), b.decrypt(frames[5])) // a gap: 0..4 lost so far
        assertContentEquals(byteArrayOf(2), b.decrypt(frames[2])) // late, inside the window
        assertFailsWith<NoiseException> { b.decrypt(frames[2]) } // replay
        assertFailsWith<NoiseException> { b.decrypt(frames[5]) }
        assertContentEquals(byteArrayOf(9), b.decrypt(frames[9]))
        assertContentEquals(byteArrayOf(0), b.decrypt(frames[0]))
    }

    @Test
    fun `a nonce older than the window is refused`() {
        val (a, b) = pair()
        val first = a.encrypt(byteArrayOf(1))
        repeat(NoiseSession.REPLAY_WINDOW_SIZE) { a.encrypt(byteArrayOf(0)) }
        b.decrypt(a.encrypt(byteArrayOf(2)))
        assertFailsWith<NoiseException> { b.decrypt(first) }
    }

    @Test
    fun `a failed open moves nothing`() {
        val (a, b) = pair()
        val good = a.encrypt(byteArrayOf(7))
        val bad = good.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
        assertFailsWith<NoiseException> { b.decrypt(bad) }
        assertContentEquals(byteArrayOf(7), b.decrypt(good), "a forged frame burned the real one's nonce")
        assertFailsWith<NoiseException> { b.decrypt(ByteArray(19)) }
    }

    @Test
    fun `a tampered handshake message is refused`() {
        val a = NoiseHandshake.initiator(NoiseKeyPair.generate())
        val b = NoiseHandshake.responder(NoiseKeyPair.generate())
        b.readMessage(a.writeMessage())
        val m2 = b.writeMessage()
        m2[40] = (m2[40] + 1).toByte()
        assertFailsWith<NoiseException> { a.readMessage(m2) }
        assertFailsWith<NoiseException> { NoiseHandshake.responder(NoiseKeyPair.generate()).readMessage(ByteArray(5)) }
    }

    @Test
    fun `a small-order ephemeral key is refused, not crashed on`() {
        val b = NoiseHandshake.responder(NoiseKeyPair.generate())
        b.readMessage(ByteArray(32)) // message 1 is only e: nothing to check yet
        // Answering it is where `ee` meets the zero key: refused as a NoiseException, the one kind the
        // engine catches, and not the IllegalArgumentException X25519 throws.
        assertFailsWith<NoiseException> { b.writeMessage() }
        val a = NoiseHandshake.initiator(NoiseKeyPair.generate())
        a.writeMessage()
        assertFailsWith<NoiseException> { a.readMessage(ByteArray(32) + ByteArray(48) + ByteArray(16)) }
    }

    @Test
    fun `each side learns the other's static key, which its peer id derives from`() {
        val sa = NoiseKeyPair.generate()
        val sb = NoiseKeyPair.generate()
        val a = NoiseHandshake.initiator(sa)
        val b = NoiseHandshake.responder(sb)
        b.readMessage(a.writeMessage())
        a.readMessage(b.writeMessage())
        assertFalse(b.isFinished)
        b.readMessage(a.writeMessage())
        assertContentEquals(sb.publicKey, a.finish().remoteStatic)
        val bs = b.finish()
        assertContentEquals(sa.publicKey, bs.remoteStatic)
        assertEquals(MeshId.ofNoiseKey(sa.publicKey), MeshId.ofNoiseKey(bs.remoteStatic))
    }

    @Test
    fun `messages out of turn are refused`() {
        val a = NoiseHandshake.initiator(NoiseKeyPair.generate())
        assertFailsWith<NoiseException> { a.readMessage(ByteArray(32)) }
        a.writeMessage()
        assertFailsWith<NoiseException> { a.writeMessage() }
        assertFailsWith<NoiseException> { a.finish() }
    }
}
