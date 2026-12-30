package mobi.giza.compose.mesh.noise

import com.vitorpamplona.crypto.chacha.ChaCha20Poly1305
import com.vitorpamplona.crypto.curve25519.X25519
import com.vitorpamplona.crypto.mac.MacInstance
import fr.acinq.bitcoin.Crypto

/** A static or ephemeral X25519 key pair. The private half never leaves this object except through [privateKey]. */
class NoiseKeyPair(privateKey: ByteArray, publicKey: ByteArray) {
    private val secret = privateKey.copyOf()
    val publicKey: ByteArray = publicKey.copyOf()

    init {
        require(privateKey.size == DH_LEN && publicKey.size == DH_LEN) { "X25519 keys are $DH_LEN bytes" }
    }

    /** For storage beside the device's other secrets (docs/storage-security.md). */
    fun privateKey(): ByteArray = secret.copyOf()

    /** Throws [IllegalArgumentException] for a small-order [remotePublic]; the handshake maps it to [NoiseException]. */
    internal fun dh(remotePublic: ByteArray): ByteArray = X25519.dh(secret, remotePublic)

    companion object {
        const val DH_LEN: Int = 32

        fun generate(): NoiseKeyPair = X25519.generateKeyPair().let { NoiseKeyPair(it.privateKey, it.publicKey) }

        fun fromPrivate(privateKey: ByteArray): NoiseKeyPair =
            NoiseKeyPair(privateKey, X25519.publicFromPrivate(privateKey))
    }
}

/** A handshake or transport message the session refuses. Never carries attacker bytes in its message. */
class NoiseException(message: String) : Exception(message)

/**
 * `Noise_XX_25519_ChaChaPoly_SHA256` (spec §9), written from the Noise specification, revision 34:
 *
 * ```
 * -> e
 * <- e, ee, s, es
 * -> s, se
 * ```
 *
 * bitchat sends empty payloads; the payload parameters exist so the standard test vectors can pin
 * this implementation (Phase 0 check 3). [finish] hands back the raw split keys, because bitchat's
 * transport is not plain Noise ([NoiseSession]).
 */
class NoiseHandshake private constructor(
    private val initiator: Boolean,
    private val s: NoiseKeyPair,
    private var e: NoiseKeyPair?,
    prologue: ByteArray,
) {
    private val symmetric = SymmetricState(PROTOCOL_NAME.encodeToByteArray())
    private var re: ByteArray? = null
    private var rs: ByteArray? = null
    private var step = 0

    init {
        symmetric.mixHash(prologue)
    }

    val isInitiator: Boolean get() = initiator
    val isFinished: Boolean get() = step == 3

    /** True when the next message is ours to write. */
    val isMyTurn: Boolean get() = !isFinished && (step % 2 == 0) == initiator

    /** The peer's static key once message 2 (initiator) or 3 (responder) has been read. */
    val remoteStatic: ByteArray? get() = rs?.copyOf()

    fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        if (!isMyTurn) throw NoiseException("not our turn to write")
        return try {
            writeStep(payload)
        } catch (x: IllegalArgumentException) {
            // A peer's small-order key makes the DH all zeros: message 2's `ee` meets message 1's `e`
            // here, on the write side, before any tag could refuse it.
            throw NoiseException("handshake message rejected")
        }
    }

    private fun writeStep(payload: ByteArray): ByteArray {
        val out = ArrayList<ByteArray>()
        when (step) {
            0 -> { // -> e
                val ephemeral = e ?: NoiseKeyPair.generate().also { e = it }
                out += ephemeral.publicKey
                symmetric.mixHash(ephemeral.publicKey)
            }
            1 -> { // <- e, ee, s, es
                val ephemeral = e ?: NoiseKeyPair.generate().also { e = it }
                out += ephemeral.publicKey
                symmetric.mixHash(ephemeral.publicKey)
                symmetric.mixKey(ephemeral.dh(re!!))
                out += symmetric.encryptAndHash(s.publicKey)
                symmetric.mixKey(s.dh(re!!))
            }
            2 -> { // -> s, se
                out += symmetric.encryptAndHash(s.publicKey)
                symmetric.mixKey(s.dh(re!!))
            }
        }
        out += symmetric.encryptAndHash(payload)
        step++
        return out.fold(ByteArray(0)) { acc, b -> acc + b }
    }

    /** Reads the peer's next message and returns its payload. Throws [NoiseException] on anything malformed. */
    fun readMessage(message: ByteArray): ByteArray {
        if (isFinished || isMyTurn) throw NoiseException("not our turn to read")
        var o = 0
        fun take(n: Int): ByteArray {
            if (o + n > message.size) throw NoiseException("handshake message too short")
            return message.copyOfRange(o, o + n).also { o += n }
        }
        try {
            when (step) {
                0 -> { // -> e
                    re = take(DH_LEN).also { symmetric.mixHash(it) }
                }
                1 -> { // <- e, ee, s, es
                    re = take(DH_LEN).also { symmetric.mixHash(it) }
                    symmetric.mixKey(e!!.dh(re!!))
                    rs = symmetric.decryptAndHash(take(DH_LEN + TAG_LEN))
                    symmetric.mixKey(e!!.dh(rs!!))
                }
                2 -> { // -> s, se
                    rs = symmetric.decryptAndHash(take(DH_LEN + TAG_LEN))
                    symmetric.mixKey(e!!.dh(rs!!))
                }
            }
            val payload = symmetric.decryptAndHash(message.copyOfRange(o, message.size))
            step++
            return payload
        } catch (x: IllegalArgumentException) {
            // A small-order key (all-zero DH) or a failed tag.
            throw NoiseException("handshake message rejected")
        }
    }

    /** The handshake hash, for channel binding. */
    val handshakeHash: ByteArray get() = symmetric.h.copyOf()

    /** The split keys once all three messages are done: ours to send with first. */
    fun finish(): NoiseSession {
        if (!isFinished) throw NoiseException("handshake not finished")
        val (k1, k2) = symmetric.split()
        return if (initiator) NoiseSession(k1, k2, rs!!, handshakeHash) else NoiseSession(k2, k1, rs!!, handshakeHash)
    }

    companion object {
        const val PROTOCOL_NAME: String = "Noise_XX_25519_ChaChaPoly_SHA256"
        private const val DH_LEN = NoiseKeyPair.DH_LEN
        private const val TAG_LEN = 16

        fun initiator(static: NoiseKeyPair, prologue: ByteArray = ByteArray(0)) = NoiseHandshake(true, static, null, prologue)

        fun responder(static: NoiseKeyPair, prologue: ByteArray = ByteArray(0)) = NoiseHandshake(false, static, null, prologue)

        /** With a fixed ephemeral key: for the specification's test vectors only. */
        internal fun withEphemeral(initiator: Boolean, static: NoiseKeyPair, ephemeral: NoiseKeyPair, prologue: ByteArray) =
            NoiseHandshake(initiator, static, ephemeral, prologue)
    }
}

