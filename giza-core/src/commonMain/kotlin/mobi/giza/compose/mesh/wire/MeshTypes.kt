package mobi.giza.compose.mesh.wire

/**
 * The bitchat mesh's constants, as Sonar's `bitchat-protocol` crate pins them against both stock
 * clients (docs/bluetooth-mesh.md, D2). Values not named here still decode at the frame level and
 * are relayed by TTL; nothing above the frame acts on them.
 */
object MessageType {
    const val ANNOUNCE: Int = 0x01
    const val MESSAGE: Int = 0x02
    const val LEAVE: Int = 0x03
    const val COURIER_ENVELOPE: Int = 0x04
    const val NOISE_HANDSHAKE: Int = 0x10
    const val NOISE_ENCRYPTED: Int = 0x11
    const val FRAGMENT: Int = 0x20
    const val REQUEST_SYNC: Int = 0x21
    const val FILE_TRANSFER: Int = 0x22
    const val BOARD_POST: Int = 0x23
    const val PREKEY_BUNDLE: Int = 0x24
    const val GROUP_MESSAGE: Int = 0x25
    const val PING: Int = 0x26
    const val PONG: Int = 0x27
    const val NOSTR_CARRIER: Int = 0x28
    const val VOICE_FRAME: Int = 0x29
    const val ANNOUNCE_V2: Int = 0x2C

    /** Sonar's discovery announce (`'S'`): stock clients relay it by TTL and otherwise ignore it. */
    const val SONAR_ANNOUNCE: Int = 0x53
}

/** First byte of a decrypted `NOISE_ENCRYPTED` plaintext. */
object NoisePayloadType {
    const val PRIVATE_MESSAGE: Int = 0x01
    const val READ_RECEIPT: Int = 0x02
    const val DELIVERED: Int = 0x03
    const val GROUP_INVITE: Int = 0x06
    const val GROUP_KEY_UPDATE: Int = 0x07
    const val VOICE_FRAME: Int = 0x08

    /** A prerelease iOS alias for [PRIVATE_FILE]: accepted, never sent. */
    const val PRERELEASE_PRIVATE_FILE: Int = 0x09
    const val VERIFY_CHALLENGE: Int = 0x10
    const val VERIFY_RESPONSE: Int = 0x11
    const val VOUCH: Int = 0x12
    const val PRIVATE_FILE: Int = 0x20
    const val AUTHENTICATED_PEER_STATE: Int = 0x21

    /**
     * Giza's own payload (D3): only ever sent to a peer that proved it is Giza. Phase 0 check 2
     * found it free in both upstream registries and in Sonar's.
     */
    const val GIZA: Int = 0x47

    /**
     * Every value either stock client assigns (check 2, at iOS `0bfab455` and Android `a446eca1`), so
     * one never collides with a new upstream type: Android's video frame (`0x0A`) and iOS's route,
     * UWB and Wi-Fi bulk types (`0x22`–`0x25`) are named even though Giza handles none of them.
     */
    private val KNOWN: Set<Int> = setOf(
        PRIVATE_MESSAGE, READ_RECEIPT, DELIVERED, GROUP_INVITE, GROUP_KEY_UPDATE, VOICE_FRAME, 0x0A,
        VERIFY_CHALLENGE, VERIFY_RESPONSE, VOUCH, PRIVATE_FILE, AUTHENTICATED_PEER_STATE,
        0x22, 0x23, 0x24, 0x25, GIZA,
    )

    /** `[type][body]`, the framing both clients use for every Noise plaintext. */
    fun frame(type: Int, body: ByteArray): ByteArray = byteArrayOf(type.toByte()) + body

    /**
     * Splits a plaintext into its canonical type and body, or null for an empty plaintext or an
     * unassigned type, which both clients drop without ending the session (check 2). The prerelease
     * alias reads as [PRIVATE_FILE]. Unlike bitchat-android, `0x07` is known: iOS sends it.
     */
    fun split(plaintext: ByteArray): Pair<Int, ByteArray>? {
        if (plaintext.isEmpty()) return null
        val raw = plaintext[0].toInt() and 0xFF
        val type = if (raw == PRERELEASE_PRIVATE_FILE) PRIVATE_FILE else raw
        if (type !in KNOWN) return null
        return type to plaintext.copyOfRange(1, plaintext.size)
    }
}

/** Header flag bits, byte 11 of every frame. */
object PacketFlags {
    const val HAS_RECIPIENT: Int = 0x01
    const val HAS_SIGNATURE: Int = 0x02
    const val IS_COMPRESSED: Int = 0x04

    /** Meaningful only for version 2 and up; a v1 frame with the bit set reads as if it were clear. */
    const val HAS_ROUTE: Int = 0x08

    /** "Relayed via source route": set by relays, so outside the signature. */
    const val IS_RSR: Int = 0x10
}

/**
 * Decode ceilings per packet type, iOS's `PacketPayloadLimits` (spec §11). Enforced before any
 * allocation for the payload, so a hostile length field costs nothing.
 */
object PayloadLimits {
    /** The largest original/compressed ratio DEFLATE can produce. */
    const val MAX_DEFLATE_RATIO: Int = 1032
    const val MAX_FILE_CONTENT_BYTES: Int = 1024 * 1024
    const val MAX_FRAMED_FILE_BYTES: Int = MAX_FILE_CONTENT_BYTES + 18 + 2 * 0xFFFF + 16 + 8 + 8 + 64
    private const val FRAGMENT_BYTES = 1_280
    private const val CONTROL_BYTES = 4 * 1024
    private const val REQUEST_SYNC_BYTES = 8 * 1024
    private const val ENVELOPE_BYTES = 64 * 1024
    private const val TWICE_V1_FRAME_BYTES = 128 * 1024

    fun maxPayloadBytes(packetType: Int): Int = when (packetType) {
        MessageType.FILE_TRANSFER, MessageType.NOISE_ENCRYPTED -> MAX_FRAMED_FILE_BYTES
        MessageType.MESSAGE, MessageType.GROUP_MESSAGE -> TWICE_V1_FRAME_BYTES
        MessageType.COURIER_ENVELOPE, MessageType.NOSTR_CARRIER -> ENVELOPE_BYTES
        MessageType.REQUEST_SYNC -> REQUEST_SYNC_BYTES
        MessageType.FRAGMENT -> FRAGMENT_BYTES
        MessageType.ANNOUNCE, MessageType.ANNOUNCE_V2, MessageType.LEAVE, MessageType.BOARD_POST,
        MessageType.PREKEY_BUNDLE, MessageType.VOICE_FRAME, MessageType.NOISE_HANDSHAKE,
        MessageType.PING, MessageType.PONG -> CONTROL_BYTES
        else -> TWICE_V1_FRAME_BYTES
    }
}

/** A frame or payload the mesh refuses. Thrown by decoders; never carries attacker bytes in its message. */
class MeshWireException(message: String) : Exception(message)
