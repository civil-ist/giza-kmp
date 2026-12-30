package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip19Bech32.bech32.Bech32
import com.vitorpamplona.quartz.nip19Bech32.toNpub
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.MeshPacket
import mobi.giza.compose.mesh.wire.MeshWireException
import mobi.giza.compose.mesh.wire.MessageType
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.decodeUtf8OrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A bitchat private message (spec §8.2, D14), the plaintext of Noise payload `0x01`: TLVs `0x00`
 * message id and `0x01` content, one-byte lengths, each at most 255 bytes. That is all Giza sends, to
 * stock clients and Sonar alike. It reads more than it sends, as Sonar does: unknown one-byte TLVs
 * are skipped, and Sonar's two-byte-length forms (`0x02`, `0x03`) and reply parents (`0x04`, `0x05`)
 * are understood, because a Sonar that saw Giza's `0x53` takes it for Sonar and may use them.
 */
data class BitchatPrivateMessage(val messageId: String, val content: String, val replyTo: String? = null) {
    /** The legacy encoding; fails for a field over 255 bytes, as both reference encoders refuse. */
    fun encode(): ByteArray {
        val id = messageId.encodeToByteArray()
        val body = content.encodeToByteArray()
        if (id.size > LEGACY_MAX_FIELD_BYTES || body.size > LEGACY_MAX_FIELD_BYTES) {
            throw MeshWireException("a private message field over $LEGACY_MAX_FIELD_BYTES bytes")
        }
        return byteArrayOf(T_ID.toByte(), id.size.toByte()) + id + byteArrayOf(T_CONTENT.toByte(), body.size.toByte()) + body
    }

    /** The whole Noise plaintext: `[0x01][TLV]`. */
    fun toPlaintext(): ByteArray = NoisePayloadType.frame(NoisePayloadType.PRIVATE_MESSAGE, encode())

    companion object {
        const val LEGACY_MAX_FIELD_BYTES: Int = 255
        private const val T_ID = 0x00
        private const val T_CONTENT = 0x01
        private const val T_ID_LONG = 0x02
        private const val T_CONTENT_LONG = 0x03
        private const val T_REPLY = 0x04
        private const val T_REPLY_LONG = 0x05

        fun decode(data: ByteArray): BitchatPrivateMessage {
            var o = 0
            var id: String? = null
            var content: String? = null
            var reply: String? = null
            while (o + 2 <= data.size) {
                val t = data[o++].toInt() and 0xFF
                val long = t == T_ID_LONG || t == T_CONTENT_LONG || t == T_REPLY_LONG
                val len = if (long) {
                    if (o + 2 > data.size) throw MeshWireException("truncated long TLV length")
                    (((data[o].toInt() and 0xFF) shl 8) or (data[o + 1].toInt() and 0xFF)).also { o += 2 }
                } else {
                    (data[o].toInt() and 0xFF).also { o += 1 }
                }
                if (o + len > data.size) throw MeshWireException("TLV length overruns the payload")
                val value = data.copyOfRange(o, o + len).decodeUtf8OrNull()
                o += len
                when (t) {
                    T_ID, T_ID_LONG -> id = value
                    T_CONTENT, T_CONTENT_LONG -> content = value
                    T_REPLY, T_REPLY_LONG -> reply = value?.takeIf { it.isNotEmpty() }
                }
            }
            return BitchatPrivateMessage(
                id ?: throw MeshWireException("private message without id"),
                content ?: throw MeshWireException("private message without content"),
                reply,
            )
        }

        /**
         * Splits long text into messages a stock client can read (Sonar's rule): pieces of at most 255
         * bytes on UTF-8 boundaries, ids `id`, `id#2`, `id#3` …, so the first part's receipt still maps
         * to the message the person wrote.
         */
        fun splitForLegacy(messageId: String, content: String): List<BitchatPrivateMessage> {
            if (content.encodeToByteArray().size <= LEGACY_MAX_FIELD_BYTES) return listOf(BitchatPrivateMessage(messageId, content))
            val pieces = ArrayList<String>()
            val current = StringBuilder()
            var bytes = 0
            var i = 0
            while (i < content.length) {
                val cp = if (content[i].isHighSurrogate() && i + 1 < content.length) content.substring(i, i + 2) else content.substring(i, i + 1)
                val n = cp.encodeToByteArray().size
                if (bytes + n > LEGACY_MAX_FIELD_BYTES) {
                    pieces += current.toString()
                    current.clear()
                    bytes = 0
                }
                current.append(cp)
                bytes += n
                i += cp.length
            }
            if (current.isNotEmpty()) pieces += current.toString()
            return pieces.mapIndexed { index, piece -> BitchatPrivateMessage(if (index == 0) messageId else "$messageId#${index + 1}", piece) }
        }
    }
}

