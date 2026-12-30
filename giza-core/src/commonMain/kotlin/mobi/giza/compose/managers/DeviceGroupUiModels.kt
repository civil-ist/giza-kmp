package mobi.giza.compose.managers

import com.vitorpamplona.marmot.features.devicePairing.CancelReason
import com.vitorpamplona.marmot.features.devicePairing.PairingEndReason
import com.vitorpamplona.marmot.features.devicePairing.SasEmoji
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/** One of the seven SAS verification emoji from Matrix's 64-entry table. */
data class SasEmojiSymbol(
    val number: Int,
    val emoji: String,
    val description: String,
) {
    companion object {
        fun of(entry: SasEmoji): SasEmojiSymbol = SasEmojiSymbol(
            number = entry.number,
            emoji = entry.emoji,
            description = entry.description,
        )
    }
}

/** Terminal end reason for a device-linking session. */
enum class DeviceLinkEndReason {
    CANCELLED,
    DECLINED,
    CANCELLED_ELSEWHERE,
    CODES_DIFFER,
    VERIFICATION_FAILED,
    TIMED_OUT,
    ANSWERED_ELSEWHERE,
    CANNOT_LINK,
    LINK_FAILED,
    PUBLISH_FAILED,
    ;

    companion object {
        fun of(reason: PairingEndReason): DeviceLinkEndReason = when (reason) {
            PairingEndReason.UserCancelled -> CANCELLED
            PairingEndReason.MismatchedCode -> CODES_DIFFER
            PairingEndReason.MismatchedCommitment,
            PairingEndReason.MismatchedConfirm,
            PairingEndReason.InvalidKey -> VERIFICATION_FAILED
            PairingEndReason.Timeout -> TIMED_OUT
            PairingEndReason.AnsweredElsewhere -> ANSWERED_ELSEWHERE
            is PairingEndReason.Cancelled -> when (reason.reason) {
                CancelReason.MISMATCHED_CODE -> CODES_DIFFER
                CancelReason.TIMEOUT -> TIMED_OUT
                CancelReason.MISMATCHED_COMMITMENT,
                CancelReason.MISMATCHED_CONFIRM -> VERIFICATION_FAILED
                CancelReason.CANNOT_LINK -> CANNOT_LINK
                else -> CANCELLED_ELSEWHERE
            }
        }
    }
}

/** Display status of a device entry in the roster. */
enum class DeviceRosterStatus {
    ACTIVE,
    INACTIVE,
    FINISHING_LINK,
    BEING_REMOVED,
    MOVED,
}

/** Path chosen when unlinking a device (D4-C). */
enum class DeviceUnlinkReason {
    /** Thin device holding zero FROST shares: immediate unlink with no rotation prompt. */
    THIN_DEVICE,

    /** Share-holding device that was retired and safely wiped: calm optional rotation reminder. */
    RETIRED_AND_WIPED,

    /** Share-holding device lost, stolen, or compromised: urgent Share Refresh required. */
    LOST_OR_COMPROMISED,
}

/** Urgency of a queued FROST Share Refresh obligation created when a custodian device was unlinked. */
enum class FrostRotationUrgency {
    /** Calm optional reminder (device was retired & wiped). */
    RECOMMENDED_RETIRED,

    /** Urgent required rotation (device was lost or compromised). */
    URGENT_COMPROMISED,
}

/** One keyed room's FROST share custody summary across linked device slots. */
data class FrostCustodyRoomSummary(
    val dkgSessionId: String,
    val chatRoomId: String,
    val roomName: String,
    val custodians: Set<HexKey>,
    val generation: Int = 0,
)

/** One room flagged for FROST Share Refresh after unlinking a share-holding device. */
data class FrostShareRotationObligation(
    val dkgSessionId: String,
    val chatRoomId: String,
    val roomName: String,
    val removedSlot: HexKey,
    val removedDeviceLabel: String,
    val urgency: FrostRotationUrgency,
    val flaggedAt: Long,
    val baseGeneration: Int = 0,
)

/** Decision carried by a `frost-remote-sign-v1` intent from a thin device to its custody anchor. */
enum class RemoteFrostSigningDecision {
    APPROVE,
    DECLINE,
}

