package mobi.giza.compose.mesh.wire

import com.vitorpamplona.crypto.curve25519.Ed25519

/**
 * Ed25519 packet signatures (spec §5). The signed bytes are the frame in canonical form: TTL 0, no
 * signature, RSR clear, padded to its bucket. TTL is zeroed because relays decrement it and RSR is
 * cleared because relays set it; everything else, compressed payload bytes included, is covered.
 *
 * A verifier builds the preimage from the payload bytes as received ([WirePayload]), never by
 * compressing the payload again, so a frame from another platform's encoder still verifies here.
 */
object PacketSigning {
    fun preimage(packet: MeshPacket): ByteArray = packet.copy(ttl = 0, signature = null, isRsr = false).encode()

    fun sign(packet: MeshPacket, key: MeshSigningKey): MeshPacket =
        packet.copy(signature = key.sign(preimage(packet)))

    fun verify(packet: MeshPacket, signingPublicKey: ByteArray): Boolean {
        val signature = packet.signature ?: return false
        val preimage = try {
            preimage(packet)
        } catch (_: MeshWireException) {
            return false
        }
        return Ed25519.verify(preimage, signature, signingPublicKey)
    }
}

/** A device's Ed25519 announce key. The seed never leaves this object except through [seed]. */
class MeshSigningKey private constructor(private val privateKey: ByteArray) {
    val publicKey: ByteArray get() = privateKey.copyOfRange(SEED_SIZE, 2 * SEED_SIZE)

    /** The 32-byte seed, for storage alongside the device's other secrets. */
    fun seed(): ByteArray = privateKey.copyOfRange(0, SEED_SIZE)

    fun sign(message: ByteArray): ByteArray = Ed25519.sign(message, privateKey)

    companion object {
        private const val SEED_SIZE = 32

        fun generate(): MeshSigningKey = MeshSigningKey(Ed25519.generateKeyPair().privateKey)

        fun fromSeed(seed: ByteArray): MeshSigningKey {
            require(seed.size == SEED_SIZE) { "an Ed25519 seed is $SEED_SIZE bytes" }
            val withPlaceholder = seed + ByteArray(SEED_SIZE)
            return MeshSigningKey(seed + Ed25519.publicFromPrivate(withPlaceholder))
        }
    }
}