/** Delivered (`0x03`) and read (`0x02`) receipts: the raw UTF-8 message id, no TLV. */
object BitchatReceipts {
    fun delivered(messageId: String): ByteArray = NoisePayloadType.frame(NoisePayloadType.DELIVERED, messageId.encodeToByteArray())

    fun read(messageId: String): ByteArray = NoisePayloadType.frame(NoisePayloadType.READ_RECEIPT, messageId.encodeToByteArray())

    fun messageIdOf(body: ByteArray): String? = body.decodeUtf8OrNull()?.takeIf { it.isNotEmpty() }
}

/**
 * bitchat's favourite notification (check 11): a private message whose content is
 * `[FAVORITED]:<npub>:<k>:<s>:<b>`, where `k` and `s` are the sender's Noise static and Ed25519 keys
 * and `b` a BIP-340 signature by the npub's key over `SHA256("bitchat-invite-v1" ‖ k ‖ s)`, all
 * base64url. Stock iOS will not bind a bare npub, so Giza always signs. Unfavouriting is
 * `[UNFAVORITED]:<npub>`. The npub is Giza's nearby key, never the profile's (D14).
 */
@OptIn(ExperimentalEncodingApi::class)
object BitchatFavorites {
    private const val FAVORITED = "[FAVORITED]:"
    private const val UNFAVORITED = "[UNFAVORITED]"
    private val DOMAIN = "bitchat-invite-v1".encodeToByteArray()
    private val B64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /** What a verified `[FAVORITED]` says: who, and the mesh keys their npub vouched for. */
    class Claim(val npubHex: HexKey, noise: ByteArray, signing: ByteArray) {
        val noisePublicKey: ByteArray = noise.copyOf()
        val signingPublicKey: ByteArray = signing.copyOf()
    }

    fun digest(noise: ByteArray, signing: ByteArray): ByteArray = Crypto.sha256(DOMAIN + noise + signing)

    fun favorited(nearbySecret: ByteArray, noise: ByteArray, signing: ByteArray): String {
        val secret = PrivateKey(nearbySecret)
        val npub = secret.publicKey().xOnly().value.toByteArray().toNpub()
        val signature = Crypto.signSchnorr(ByteVector32(digest(noise, signing)), secret, null).toByteArray()
        return "$FAVORITED$npub:${B64.encode(noise)}:${B64.encode(signing)}:${B64.encode(signature)}"
    }

    fun unfavorited(nearbyPublicHex: HexKey): String = "$UNFAVORITED:${nearbyPublicHex.hexToByteArray().toNpub()}"

    fun isUnfavorite(content: String): Boolean = content.startsWith("$UNFAVORITED:")

