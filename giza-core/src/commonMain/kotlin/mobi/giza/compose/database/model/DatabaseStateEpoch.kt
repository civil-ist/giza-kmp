package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * Authenticated monotonic state-epoch singleton stored inside `aux.db` and cross-checked against
 * out-of-DB platform key storage (`AndroidKeyStore` key-alias ratcheting on Android, Keychain
 * `ThisDeviceOnly` monotonic state on iOS, and authenticated sidecar anchor on JVM/Desktop) to
 * detect full-database snapshot rollbacks across FROST partial signatures and MLS state advances (H3).
 */
@Entity
data class DatabaseStateEpoch(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    val epoch: Long,
    val stateMac: String,
) {
    companion object {
        const val SINGLETON_ID: Int = 0
    }
}
