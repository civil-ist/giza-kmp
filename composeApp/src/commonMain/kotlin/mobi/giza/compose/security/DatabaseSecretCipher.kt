package mobi.giza.compose.security

import com.vitorpamplona.crypto.chacha.XChaCha20Poly1305
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import mobi.giza.compose.extensions.toHex
import okio.Buffer

/** Raised when the platform-backed database key cannot be loaded, authenticated, or created. */
open class DatabaseSecretKeyException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Raised when an encrypted database secret fails authentication, format, or key verification. */
class DatabaseSecretDecryptionException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Authenticated column-level encryption for sensitive MLS and FROST secrets stored in `aux.db`.
 *
 * Uses XChaCha20-Poly1305 (256-bit DEK, 192-bit random nonce per write, 128-bit Poly1305 tag)
 * with canonical length-prefixed Associated Data binding `(table, column, rowKey)` so a
 * ciphertext cannot be transplanted across rows or columns or tampered with offline.
 *
 * Never includes plaintext, ciphertext, or key bytes in exception messages or [toString].
 */
class DatabaseSecretCipher(dek: ByteArray) {
    private val keyBytes: ByteArray = dek.copyOf()

    @Volatile
    private var destroyed: Boolean = false

    init {
        require(keyBytes.size == KEY_BYTES) { "Database DEK must be $KEY_BYTES bytes" }
    }

    fun encryptText(
        plaintext: String,
        table: String,
        column: String,
        rowKey: String,
    ): String {
        val sealed = sealRaw(
            plaintext = plaintext.encodeToByteArray(),
            aad = buildAad(table, column, rowKey),
        )
        return TEXT_PREFIX + Base64.encode(sealed)
    }

    fun decryptText(
        ciphertext: String,
        table: String,
        column: String,
        rowKey: String,
    ): String {
        if (!ciphertext.startsWith(TEXT_PREFIX)) {
            throw DatabaseSecretDecryptionException(
                "Unencrypted or unsupported text secret in $table.$column",
            )
        }
        val encoded = ciphertext.substring(TEXT_PREFIX.length)
        val raw = try {
            Base64.decode(encoded)
        } catch (err: Exception) {
            throw DatabaseSecretDecryptionException(
                "Malformed base64 secret envelope in $table.$column",
                err,
            )
        }
        val plainBytes = openRaw(
            payload = raw,
            aad = buildAad(table, column, rowKey),
            table = table,
            column = column,
        )
        return plainBytes.decodeToString()
    }

    fun encryptBytes(
        plaintext: ByteArray,
        table: String,
        column: String,
        rowKey: String,
    ): ByteArray {
        val sealed = sealRaw(
            plaintext = plaintext,
            aad = buildAad(table, column, rowKey),
        )
        val out = ByteArray(BLOB_MAGIC.size + sealed.size)
        BLOB_MAGIC.copyInto(out, destinationOffset = 0)
        sealed.copyInto(out, destinationOffset = BLOB_MAGIC.size)
        return out
    }

    fun decryptBytes(
        ciphertext: ByteArray,
        table: String,
        column: String,
        rowKey: String,
    ): ByteArray {
        if (!isEncryptedBytes(ciphertext)) {
            throw DatabaseSecretDecryptionException(
                "Unencrypted or unsupported binary secret in $table.$column",
            )
        }
        val payload = ciphertext.copyOfRange(BLOB_MAGIC.size, ciphertext.size)
        return openRaw(
            payload = payload,
            aad = buildAad(table, column, rowKey),
            table = table,
            column = column,
        )
    }

    fun destroy() {
        destroyed = true
        keyBytes.fill(0)
    }

    /**
     * Computes a domain-separated HMAC-SHA256 under the database DEK for authenticating clear-field
     * protocol state rows (e.g. `FrostSigningSession` + `FrostSigningItem` commitments, H2).
     */
    fun computeMacHex(domain: String, payload: ByteArray): String {
        check(!destroyed) { "DatabaseSecretCipher has been destroyed" }
        val domainBytes = domain.encodeToByteArray()
        val message = Buffer()
            .writeInt(domainBytes.size)
            .write(domainBytes)
            .writeInt(payload.size)
            .write(payload)
            .readByteArray()
        return Digest.sha256().hmac(keyBytes, message, 64).toHex()
    }

    fun verifyMacHex(domain: String, payload: ByteArray, providedHex: String?): Boolean {
        if (providedHex.isNullOrEmpty()) return false
        val expected = computeMacHex(domain, payload)
        if (expected.length != providedHex.length) return false
        var diff = 0
        for (i in expected.indices) {
            diff = diff or (expected[i].code xor providedHex[i].code)
        }
        return diff == 0
    }