    /**
     * The claim in [content], when its signature verifies and, if [expectedNoise] is given, the keys
     * are the session's. A bare npub, a bad signature or another session's keys give null.
     */
    fun parse(content: String, expectedNoise: ByteArray? = null): Claim? {
        if (!content.startsWith(FAVORITED)) return null
        val parts = content.split(':')
        if (parts.size < 5) return null
        val npubHex = runCatching { Bech32.decodeBytes(parts[1]).second.toHexKey() }.getOrNull()?.takeIf { it.length == 64 } ?: return null
        val noise = runCatching { B64.decode(parts[2]) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val signing = runCatching { B64.decode(parts[3]) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val signature = runCatching { B64.decode(parts[4]) }.getOrNull()?.takeIf { it.size == 64 } ?: return null
        if (expectedNoise != null && !expectedNoise.contentEquals(noise)) return null
        val verified = runCatching {
            Crypto.verifySignatureSchnorr(ByteVector32(digest(noise, signing)), fr.acinq.bitcoin.ByteVector64(signature), XonlyPublicKey(ByteVector32(npubHex.hexToByteArray())))
        }.getOrDefault(false)
        return if (verified) Claim(npubHex, noise, signing) else null
    }
}

/**
 * bitchat's NIP-17 embedding (`NostrEmbeddedBitChat`): a kind 14 rumor whose content is `bitchat1:`
 * and base64url, no padding, of an unsigned `0x11` packet whose payload is the plaintext
 * `[NoisePayloadType][body]`. The gift wrap does the encrypting; the packet never is. Receipts travel
 * the same way with `0x03` or `0x02` and the message id.
 */
@OptIn(ExperimentalEncodingApi::class)
object BitchatNostrEmbedding {
    const val PREFIX: String = "bitchat1:"
    private const val MAX_PACKET_BYTES = 2 * 1024 * 1024
    private val B64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    class Embedded(val senderId: MeshId, val recipientId: MeshId?, val type: Int, body: ByteArray, val timestampMs: Long) {
        val body: ByteArray = body.copyOf()
    }

    fun encode(senderId: MeshId, recipientId: MeshId?, timestampMs: Long, plaintext: ByteArray): String {
        val packet = MeshPacket(
            type = MessageType.NOISE_ENCRYPTED, ttl = 7, timestamp = timestampMs, senderId = senderId,
            recipientId = recipientId, payload = plaintext,
        )
        return PREFIX + B64.withPadding(Base64.PaddingOption.ABSENT).encode(packet.encode())
    }

    fun decode(content: String): Embedded? {
        if (!content.startsWith(PREFIX)) return null
        val encoded = content.removePrefix(PREFIX)
        if (encoded.length > (MAX_PACKET_BYTES + 2) / 3 * 4) return null
        val raw = runCatching { B64.decode(encoded) }.getOrNull() ?: return null
        val packet = MeshPacket.decodeOrNull(raw)?.takeIf { it.type == MessageType.NOISE_ENCRYPTED } ?: return null
        val (type, body) = NoisePayloadType.split(packet.payload) ?: return null
        return Embedded(packet.senderId, packet.recipientId, type, body, packet.timestamp)
    }
}

/**
 * bitchat's legacy private envelope (check 11), which both stock clients use for a seal and wrap
 * until a peer has sent them standard NIP-44: `v2:` and base64url of `nonce24 ‖ ciphertext ‖ tag`,
 * XChaCha20-Poly1305 with no associated data, keyed by HKDF-SHA256 (empty salt, info `nip44-v2`,
 * 32 bytes) over the 33-byte compressed point of the ECDH. That point's parity byte is in the key,
 * and an x-only sender key has two liftings, so both are tried. Giza only opens these; it always
 * sends NIP-44, after which the peer answers in kind.
 */
@OptIn(ExperimentalEncodingApi::class)
object BitchatLegacyEnvelope {
    const val PREFIX: String = "v2:"
    private const val MAX_CONTENT_BYTES = 256 * 1024
    private val B64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
    private val INFO = "nip44-v2".encodeToByteArray()

    fun isLegacy(content: String): Boolean = content.startsWith(PREFIX)

    private fun key(secret: ByteArray, xOnly: ByteArray, parity: Byte): ByteArray {
        val point = fr.acinq.bitcoin.PublicKey(fr.acinq.bitcoin.ByteVector(byteArrayOf(parity) + xOnly)).times(PrivateKey(secret))
        val hkdf = com.vitorpamplona.crypto.kdf.Hkdf()
        return hkdf.expand(hkdf.extract(point.value.toByteArray(), ByteArray(0)), INFO, 32)
    }

    /** The plaintext, or null for anything that is not a legacy envelope between these two keys. */
    fun open(content: String, recipientSecret: ByteArray, senderPublicKey: HexKey): ByteArray? {
        if (!isLegacy(content) || content.length > MAX_CONTENT_BYTES) return null
        val data = runCatching { B64.decode(content.removePrefix(PREFIX)) }.getOrNull()?.takeIf { it.size > 24 + 16 } ?: return null
        val sender = runCatching { senderPublicKey.hexToByteArray() }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val nonce = data.copyOfRange(0, 24)
        val sealed = data.copyOfRange(24, data.size)
        for (parity in byteArrayOf(0x02, 0x03)) {
            val k = runCatching { key(recipientSecret, sender, parity) }.getOrNull() ?: continue
            com.vitorpamplona.crypto.chacha.XChaCha20Poly1305.decryptOrNull(sealed, ByteArray(0), nonce, k)?.let { return it }
        }
        return null
    }

    /** For tests: what a stock client would send. */
    internal fun seal(plaintext: ByteArray, senderSecret: ByteArray, recipientPublicKey: HexKey, nonce: ByteArray): String {
        val k = key(senderSecret, recipientPublicKey.hexToByteArray(), 0x02)
        val sealed = com.vitorpamplona.crypto.chacha.XChaCha20Poly1305.encrypt(plaintext, ByteArray(0), nonce, k)
        return PREFIX + B64.withPadding(Base64.PaddingOption.ABSENT).encode(nonce + sealed)
    }
}