/** The Noise SymmetricState with ChaChaPoly and SHA-256. */
private class SymmetricState(protocolName: ByteArray) {
    var h: ByteArray = if (protocolName.size <= HASH_LEN) protocolName.copyOf(HASH_LEN) else Crypto.sha256(protocolName)
    private var ck: ByteArray = h.copyOf()
    private var k: ByteArray? = null
    private var n: Long = 0

    fun mixHash(data: ByteArray) {
        h = Crypto.sha256(h + data)
    }

    fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = hkdf2(ck, ikm)
        ck = newCk
        k = tempK
        n = 0
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val key = k
        val out = if (key == null) plaintext.copyOf() else ChaCha20Poly1305.encrypt(plaintext, h, nonce(n++), key)
        mixHash(out)
        return out
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val key = k
        val out = if (key == null) {
            ciphertext.copyOf()
        } else {
            ChaCha20Poly1305.decryptOrNull(ciphertext, h, nonce(n), key) ?: throw IllegalArgumentException("tag")
        }
        if (key != null) n++
        mixHash(ciphertext)
        return out
    }

    fun split(): Pair<ByteArray, ByteArray> = hkdf2(ck, ByteArray(0))

    companion object {
        const val HASH_LEN = 32
    }
}

/** Noise's HKDF with two outputs: `temp = HMAC(ck, ikm)`, `o1 = HMAC(temp, 0x01)`, `o2 = HMAC(temp, o1 ‖ 0x02)`. */
internal fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
    val temp = hmacSha256(chainingKey, ikm)
    val o1 = hmacSha256(temp, byteArrayOf(1))
    val o2 = hmacSha256(temp, o1 + byteArrayOf(2))
    return o1 to o2
}

internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    MacInstance("HmacSHA256", key).run {
        update(data)
        doFinal()
    }

/** Noise's ChaChaPoly nonce: four zero bytes, then the counter as a little-endian u64. */
internal fun nonce(counter: Long): ByteArray {
    val b = ByteArray(12)
    for (i in 0 until 8) b[4 + i] = (counter ushr (8 * i)).toByte()
    return b
}
