package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal

/**
 * Separates the two distinct cryptographic roles a member plays during confederation key
 * ceremonies, confederation threshold signing, and cross-group inbox bridging:
 *
 * - [hostKeySeed]: 32-byte device-local secret used to derive deterministic per-seat
 *   ChillDKG/FROST host keys (`ConfederationRosterBuilder.hostSecretKey`). For local
 *   identities this is the raw Nostr private key; for NIP-46 remote-signer identities it is
 *   the device-local `hostKeySeed` persisted in `remote-signers.dat`.
 * - [signer]: Suspending [NostrSigner] that signs Nostr events (`30381..30387`, `30390..30399`,
 *   and NIP-4E kind `13` seals) and encrypts carried inbox envelopes (`nip44Encrypt`) as the
 *   user's personal Nostr identity — either locally or via NIP-46 (Amber).
 */
class ConfederationActor(
    val hostKeySeed: ByteArray,
    val signer: NostrSigner,
) {
    val userPublicKey: HexKey get() = signer.pubKey

    /**
     * True when signing happens in-process without network or human approval latency.
     * Remote NIP-46 signers return false so callers avoid holding Room's single SQLite writer
     * connection across remote signing round-trips.
     */
    val isLocalSigner: Boolean get() = signer is NostrSignerInternal

    init {
        require(hostKeySeed.size == 32) { "hostKeySeed must be 32 bytes" }
    }

    /** Never leak secrets into logs. */
    override fun toString(): String = "ConfederationActor(pubKey=$userPublicKey, key=<redacted>)"

    companion object {
        /** Wraps a local Nostr private key as both [hostKeySeed] and local [NostrSignerInternal]. */
        fun local(nostrPrivateKey: ByteArray): ConfederationActor = ConfederationActor(
            hostKeySeed = nostrPrivateKey,
            signer = NostrSignerInternal(KeyPair(privKey = nostrPrivateKey)),
        )
    }
}
