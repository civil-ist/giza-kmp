package mobi.giza.compose.mesh.wire

/**
 * Sonar's discovery announce, payload of a signed `0x53` (Sonar's spec §8.6, D13). One-byte TLV
 * lengths except the BOLT12 offer's two. Giza sends only version, npub and capabilities, which keeps
 * the signed frame under 100 bytes and so never compressed (D2).
 *
 * What one says is a claim: it is signed by the mesh key, not by the npub, so anyone can claim any
 * npub (D13). Nothing here treats it as proof.
 */
class SonarAnnounce(
    npub: ByteArray,
    val capabilities: Int,
    val bip353: String? = null,
    val bolt12Offer: String? = null,
    val version: Int = VERSION,
) {
    val npub: ByteArray = npub.copyOf()

    init {
        require(npub.size == 32) { "an x-only npub is 32 bytes" }
    }

    fun encode(): ByteArray {
        val w = ByteWriter().u8(TLV_VERSION).u8(1).u8(version).u8(TLV_NPUB).u8(32).bytes(npub)
        bip353?.encodeToByteArray()?.takeIf { it.isNotEmpty() }?.let {
            if (it.size > 255) throw MeshWireException("bip353 over 255 bytes")
            w.u8(TLV_BIP353).u8(it.size).bytes(it)
        }
        w.u8(TLV_CAPABILITIES).u8(1).u8(capabilities)
        bolt12Offer?.encodeToByteArray()?.takeIf { it.isNotEmpty() }?.let {
            if (it.size > 0xFFFF) throw MeshWireException("offer over 65535 bytes")
            w.u8(TLV_BOLT12_OFFER).u16(it.size).bytes(it)
        }
        return w.toByteArray()
    }

    companion object {
        const val VERSION: Int = 1
        const val MARMOT_DM: Int = 0x01
        const val PAYMENTS: Int = 0x02
        const val CALLS: Int = 0x04
        private const val TLV_VERSION = 0x01
        private const val TLV_NPUB = 0x02
        private const val TLV_BIP353 = 0x03
        private const val TLV_CAPABILITIES = 0x04
        private const val TLV_BOLT12_OFFER = 0x05

        /** Skips unknown TLVs; refuses an unknown version, a missing or short npub, missing capabilities, or an overrun. */
        fun decode(data: ByteArray): SonarAnnounce {
            var version: Int? = null
            var npub: ByteArray? = null
            var bip353: String? = null
            var capabilities: Int? = null
            var offer: String? = null
            var o = 0
            while (o + 2 <= data.size) {
                val t = data[o].toInt() and 0xFF
                val (len, start) = if (t == TLV_BOLT12_OFFER) {
                    if (o + 3 > data.size) throw MeshWireException("truncated offer TLV")
                    (((data[o + 1].toInt() and 0xFF) shl 8) or (data[o + 2].toInt() and 0xFF)) to o + 3
                } else {
                    (data[o + 1].toInt() and 0xFF) to o + 2
                }
                if (start + len > data.size) throw MeshWireException("TLV length overruns the payload")
                val value = data.copyOfRange(start, start + len)
                o = start + len
                when (t) {
                    TLV_VERSION -> {
                        if (len != 1) throw MeshWireException("malformed version TLV")
                        version = value[0].toInt() and 0xFF
                    }
                    TLV_NPUB -> {
                        if (len != 32) throw MeshWireException("npub is not 32 bytes")
                        npub = value
                    }
                    TLV_BIP353 -> bip353 = value.decodeUtf8OrNull()
                    TLV_CAPABILITIES -> {
                        if (len != 1) throw MeshWireException("malformed capabilities TLV")
                        capabilities = value[0].toInt() and 0xFF
                    }
                    TLV_BOLT12_OFFER -> offer = value.decodeUtf8OrNull()
                }
            }
            if (version != VERSION) throw MeshWireException("unknown Sonar announce version")
            return SonarAnnounce(
                npub ?: throw MeshWireException("Sonar announce without npub"),
                capabilities ?: throw MeshWireException("Sonar announce without capabilities"),
                bip353, offer, VERSION,
            )
        }
    }
}
