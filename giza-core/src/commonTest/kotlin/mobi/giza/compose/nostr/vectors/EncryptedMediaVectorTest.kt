package mobi.giza.compose.nostr.vectors

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import mobi.giza.compose.nostr.media.AttachmentCrypto

/**
 * An `encrypted-media-v2` attachment MDK encrypted (`marmot-app upload_encrypted_media`, with a
 * fixed media secret standing in for the epoch's exporter), as marmot-ts recorded it: the `imeta`
 * tag a White Noise member sends, the ciphertext it uploads, and the group's media policy.
 *
 * The filename is not ASCII on purpose. It feeds both the key derivation and the AEAD's
 * associated data as UTF-8, so a reader that normalized or re-encoded it would derive another
 * key and fail to open the file.
 */
class EncryptedMediaVectorTest {
    private val root = MarmotVectorFixtures.MEDIA_V2.root()
    private val tag = root.strings("tag").toTypedArray()
    private val ciphertext = root.string("encrypted").hexToByteArray()

    @Test
    fun `MDK's imeta tag parses, and the app writes it back identically`() {
        val reference = EncryptedMediaV2.parseImetaTag(tag)

        assertEquals("text/plain", reference.mediaType)
        assertEquals("caf\u00e9.txt", reference.filename)
        assertContentEquals(tag, reference.toImetaTag())
    }

    @Test
    fun `the app opens MDK's ciphertext to the plaintext MDK encrypted`() {
        val reference = EncryptedMediaV2.parseImetaTag(tag)

        assertEquals(reference.ciphertextSha256.toHexKey(), sha256(ciphertext).toHexKey())

        val plaintext = AttachmentCrypto.decryptForGroup(ciphertext, root.string("mediaSecret").hexToByteArray(), reference)

        assertEquals(root.string("plaintext"), plaintext.toHexKey())
    }

    @Test
    fun `MDK's media policy decodes, and re-encodes to the same bytes`() {
        val policyBytes = root.string("policy").hexToByteArray()

        val policy = EncryptedMediaPolicyV2.decode(policyBytes)

        assertEquals(EncryptedMediaV2.VERSION, policy.mediaFormat)
        assertEquals(listOf("https://example.com/media"), policy.endpointsFor(EncryptedMediaPolicyV2.INITIAL_LOCATOR_KIND).map { it.serverRoot })
        assertEquals(root.string("policy"), policy.encode().toHexKey())
    }
}
