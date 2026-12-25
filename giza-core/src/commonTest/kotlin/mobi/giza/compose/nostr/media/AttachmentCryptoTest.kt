package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** docs/p2p-media-webtorrent.md, D1, D7 and Phase 5: what a sender does to a file before it travels. */
class AttachmentCryptoTest {

    private val photo = Random(3).nextBytes(10_000)
    private val mediaSecret = ByteArray(32) { it.toByte() }

    @Test
    fun `a Marmot attachment round trips through marmot-kmp - with a canonical media type`() {
        val sent = AttachmentCrypto.encryptForGroup(photo, mediaSecret, "Image/JPEG; q=1", "photo.jpg")
        assertEquals("image/jpeg", sent.mediaType)
        assertContentEquals(sha256(sent.ciphertext), sent.ciphertextSha256)

        val tag = sent.imetaTag(MediaLocators.forSending(ByteArray(20), null))
        val reference = EncryptedMediaV2.parseImetaTag(tag)
        assertContentEquals(photo, AttachmentCrypto.decryptForGroup(sent.ciphertext, mediaSecret, reference))
        assertFailsWith<Exception> { AttachmentCrypto.decryptForGroup(sent.ciphertext, ByteArray(32), reference) }
    }

    @Test
    fun `a NIP-17 attachment has its own key - and opens only under it`() {
        val sent = AttachmentCrypto.encryptForNip17(photo, "image/jpeg", "photo.jpg")
        val cipher = assertNotNull(sent.nip17Cipher)
        assertContentEquals(photo, AttachmentCrypto.decryptForNip17(sent.ciphertext, cipher.keyBytes, cipher.nonce, sent.plaintextSha256))
        assertFailsWith<Exception> { AttachmentCrypto.decryptForNip17(sent.ciphertext, ByteArray(32), cipher.nonce, sent.plaintextSha256) }
    }

    @Test
    fun `JPEG loses its Exif - XMP and comments - and keeps everything else byte for byte`() {
        fun segment(marker: Int, body: ByteArray) =
            byteArrayOf(0xFF.toByte(), marker.toByte(), ((body.size + 2) shr 8).toByte(), (body.size + 2).toByte()) + body
        val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val app0 = segment(0xE0, "JFIF\u0000".encodeToByteArray())
        val exif = segment(0xE1, "Exif\u0000\u0000GPS 51.5N 0.1W".encodeToByteArray())
        val comment = segment(0xFE, "taken at home".encodeToByteArray())
        val dqt = segment(0xDB, ByteArray(65) { 1 })
        val scan = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 0x12, 0x34, 0xFF.toByte(), 0xD9.toByte())

        val stripped = MediaSanitizer.stripMetadata(soi + app0 + exif + comment + dqt + scan, "image/jpeg")
        assertContentEquals(soi + app0 + dqt + scan, stripped)
    }

    @Test
    fun `PNG loses its text and Exif chunks - and a file that does not parse is sent as it is`() {
        fun chunk(type: String, body: ByteArray) =
            byteArrayOf((body.size shr 24).toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) +
                type.encodeToByteArray() + body + ByteArray(4)
        val signature = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdr = chunk("IHDR", ByteArray(13))
        val text = chunk("tEXt", "Author\u0000me".encodeToByteArray())
        val exif = chunk("eXIf", ByteArray(8))
        val idat = chunk("IDAT", ByteArray(20) { 7 })
        val iend = chunk("IEND", ByteArray(0))

        assertContentEquals(signature + ihdr + idat + iend, MediaSanitizer.stripMetadata(signature + ihdr + text + exif + idat + iend, "image/png"))

        val broken = signature + byteArrayOf(0, 0, 0x10, 0)
        assertContentEquals(broken, MediaSanitizer.stripMetadata(broken, "image/png"))
        assertContentEquals(photo, MediaSanitizer.stripMetadata(photo, "application/pdf"))
    }
}