    override fun toString(): String = "DatabaseSecretCipher(<redacted>)"

    private fun sealRaw(plaintext: ByteArray, aad: ByteArray): ByteArray {
        check(!destroyed) { "DatabaseSecretCipher has been destroyed" }
        val nonce = RandomInstance.bytes(NONCE_BYTES)
        val ciphertextWithTag = XChaCha20Poly1305.encrypt(
            plaintext = plaintext,
            ad = aad,
            nonce = nonce,
            key = keyBytes,
        )
        val out = ByteArray(1 + NONCE_BYTES + ciphertextWithTag.size)
        out[0] = ENVELOPE_VERSION
        nonce.copyInto(out, destinationOffset = 1)
        ciphertextWithTag.copyInto(out, destinationOffset = 1 + NONCE_BYTES)
        return out
    }

    private fun openRaw(
        payload: ByteArray,
        aad: ByteArray,
        table: String,
        column: String,
    ): ByteArray {
        check(!destroyed) { "DatabaseSecretCipher has been destroyed" }
        if (payload.size < MIN_RAW_ENVELOPE_BYTES) {
            throw DatabaseSecretDecryptionException("Truncated secret envelope in $table.$column")
        }
        if (payload[0] != ENVELOPE_VERSION) {
            throw DatabaseSecretDecryptionException(
                "Unsupported secret envelope version ${payload[0].toInt() and 0xff} in $table.$column",
            )
        }
        val nonce = payload.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertextWithTag = payload.copyOfRange(1 + NONCE_BYTES, payload.size)
        return XChaCha20Poly1305.decryptOrNull(
            ciphertextWithTag = ciphertextWithTag,
            ad = aad,
            nonce = nonce,
            key = keyBytes,
        ) ?: throw DatabaseSecretDecryptionException(
            "Authentication failed for secret in $table.$column",
        )
    }

    companion object {
        const val KEY_BYTES: Int = 32
        const val NONCE_BYTES: Int = 24
        const val TAG_BYTES: Int = 16
        const val ENVELOPE_VERSION: Byte = 1
        const val TEXT_MAGIC_PREFIX: String = "giza-aead-v"
        const val TEXT_MAGIC_PREFIX_HEX: String = "67697A612D616561642D76"
        const val TEXT_PREFIX: String = "giza-aead-v1:"
        val BLOB_MAGIC: ByteArray = "GIZAENC1".encodeToByteArray()
        const val BLOB_MAGIC_HEX: String = "47495A41454E4331"

        private const val AAD_DOMAIN: String = "giza-db-secret-v1"
        private const val MIN_RAW_ENVELOPE_BYTES: Int = 1 + NONCE_BYTES + TAG_BYTES
        private const val MIN_BLOB_BYTES: Int = 8 + MIN_RAW_ENVELOPE_BYTES

        fun hasEncryptedTextPrefix(value: String): Boolean = value.startsWith(TEXT_MAGIC_PREFIX)

        fun isEncryptedText(value: String): Boolean {
            if (!value.startsWith(TEXT_PREFIX)) return false
            val raw = try {
                Base64.decode(value.substring(TEXT_PREFIX.length))
            } catch (_: Exception) {
                return false
            }
            return raw.size >= MIN_RAW_ENVELOPE_BYTES && raw[0] == ENVELOPE_VERSION
        }

        fun hasEncryptedBlobMagic(value: ByteArray): Boolean {
            if (value.size < BLOB_MAGIC.size) return false
            for (i in BLOB_MAGIC.indices) {
                if (value[i] != BLOB_MAGIC[i]) return false
            }
            return true
        }

        fun isEncryptedBytes(value: ByteArray): Boolean {
            if (value.size < MIN_BLOB_BYTES || !hasEncryptedBlobMagic(value)) return false
            return value[BLOB_MAGIC.size] == ENVELOPE_VERSION
        }

        private fun buildAad(table: String, column: String, rowKey: String): ByteArray {
            val tableBytes = table.encodeToByteArray()
            val columnBytes = column.encodeToByteArray()
            val rowKeyBytes = rowKey.encodeToByteArray()
            return Buffer()
                .writeUtf8(AAD_DOMAIN)
                .writeInt(tableBytes.size)
                .write(tableBytes)
                .writeInt(columnBytes.size)
                .write(columnBytes)
                .writeInt(rowKeyBytes.size)
                .write(rowKeyBytes)
                .readByteArray()
        }
    }
}
