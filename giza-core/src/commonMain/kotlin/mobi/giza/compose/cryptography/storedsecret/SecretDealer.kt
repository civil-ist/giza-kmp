package mobi.giza.compose.cryptography.storedsecret

import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.secp256k1.Secp256k1
import mobi.giza.compose.cryptography.threshold.ThresholdEcdh

/**
 * The dealer's half of storing a secret with the group (docs/group-stored-secrets.md).
 *
 * Every scalar operation is libsecp256k1's, through bitcoin-kmp: addition of shares and of
 * public shares, nothing else. Nothing here combines shares, and nothing here ever will: the
 * one place a dealt secret is whole is the dealer's device, before it deals.
 */
object SecretDealer {
    /**
     * [secret] split `t`-of-`n` on a polynomial nobody else can predict.
     *
     * BIP 445's dealer is deterministic: its coefficients are a hash of the secret and the
     * index, and do not depend on `n` (Phase 0, check 1). The same nsec stored with two groups
     * would put both on one polynomial, and storing it again would hand out the same shares. So
     * the dealer adds two more deals, of a random `z` and of `−z`. Their constant terms cancel,
     * so the key stays [secret]'s; their other coefficients are hashes of `z`, which nobody
     * but this call ever holds, so the sum is a polynomial nobody could have computed in
     * advance. This is D4 as built, in place of a refresh after the deal.
     *
     * @param blind 32 fresh random bytes, the `z`. A caller passes randomness; a test may pass
     *   a constant to reproduce a deal.
     * @throws IllegalStateException if the sum is not a valid key, which only a library fault
     *   could cause.
     */
    fun deal(secret: PrivateKey, n: Int, t: Int, blind: ByteArray): KeyMaterial {
        require(blind.size == 32) { "the blind is 32 bytes" }
        require(secret.isValid()) { "not a key" }
        val z = PrivateKey(ByteVector32(blind))
        require(z.isValid()) { "the blind is not a scalar; draw another" }

        val base = Frost.trustedDealerKeygen(secret, n, t)
        val plus = Frost.trustedDealerKeygen(z, n, t)
        val minus = Frost.trustedDealerKeygen(-z, n, t)

        val shares = (0 until n).map { base.secretShares[it] + plus.secretShares[it] + minus.secretShares[it] }
        val publicShares = (0 until n).map { base.publicShares[it] + plus.publicShares[it] + minus.publicShares[it] }
        val material = KeyMaterial(base.thresholdPublicKey, shares, publicShares, t)
        check(material.isValid()) { "the blinded deal is not a key" }
        return material
    }

    /**
     * Whether [share] is participant [id]'s share of a key whose public table is [publicShares]:
     * the table lies on one polynomial of degree `t − 1` through [thresholdPublicKey], and the
     * share is the table's entry. What every holder checks before keeping anything (D6).
     */
    fun checks(thresholdPublicKey: PublicKey, publicShares: List<PublicKey>, threshold: Int, id: Int, share: PrivateKey): Boolean = runCatching {
        if (id !in publicShares.indices || !share.isValid()) return false
        // BIP 445's ValidateThresholdInfo, on the public half alone: KeyMaterial insists on
        // every secret share beside the table, which a holder has one of.
        Secp256k1.frostThresholdInfoValidate(
            thresholdPublicKey.value.toByteArray(),
            publicShares.map { it.value.toByteArray() }.toTypedArray(),
            threshold,
        ) && share.publicKey() == publicShares[id]
    }.getOrDefault(false)
}

/**
 * A secret sealed under a key the group can only open together (docs/group-stored-secrets.md,
 * *Any other secret*).
 *
 * ```
 * seal:  R = r·G,  Z = r·K,  ciphertext = NIP-44 v2(plaintext, conversationKey(Z))
 * open:  Z = k·R, which t holders compute as Σ λᵢ·(sᵢ·R) without anyone holding k
 * ```
 *
 * The data key is `ThresholdEcdh.conversationKey(Z)`, NIP-44's HKDF-extract over `Z`'s
 * x-coordinate. `R` is fresh per secret, so the key is too.
 */
object SecretCapsule {
    /** The largest plaintext a secret may be, in UTF-8 bytes (D11). */
    const val MAX_PLAINTEXT_BYTES = 8 * 1024

    private val nip44 = Nip44v2()

    class Sealed(val capsule: PublicKey, val ciphertext: String)

    /**
     * [plaintext] sealed to [key], with [r] as the ephemeral scalar. The caller draws [r] fresh
     * and forgets it; nothing here keeps it.
     */
    fun seal(plaintext: String, key: PublicKey, r: PrivateKey): Sealed {
        require(plaintext.encodeToByteArray().size <= MAX_PLAINTEXT_BYTES) { "A stored secret is at most $MAX_PLAINTEXT_BYTES bytes" }
        require(r.isValid()) { "not a scalar" }
        val conversationKey = ThresholdEcdh.conversationKey(key * r)
        return Sealed(r.publicKey(), nip44.encrypt(plaintext, conversationKey).encodePayload())
    }

    /** The plaintext, from the combined point `Z`, or null when it does not open. */
    fun open(ciphertext: String, z: PublicKey): String? =
        runCatching { nip44.decrypt(ciphertext, ThresholdEcdh.conversationKey(z)) }.getOrNull()
}
