package mobi.giza.compose.database.model

import androidx.room3.Entity

@Entity(primaryKeys = ["ownerPublicKey", "name"])
data class MarmotDeviceGroupBlob(
    val ownerPublicKey: String,
    val name: String,
    val bytes: ByteArray,
)

@Entity(primaryKeys = ["ownerPublicKey", "nostrGroupId"])
data class MarmotDeviceGroupState(
    val ownerPublicKey: String,
    val nostrGroupId: String,
    val state: ByteArray? = null,
    val senderRatchet: ByteArray? = null,
    val convergenceWindow: ByteArray? = null,
)

/**
 * Legacy per-epoch retained former-epoch secrets table for one owner's hidden device group.
 *
 * Retained in Room schema v68 for backward compatibility with pre-existing single-branch rows and
 * legacy fallback reads. Active multi-branch, ordered epoch history across same-epoch convergence
 * rewinds is persisted in `MarmotDeviceGroupBlob` under `retained_epochs:<nostrGroupId>`, and both
 * `ownerPublicKey` and `nostrGroupId` are canonicalized to lowercase hex.
 */
@Entity(primaryKeys = ["ownerPublicKey", "nostrGroupId", "epoch"])
data class MarmotDeviceGroupRetainedEpoch(
    val ownerPublicKey: String,
    val nostrGroupId: String,
    val epoch: Long,
    val record: ByteArray,
)
