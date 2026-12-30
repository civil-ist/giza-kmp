package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.NoisePayloadType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Phase 8a: what Giza says to a stock bitchat client, and reads from one. */
class BitchatMessagesJvmTest {

    @Test
    fun `long text splits on UTF-8 boundaries into legacy messages whose first keeps the id`() {
        val text = "é".repeat(200) + "😀".repeat(50) // 400 + 200 bytes
        val parts = BitchatPrivateMessage.splitForLegacy("m1", text)
        assertEquals(listOf("m1", "m1#2", "m1#3"), parts.map { it.messageId })
        assertTrue(parts.all { it.content.encodeToByteArray().size <= 255 })
        assertEquals(text, parts.joinToString("") { it.content })
        parts.forEach { BitchatPrivateMessage.decode(it.encode()) }
        assertEquals(listOf("m"), BitchatPrivateMessage.splitForLegacy("m", "short").map { it.messageId })
    }

    @Test
    fun `Sonar's long fields and reply parents are read, never sent`() {
        // 0x02 id and 0x03 content with two-byte lengths, then 0x04 reply.
        val long = "x".repeat(300).encodeToByteArray()
        val bytes = byteArrayOf(0x02, 0, 2) + "m9".encodeToByteArray() + byteArrayOf(0x03, 0x01, 0x2C) + long + byteArrayOf(0x04, 2) + "m8".encodeToByteArray()
        val d = BitchatPrivateMessage.decode(bytes)
        assertEquals("m9", d.messageId)
        assertEquals(300, d.content.length)
        assertEquals("m8", d.replyTo)
        assertEquals(NoisePayloadType.PRIVATE_MESSAGE, BitchatPrivateMessage("a", "b").toPlaintext()[0].toInt())
    }

    @Test
    fun `receipts carry the bare message id`() {
        assertContentEquals(byteArrayOf(0x03) + "m1".encodeToByteArray(), BitchatReceipts.delivered("m1"))
        assertContentEquals(byteArrayOf(0x02) + "m1".encodeToByteArray(), BitchatReceipts.read("m1"))
        assertEquals("m1", BitchatReceipts.messageIdOf("m1".encodeToByteArray()))
        assertNull(BitchatReceipts.messageIdOf(ByteArray(0)))
    }

    @Test
    fun `a favourite is signed by the nearby key over the mesh keys, and nothing else verifies`() {
        val nearby = RandomInstance.bytes(32)
        val noise = RandomInstance.bytes(32)
        val signing = RandomInstance.bytes(32)
        val content = BitchatFavorites.favorited(nearby, noise, signing)
        assertTrue(content.startsWith("[FAVORITED]:npub1"))
        val claim = assertNotNull(BitchatFavorites.parse(content, expectedNoise = noise))
        assertEquals(PrivateKey(nearby).publicKey().xOnly().value.toHex(), claim.npubHex)
        assertContentEquals(signing, claim.signingPublicKey)
        // Another session's keys, a bare npub, a signature over different keys: refused.
        assertNull(BitchatFavorites.parse(content, expectedNoise = RandomInstance.bytes(32)))
        assertNull(BitchatFavorites.parse(content.substringBefore(":", "") + ":" + content.split(':')[1]))
        val other = BitchatFavorites.favorited(RandomInstance.bytes(32), noise, signing).split(':')
        val spliced = content.split(':').toMutableList().also { it[4] = other[4] }.joinToString(":")
        assertNull(BitchatFavorites.parse(spliced))
        assertTrue(BitchatFavorites.isUnfavorite(BitchatFavorites.unfavorited(claim.npubHex)))
    }

    @Test
    fun `the bitchat1 embedding round-trips a message and refuses anything else`() {
        val from = MeshId.fit(byteArrayOf(1))
        val to = MeshId.fit(byteArrayOf(2))
        val content = BitchatNostrEmbedding.encode(from, to, 1_700_000_000_000, BitchatPrivateMessage("m1", "hello").toPlaintext())
        assertTrue(content.startsWith("bitchat1:") && !content.endsWith("="))
        val e = assertNotNull(BitchatNostrEmbedding.decode(content))
        assertEquals(from, e.senderId)
        assertEquals(to, e.recipientId)
        assertEquals(NoisePayloadType.PRIVATE_MESSAGE, e.type)
        assertEquals("hello", BitchatPrivateMessage.decode(e.body).content)
        assertNull(BitchatNostrEmbedding.decode("hello"))
        assertNull(BitchatNostrEmbedding.decode("bitchat1:!!!"))
    }
}

class BitchatLegacyEnvelopeJvmTest {
    @Test
    fun `a stock client's legacy envelope opens whichever lifting the sender's key has`() {
        repeat(8) {
            val sender = RandomInstance.bytes(32)
            val recipient = RandomInstance.bytes(32)
            val senderX = PrivateKey(sender).publicKey().xOnly().value.toHex()
            val recipientX = PrivateKey(recipient).publicKey().xOnly().value.toHex()
            val content = BitchatLegacyEnvelope.seal("hi".encodeToByteArray(), sender, recipientX, RandomInstance.bytes(24))
            assertContentEquals("hi".encodeToByteArray(), BitchatLegacyEnvelope.open(content, recipient, senderX))
            assertNull(BitchatLegacyEnvelope.open(content, RandomInstance.bytes(32), senderX))
        }
        assertNull(BitchatLegacyEnvelope.open("v2:AAAA", RandomInstance.bytes(32), "00".repeat(32)))
        assertNull(BitchatLegacyEnvelope.open("not legacy", RandomInstance.bytes(32), "00".repeat(32)))
    }
}
