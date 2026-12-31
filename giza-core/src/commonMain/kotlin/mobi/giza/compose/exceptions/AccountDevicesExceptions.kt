package mobi.giza.compose.exceptions

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.managers.MarmotGroupFactory.AccountDevicesBlocker

/**
 * A room cannot require `marmot.group.account-devices.v1` (`0x800d`) yet, for [blocker]: the
 * activation commit would be invalid (app-components/account-devices-v1.md, "Activation in an
 * existing group"). Its own type so a caller can say what activation waits on, and so MDK's
 * `account_devices_activation_refused` has something to match that is not a sentence. Still an
 * [IllegalStateException], as the refusal it replaces was.
 */
class AccountDevicesActivationRefusedException(val blocker: AccountDevicesBlocker) : IllegalStateException(messageFor(blocker)) {
    private companion object {
        fun messageFor(blocker: AccountDevicesBlocker): String = when (blocker) {
            AccountDevicesBlocker.ALREADY_ACTIVE -> "This group already supports several devices per account"
            AccountDevicesBlocker.LEGACY_PROFILE -> "Only a current-profile room can enable multi-device support"
            AccountDevicesBlocker.MEMBER_NOT_ADVERTISING -> "A member's app doesn't support several devices per account yet"
            AccountDevicesBlocker.LEAF_CARRIES_DATA -> "A member's device has to update before this group can support several devices per account"
            AccountDevicesBlocker.ACCOUNT_DEVICE_LIMIT -> "An account has more devices in this group than multi-device support allows"
        }
    }
}

/**
 * An admin-gated operation asked of a device whose account is not an admin of the room. An
 * [IllegalArgumentException], as the precondition it replaces was, so existing callers still catch it.
 */
class NotGroupAdminException(message: String) : IllegalArgumentException(message)

/**
 * Adding a device would leave [account] with more than `max_leaves_per_account` leaves in a room
 * that requires `0x800d`, which every member would refuse as an invalid state. Checked before the
 * commit is staged so the refusal names the account rather than an invariant.
 */
class AccountDeviceLimitException(val account: HexKey, val leaves: Int, val limit: Int) :
    IllegalStateException("That account would have $leaves devices in this group; the most it can have is $limit")
