package mobi.giza.compose.nostr.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * docs/p2p-media-webtorrent.md, D10: the largest file a sender may send is one every receiver
 * fetches. The send limit is on plaintext and every fetch's cap is on ciphertext, so the
 * cipher's overhead is what separates the two.
 */
class MediaSizeBoundaryJvmTest {

    private val largest = ByteArray(MediaLifetimes.AUTO_FETCH_MAX_BYTES.toInt()) { it.toByte() }

    @Test
    fun `a file at the send limit, encrypted for a group, is within what a receiver fetches`() {
        assertTrue(MediaLifetimes.fetchesAutomatically(largest.size.toLong()))
        val sent = AttachmentCrypto.encryptForGroup(largest, ByteArray(32) { 7 }, "application/octet-stream", "big.bin")
        assertEquals(largest.size + MediaLifetimes.CIPHER_OVERHEAD_BYTES, sent.ciphertext.size.toLong())
        assertTrue(sent.ciphertext.size <= MediaLifetimes.AUTO_FETCH_MAX_CIPHERTEXT_BYTES)
    }

    @Test
    fun `a file at the send limit, encrypted for a NIP-17 chat, is within what a receiver fetches`() {
        val sent = AttachmentCrypto.encryptForNip17(largest, "application/octet-stream", "big.bin")
        assertEquals(largest.size + MediaLifetimes.CIPHER_OVERHEAD_BYTES, sent.ciphertext.size.toLong())
        assertTrue(sent.ciphertext.size <= MediaLifetimes.AUTO_FETCH_MAX_CIPHERTEXT_BYTES)
    }
}
