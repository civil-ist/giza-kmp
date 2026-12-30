package mobi.giza.compose.mesh.noise

import com.vitorpamplona.crypto.chacha.ChaCha20Poly1305

/**
 * An established bitchat Noise session (spec §9). The transport is not plain Noise: both stock
 * clients frame every message with its nonce,
 *
 * ```
 * [ nonce: u32 big-endian ][ ChaCha20-Poly1305(key, 00000000 ‖ LE64(nonce), aad = ∅) ‖ tag ]
 * ```
 *
 * and the receiver decrypts with the extracted nonce against a 1024-entry sliding window, so a lost
 * or reordered BLE frame does not kill the session. Window and counter move only after a successful
 * open. A sender reaching `2^32 − 2` must rekey ([needsRekey]). Not thread-safe: the engine owns it
 * under its lock.
 */
class NoiseSession internal constructor(
    sendKey: ByteArray,
    receiveKey: ByteArray,
    remoteStatic: ByteArray,
    handshakeHash: ByteArray,
) {
    private val send = sendKey.copyOf()
    private val receive = receiveKey.copyOf()
    private var sendingNonce = 0L
    private var highestReceived = 0L
    private val window = BooleanArray(REPLAY_WINDOW_SIZE)

    /** The peer's authenticated static key: its peer id derives from this (spec §6). */
    val remoteStatic: ByteArray = remoteStatic.copyOf()
    val handshakeHash: ByteArray = handshakeHash.copyOf()

    val needsRekey: Boolean get() = sendingNonce > MAX_NONCE

    fun encrypt(plaintext: ByteArray): ByteArray {
        if (needsRekey) throw NoiseException("nonce exhausted; rekey")
        val n = sendingNonce
        val ciphertext = ChaCha20Poly1305.encrypt(plaintext, ByteArray(0), nonce(n), send)
        sendingNonce++
        return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + ciphertext
    }

    fun decrypt(message: ByteArray): ByteArray {
        if (message.size < NONCE_PREFIX_BYTES + TAG_BYTES) throw NoiseException("transport message too short")
        val n = ((message[0].toLong() and 0xFF) shl 24) or ((message[1].toLong() and 0xFF) shl 16) or
            ((message[2].toLong() and 0xFF) shl 8) or (message[3].toLong() and 0xFF)
        if (!isValidNonce(n)) throw NoiseException("replayed or stale nonce")
        val plaintext = ChaCha20Poly1305.decryptOrNull(
            message.copyOfRange(NONCE_PREFIX_BYTES, message.size), ByteArray(0), nonce(n), receive,
        ) ?: throw NoiseException("transport message failed authentication")
        markSeen(n)
        return plaintext
    }

    private fun isValidNonce(received: Long): Boolean {
        if (highestReceived >= REPLAY_WINDOW_SIZE && received <= highestReceived - REPLAY_WINDOW_SIZE) return false
        if (received > highestReceived) return true
        return !window[(highestReceived - received).toInt()]
    }

    private fun markSeen(received: Long) {
        if (received > highestReceived) {
            val shift = received - highestReceived
            if (shift >= REPLAY_WINDOW_SIZE) {
                window.fill(false)
            } else {
                for (bit in REPLAY_WINDOW_SIZE - 1 downTo shift.toInt()) window[bit] = window[bit - shift.toInt()]
                for (bit in 0 until shift.toInt()) window[bit] = false
            }
            highestReceived = received
            window[0] = true
        } else {
            window[(highestReceived - received).toInt()] = true
        }
    }

    companion object {
        const val REPLAY_WINDOW_SIZE: Int = 1024
        const val NONCE_PREFIX_BYTES: Int = 4
        const val TAG_BYTES: Int = 16

        /** `UInt32.max − 1`: the Android bound, and iOS's four-byte truncation comes to the same. */
        const val MAX_NONCE: Long = 0xFFFF_FFFFL - 1

        /** For tests and vectors: a session straight from split keys. */
        internal fun fromKeys(send: ByteArray, receive: ByteArray, remoteStatic: ByteArray) =
            NoiseSession(send, receive, remoteStatic, ByteArray(32))
    }
}
