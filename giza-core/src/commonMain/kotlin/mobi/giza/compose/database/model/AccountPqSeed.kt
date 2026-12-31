package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * An account's 32-byte ML-DSA-44 seed `ξ`, the post-quantum half of its `0x8011` identity proof
 * (docs/post-quantum-ciphersuites.md, Phase 1). Encrypted at rest by `EncryptedAccountPqSeedDao`
 * like every other secret column, and never in a backup, as `account-identity-proof-v3.md` asks:
 * a device that loses it draws a new one, and peers see a key change.
 */
@Entity
data class AccountPqSeed(
    @PrimaryKey
    val publicKey: HexKey,
    val seed: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is AccountPqSeed && publicKey == other.publicKey && seed.contentEquals(other.seed)

    override fun hashCode(): Int = 31 * publicKey.hashCode() + seed.contentHashCode()

    override fun toString(): String = "AccountPqSeed(publicKey=$publicKey, seed=<redacted>)"
}
