package mobi.giza.compose.nostr.interop

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * NIP-44 v2 against the vectors the NIP publishes (paulmillr/nip44, checksum in the spec) and its
 * extended-length table. Every gift wrap giza opens or sends is NIP-44 twice over, wrap and seal.
 *
 * In commonTest so each target runs it: iOS does NIP-44 on other code than the JVM (crypto-kmp's
 * Apple HMAC and SHA-256, its non-JVM ChaCha20), and only the same vectors on both show the
 * two agree. `./gradlew :giza-core:iosSimulatorArm64Test` on a Mac.
 */
class Nip44VectorsTest {

    private val nip44 = Nip44v2()
    private val v2 = vectorJson(InteropVectors.nip44Vectors).getValue("v2").jsonObject
    private val valid = v2.getValue("valid").jsonObject
    private val invalid = v2.getValue("invalid").jsonObject

    private fun sha256Hex(text: String) = sha256(text.encodeToByteArray()).toHexKey()

    @Test
    fun `the vectors are the file NIP-44 publishes`() {
        assertEquals(NIP44_VECTORS_SHA256, sha256Hex(InteropVectors.nip44Vectors))
    }

    @Test
    fun `conversation keys`() {
        val cases = valid.objects("get_conversation_key")
        for (case in cases) {
            assertEquals(case.str("conversation_key"), nip44.computeConversationKey(case.hex("sec1"), case.hex("pub2")).toHexKey(), case.toString())
        }
        assertEquals(35, cases.size)
    }

    @Test
    fun `message keys`() {
        val group = valid.getValue("get_message_keys").jsonObject
        val conversationKey = group.hex("conversation_key")
        for (case in group.objects("keys")) {
            val keys = nip44.getMessageKeys(conversationKey, case.hex("nonce"))
            assertEquals(case.str("chacha_key"), keys.chachaKey.toHexKey(), case.toString())
            assertEquals(case.str("chacha_nonce"), keys.chachaNonce.toHexKey(), case.toString())
            assertEquals(case.str("hmac_key"), keys.hmacKey.toHexKey(), case.toString())
        }
    }

    @Test
    fun `padded lengths`() {
        for (pair in valid.getValue("calc_padded_len").jsonArray) {
            val (length, padded) = pair.jsonArray.map { it.jsonPrimitive.long }
            assertEquals(padded, nip44.calcPaddedLen(length), "padded length of $length")
        }
    }

    /** Both directions, as the file asks: sec1 encrypts to pub2, sec2 decrypts from pub1. */
    @Test
    fun `encrypt and decrypt`() {
        val cases = valid.objects("encrypt_decrypt")
        for (case in cases) {
            val sec1 = case.hex("sec1")
            val sec2 = case.hex("sec2")
            val forward = nip44.computeConversationKey(sec1, KeyPair(sec2).pubKey)
            assertEquals(case.str("conversation_key"), forward.toHexKey(), case.toString())

            val payload = nip44.encryptWithNonce(case.str("plaintext"), forward, case.hex("nonce")).encodePayload()
            assertEquals(case.str("payload"), payload, case.toString())

            val back = nip44.computeConversationKey(sec2, KeyPair(sec1).pubKey)
            assertEquals(case.str("conversation_key"), back.toHexKey(), case.toString())
            assertEquals(case.str("plaintext"), nip44.decrypt(payload, back), case.toString())
        }
        assertEquals(10, cases.size)
    }

    @Test
    fun `long messages`() {
        for (case in valid.objects("encrypt_decrypt_long_msg")) {
            val plaintext = case.str("pattern").repeat(case.getValue("repeat").jsonPrimitive.int)
            assertEquals(case.str("plaintext_sha256"), sha256Hex(plaintext))

            val conversationKey = case.hex("conversation_key")
            val payload = nip44.encryptWithNonce(plaintext, conversationKey, case.hex("nonce")).encodePayload()
            assertEquals(case.str("payload_sha256"), sha256Hex(payload), "${plaintext.length} bytes")
            assertEquals(plaintext, nip44.decrypt(payload, conversationKey))
        }
    }

    /** Across the u16 / 6-byte prefix boundary, from the table in NIP-44. */
    @Test
    fun `the extended length prefix`() {
        val table = vectorJson(InteropVectors.nip44ExtendedLength)
        val conversationKey = table.hex("conversation_key")
        val nonce = table.hex("nonce")
        for (case in table.objects("cases")) {
            val length = case.getValue("plaintext_len").jsonPrimitive.int
            val plaintext = table.str("pattern").repeat(length)
            assertEquals(case.str("plaintext_sha256"), sha256Hex(plaintext))

            val padded = nip44.pad(plaintext)
            val prefix = case.getValue("prefix_len").jsonPrimitive.int
            assertEquals(prefix + case.getValue("padded_len").jsonPrimitive.int, padded.size, "$length bytes pad to")

            val payload = nip44.encryptWithNonce(plaintext, conversationKey, nonce).encodePayload()
            assertEquals(case.str("payload_sha256"), sha256Hex(payload), "$length bytes")
            assertEquals(plaintext, nip44.decrypt(payload, conversationKey))
        }
    }

    /**
     * `invalid.encrypt_msg_lengths` predates the extended prefix and lists 65536 and above with the
     * empty message. Since NIP-44 took the extension those lengths are valid (the table above), so
     * of the file's list only the empty message must still be refused.
     */
    @Test
    fun `an empty message cannot be encrypted`() {
        val lengths = invalid.getValue("encrypt_msg_lengths").jsonArray.map { it.jsonPrimitive.long }
        assertTrue(0L in lengths)
        assertTrue(lengths.filter { it != 0L }.all { it > 0xffff }, "every other length the file lists is past the u16 prefix: $lengths")

        assertFailsWith<Exception> { nip44.encryptWithNonce("", ByteArray(32) { 1 }, ByteArray(32) { 1 }) }
    }

    @Test
    fun `invalid keys give no conversation key`() {
        for (case in invalid.objects("get_conversation_key")) {
            assertFailsWith<Exception>(case.str("note")) { nip44.computeConversationKey(case.hex("sec1"), case.hex("pub2")) }
        }
    }

    @Test
    fun `invalid payloads do not decrypt`() {
        val cases = invalid.objects("decrypt")
        for (case in cases) {
            assertFailsWith<Exception>(case.str("note")) { nip44.decrypt(case.str("payload"), case.hex("conversation_key")) }
        }
        assertEquals(12, cases.size)
    }

    private companion object {
        /** From NIP-44, "Tests and code". */
        const val NIP44_VECTORS_SHA256 = "269ed0f69e4c192512cc779e78c555090cebc7c785b609e338a62afc3ce25040"
    }
}
