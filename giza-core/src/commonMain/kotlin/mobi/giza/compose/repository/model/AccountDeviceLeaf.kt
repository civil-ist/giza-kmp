package mobi.giza.compose.repository.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * One leaf of this device's own account in a room: a device of the account that is in the group.
 * Every leaf of an account carries the same credential, so a device is told apart by its leaf's
 * [signatureKey], which is also how MDK names a device to a same-account Remove.
 */
data class AccountDeviceLeaf(
    val leafIndex: Int,
    val signatureKey: HexKey,
    /** Whether this is the leaf of the device asking. */
    val isThisDevice: Boolean,
)
