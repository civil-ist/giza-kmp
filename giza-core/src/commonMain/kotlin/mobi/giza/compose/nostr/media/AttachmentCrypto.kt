package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.aes.AESGCM
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.EncryptedMediaReferenceV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.appComponents.MarmotMediaType
import com.vitorpamplona.marmot.appComponents.MediaLocatorV2

/**
 * An attachment, encrypted and ready to seed and announce. docs/p2p-media-webtorrent.md, D1 and D7.
 *
 * [ciphertext] is what travels and what the torrent is made of; [plaintextSha256] and
 * [ciphertextSha256] are what the receiver checks. A NIP-17 attachment also carries its own
 * [nip17Cipher], whose key and nonce go in the kind-15 message's tags inside the gift wrap.
 */
class EncryptedAttachment(
    val ciphertext: ByteArray,
    val plaintextSha256: ByteArray,
    val ciphertextSha256: ByteArray,
    val nonce: ByteArray,
    /** The canonical media type, exactly as it went into key derivation. */
    val mediaType: String,
    val filename: String,
    val nip17Cipher: AESGCM? = null,
) {
    /** The `imeta` tag for a Marmot room, with these [locators] (torrent first, D3). */
    fun imetaTag(
        locators: List<MediaLocatorV2>,
        dim: String? = null,
        thumbhash: String? = null,
        /** A voice message's two fields, appended after marmot-kmp's (docs/voice-messages.md, D2). */
        voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta? = null,
    ): Array<String> =
        EncryptedMediaReferenceV2(
            locators = locators,
            ciphertextSha256 = ciphertextSha256,
            plaintextSha256 = plaintextSha256,
            nonce = nonce,
            mediaType = mediaType,
            filename = filename,
            dim = dim,
            thumbhash = thumbhash,
        ).toImetaTag().let { tag -> voice?.appendTo(tag) ?: tag }
}

object AttachmentCrypto {

    /**
     * encrypted-media-v2 for a Marmot room, under [mediaSecret]: the
     * `MLS-Exporter("marmot", "encrypted-media", 32)` of the epoch the message will be sent in.
     * marmot-kmp's code does the work; this only canonicalizes the media type first, as the spec
     * requires and the code refuses to do for you.
     */
    fun encryptForGroup(plaintext: ByteArray, mediaSecret: ByteArray, mediaType: String, filename: String): EncryptedAttachment {
        val canonical = requireNotNull(MarmotMediaType.canonicalize(mediaType)) { "not a media type Marmot accepts: '$mediaType'" }
        val result = EncryptedMediaV2.encrypt(plaintext, mediaSecret, canonical, filename)
        return EncryptedAttachment(
            ciphertext = result.ciphertext,
            plaintextSha256 = result.plaintextSha256,
            ciphertextSha256 = result.ciphertextSha256,
            nonce = result.nonce,
            mediaType = canonical,
            filename = filename,
        )
    }

    /** The plaintext of a Marmot attachment, checked against its `plaintext_sha256`. */
    fun decryptForGroup(ciphertext: ByteArray, mediaSecret: ByteArray, reference: EncryptedMediaReferenceV2): ByteArray =
        EncryptedMediaV2.decrypt(
            ciphertext = ciphertext,
            mediaSecret = mediaSecret,
            nonce = reference.nonce,
            plaintextSha256 = reference.plaintextSha256,
            mediaType = reference.mediaType,
            filename = reference.filename,
        )

    /** A kind-15 attachment for a NIP-17 room: AES-GCM under a key made for this one file. */
    fun encryptForNip17(plaintext: ByteArray, mediaType: String, filename: String): EncryptedAttachment {
        val cipher = AESGCM()
        val ciphertext = cipher.encrypt(plaintext)
        return EncryptedAttachment(
            ciphertext = ciphertext,
            plaintextSha256 = sha256(plaintext),
            ciphertextSha256 = sha256(ciphertext),
            nonce = cipher.nonce,
            mediaType = mediaType,
            filename = filename,
            nip17Cipher = cipher,
        )
    }

    /** The plaintext of a kind-15 attachment, under the key and nonce its message carried, checked against [plaintextSha256]. */
    fun decryptForNip17(ciphertext: ByteArray, key: ByteArray, nonce: ByteArray, plaintextSha256: ByteArray): ByteArray {
        val plaintext = AESGCM(key, nonce).decrypt(ciphertext)
        check(sha256(plaintext).contentEquals(plaintextSha256)) { "decrypted attachment does not hash to its original hash" }
        return plaintext
    }
}