/** Lifecycle status of a remote FROST signing intent. */
enum class RemoteFrostSigningStatus {
    SENT_AWAITING_ANCHOR,
    ANCHOR_OFFLINE,
    AWAITING_ANCHOR_CONFIRMATION,
    EXECUTED_APPROVED,
    EXECUTED_DECLINED,
    REJECTED_POLICY,
    REJECTED_DIGEST_MISMATCH,
    REJECTED_UNKNOWN_SESSION,
    REJECTED_ALREADY_DECIDED,
    REJECTED_EXPIRED,
    REJECTED_REPLAY,
    REJECTED_NOT_CUSTODIAN,
    REJECTED_UNTRUSTED_SENDER,
    REJECTED_BY_ANCHOR_USER,
    EXPIRED,
    ;

    val isTerminal: Boolean
        get() = when (this) {
            SENT_AWAITING_ANCHOR,
            ANCHOR_OFFLINE,
            AWAITING_ANCHOR_CONFIRMATION -> false
            else -> true
        }
}

/** Outbound remote signing intent tracked on a linked thin device. */
data class RemoteSigningRequestItem(
    val requestId: HexKey,
    val sessionId: String,
    val chatRoomId: String,
    val dkgSessionId: String,
    val targetCustodianSlot: HexKey,
    val targetDeviceLabel: String,
    val decision: RemoteFrostSigningDecision,
    val itemEventIdsDigest: HexKey,
    val itemCount: Int,
    val createdAt: Long,
    val expiresAt: Long,
    val status: RemoteFrostSigningStatus,
    val statusDetail: String? = null,
    val updatedAt: Long,
)

/** Validated inbound remote signing intent awaiting explicit local confirmation on the Custody Anchor. */
data class PendingAnchorRemoteSigningItem(
    val requestId: HexKey,
    val senderSlot: HexKey,
    val senderLabel: String,
    val sessionId: String,
    val chatRoomId: String,
    val dkgSessionId: String,
    val roomName: String,
    val decision: RemoteFrostSigningDecision,
    val itemEventIdsDigest: HexKey,
    val itemCount: Int,
    val receivedAt: Long,
    val expiresAt: Long,
)

/** Roster entry mapped for the Devices UI. */
data class LinkedDeviceItem(
    val slot: HexKey,
    val label: String,
    val client: String,
    val platform: String,
    val linkedAt: Long,
    val lastActiveAt: Long?,
    val status: DeviceRosterStatus,
    val keepWhileInactive: Boolean,
    val isThisDevice: Boolean,
    val canRemove: Boolean,
    val bringHistory: Boolean = true,
    val frostCustodyRooms: List<FrostCustodyRoomSummary> = emptyList(),
    val allowRemoteFrostApproval: Boolean = false,
) {
    val holdsFrostShares: Boolean
        get() = frostCustodyRooms.isNotEmpty()
}

/** Observable phase of this device acting as the new device being linked. */
sealed interface NewDevicePairingPhase {
    data object Idle : NewDevicePairingPhase

    data class WaitingForAnswer(
        val sessionId: HexKey,
        val requestPendingAck: Boolean = false,
    ) : NewDevicePairingPhase

    data class Comparing(
        val sessionId: HexKey,
        val emojis: List<SasEmojiSymbol>,
        val otherDeviceConfirmed: Boolean = false,
        val revealPendingAck: Boolean = false,
    ) : NewDevicePairingPhase

    data class WaitingForOtherDevice(val sessionId: HexKey) : NewDevicePairingPhase

    data class WaitingForWelcome(
        val sessionId: HexKey,
        val confirmPendingAck: Boolean = false,
    ) : NewDevicePairingPhase

    /** Welcome was ingested, waiting for this device's first selected device-group Commit to apply. */
    data class FinishingFirstCommit(val sessionId: HexKey?) : NewDevicePairingPhase

    /** Shown ONLY after the new device's first selected device-group Commit has completed. */
    data class Linked(val sessionId: HexKey?) : NewDevicePairingPhase

    data class Ended(
        val sessionId: HexKey?,
        val reason: DeviceLinkEndReason,
    ) : NewDevicePairingPhase
}

/** State of an incoming link request seen by an existing linked/founding device. */
sealed interface IncomingLinkRequestState {
    data object Preparing : IncomingLinkRequestState

    data class Comparing(
        val emojis: List<SasEmojiSymbol>,
        val canApprove: Boolean,
    ) : IncomingLinkRequestState

    data object CompetingRequests : IncomingLinkRequestState

    data class RateLimited(val retryAt: Long) : IncomingLinkRequestState

    data class WaitingForNewDeviceConfirm(
        val confirmPendingAck: Boolean = false,
    ) : IncomingLinkRequestState

    /** Approval & Welcome sent; waiting for the new device's first device-group Commit. */
    data object WaitingForFirstCommit : IncomingLinkRequestState

    /** Shown ONLY after the new device's first selected device-group Commit completed. */
    data object Linked : IncomingLinkRequestState

    data class Ended(val reason: DeviceLinkEndReason) : IncomingLinkRequestState
}

/** One incoming link request tracked by this device. */
data class IncomingLinkRequestItem(
    val sessionId: HexKey,
    val slot: HexKey?,
    val requestedAt: Long,
    val state: IncomingLinkRequestState,
) {
    val isLive: Boolean
        get() = state !is IncomingLinkRequestState.Linked && state !is IncomingLinkRequestState.Ended
}

/** Error reading device-group state (never treated as an empty roster). */
enum class DeviceGroupReadError {
    STATE_READ_FAILED,
    MISSING_ROSTER,
    ENGINE_RETIRED,
}

/** Why an existing room cannot synchronize across linked devices. */
enum class UnsyncedChatReason {
    LEGACY_PROFILE,
    ACCOUNT_DEVICES_NOT_ENABLED,
    CLOSED_OR_LEFT,
    NON_MLS_NIP17,
}

/** One unsynchronized room with an explicit user-facing explanation. */
data class UnsyncedChatSyncItem(
    val chatRoomId: String,
    val name: String,
    val reason: UnsyncedChatReason,
    val isNotesToSelf: Boolean = false,
)

/**
 * Truthful summary of ordinary chat synchronization for the active profile's device group.
 *
 * [syncedChatCount] counts active local current-profile MLS chats that have `AccountDevicesV1`
 * enabled (multi-device sync capability), not confirmed sibling admission for every device.
 * [remainingExpectedChats] tracks compatible chats still awaited from sibling devices.
 */
data class DeviceChatSyncSummary(
    val syncedChatCount: Int = 0,
    val remainingExpectedChats: Long? = null,
    val unsyncedChats: List<UnsyncedChatSyncItem> = emptyList(),
)

/** Honest snapshot of device-group canonical history sync state for one profile. */
data class DeviceGroupHistoryStatus(
    val owedHistoryCount: Int = 0,
    val keptDeliveryCount: Int = 0,
    val pendingOutboundDeliveryCount: Int = 0,
    val incompleteHistoryChatIds: Set<HexKey> = emptySet(),
    val hasRecoveryError: Boolean = false,
) {
    val hasIncompleteHistory: Boolean
        get() = incompleteHistoryChatIds.isNotEmpty()

    val isSyncing: Boolean
        get() = owedHistoryCount > 0 || keptDeliveryCount > 0 || pendingOutboundDeliveryCount > 0

    val hasPendingWork: Boolean
        get() = hasRecoveryError || isSyncing
}

/** Immutable snapshot of device-group pairing and roster state for one profile. */
data class DeviceGroupSnapshot(
    val ownerPublicKey: HexKey,
    val ownSlot: HexKey? = null,
    val isLinked: Boolean = false,
    val isUnlinked: Boolean = false,
    val isFirstCommitPending: Boolean = false,
    val thisDevice: LinkedDeviceItem? = null,
    val otherDevices: List<LinkedDeviceItem> = emptyList(),
    val beingRemovedDevices: List<LinkedDeviceItem> = emptyList(),
    val newDevicePairing: NewDevicePairingPhase = NewDevicePairingPhase.Idle,
    val incomingRequests: List<IncomingLinkRequestItem> = emptyList(),
    val competingRequests: Boolean = false,
    val hasLoadedSuccessfully: Boolean = false,
    val readError: DeviceGroupReadError? = null,
    val historyStatus: DeviceGroupHistoryStatus = DeviceGroupHistoryStatus(),
    val chatSyncSummary: DeviceChatSyncSummary = DeviceChatSyncSummary(),
    val frostCustodyRooms: List<FrostCustodyRoomSummary> = emptyList(),
    val pendingShareRotations: List<FrostShareRotationObligation> = emptyList(),
    val pendingAnchorRemoteApprovals: List<PendingAnchorRemoteSigningItem> = emptyList(),
    val outboundRemoteSigningRequests: List<RemoteSigningRequestItem> = emptyList(),
) {
    val pendingIncomingRequestCount: Int
        get() = incomingRequests.count { it.isLive }
}
