package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.DeviceGroupRouter
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.DeviceUnlinkReason
import mobi.giza.compose.managers.RemoteFrostSigningDecision
import mobi.giza.compose.managers.RemoteFrostSigningStatus
import mobi.giza.compose.managers.RemoteSigningRequestItem

enum class DeviceActionFeedback {
    AUTH_CANCELLED,
    AUTH_UNAVAILABLE,
    AUTH_CONTEXT_CHANGED,
    AUTH_FAILED,
    SIGNER_TIMED_OUT,
    SIGNER_REJECTED,
    SIGNER_UNAVAILABLE,
    ACTION_FAILED,
}

data class DevicesUIState(
    val profilePublicKey: String,
    val isEligibleForDeviceGroups: Boolean = false,
    val isOptedIn: Boolean = false,
    val snapshot: DeviceGroupSnapshot? = null,
    val actionInProgress: Boolean = false,
    val selectedDeviceSlot: HexKey? = null,
    val feedback: DeviceActionFeedback? = null,
)

interface DeviceGroupOperations {
    val ownerPublicKey: HexKey
    val state: StateFlow<DeviceGroupSnapshot>

    suspend fun refresh(): Boolean
    suspend fun tick()
    suspend fun startPairing(): HexKey
    suspend fun confirmNewDevice(): Boolean
    suspend fun rejectNewDeviceSas(): Boolean
    suspend fun cancelNewDevicePairing(): Boolean
    suspend fun resetNewDevicePairingUi()
    suspend fun confirmExistingDevice(sessionId: HexKey, label: String): Boolean
    suspend fun rejectIncomingPairing(sessionId: HexKey): Boolean
    suspend fun declineIncomingPairing(sessionId: HexKey): Boolean
    suspend fun dismissIncomingPrompt(sessionId: HexKey)
    suspend fun renameDevice(slot: HexKey, newLabel: String): Boolean
    suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean): Boolean
    suspend fun setBringHistory(slot: HexKey, bringHistory: Boolean): Boolean
    suspend fun removeDevice(slot: HexKey): Boolean
    suspend fun removeDevice(slot: HexKey, reason: DeviceUnlinkReason): Boolean =
        if (reason == DeviceUnlinkReason.THIN_DEVICE) removeDevice(slot) else false
    suspend fun setAllowRemoteFrostApproval(slot: HexKey, allowed: Boolean): Boolean = false
    suspend fun requestRemoteFrostSigning(
        sessionId: String,
        chatRoomId: String,
        dkgSessionId: String,
        orderedItemEventIds: List<HexKey>,
        decision: RemoteFrostSigningDecision,
    ): RemoteSigningRequestItem? = null
    suspend fun confirmPendingRemoteFrostSigning(requestId: HexKey): Boolean = false
    suspend fun rejectPendingRemoteFrostSigning(requestId: HexKey): Boolean = false
    suspend fun dismissShareRotationObligation(dkgSessionId: String): Boolean = false
    suspend fun completeLocalUnlink(): Boolean
}

class RouterDeviceGroupOperations(
    private val router: DeviceGroupRouter,
) : DeviceGroupOperations {
    override val ownerPublicKey: HexKey
        get() = router.state.value.ownerPublicKey

    override val state: StateFlow<DeviceGroupSnapshot>
        get() = router.state

    override suspend fun refresh(): Boolean = router.refresh()
    override suspend fun tick() = router.tick()
    override suspend fun startPairing(): HexKey = router.startPairing()
    override suspend fun confirmNewDevice(): Boolean = router.confirmNewDevice()
    override suspend fun rejectNewDeviceSas(): Boolean = router.rejectNewDeviceSas()
    override suspend fun cancelNewDevicePairing(): Boolean = router.cancelNewDevicePairing()
    override suspend fun resetNewDevicePairingUi() = router.resetNewDevicePairingUi()
    override suspend fun confirmExistingDevice(sessionId: HexKey, label: String): Boolean =
        router.confirmExistingDevice(sessionId, label)
    override suspend fun rejectIncomingPairing(sessionId: HexKey): Boolean = router.rejectIncomingPairing(sessionId)
    override suspend fun declineIncomingPairing(sessionId: HexKey): Boolean = router.declineIncomingPairing(sessionId)
    override suspend fun dismissIncomingPrompt(sessionId: HexKey) = router.dismissIncomingPrompt(sessionId)
    override suspend fun renameDevice(slot: HexKey, newLabel: String): Boolean = router.renameDevice(slot, newLabel)
    override suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean): Boolean =
        router.setKeepWhileInactive(slot, keepWhileInactive)
    override suspend fun setBringHistory(slot: HexKey, bringHistory: Boolean): Boolean =
        router.setBringHistory(slot, bringHistory)
    override suspend fun removeDevice(slot: HexKey): Boolean = router.removeDevice(slot)
    override suspend fun removeDevice(slot: HexKey, reason: DeviceUnlinkReason): Boolean =
        router.removeDevice(slot, reason)
    override suspend fun setAllowRemoteFrostApproval(slot: HexKey, allowed: Boolean): Boolean =
        router.setAllowRemoteFrostApproval(slot, allowed)
    override suspend fun requestRemoteFrostSigning(
        sessionId: String,
        chatRoomId: String,
        dkgSessionId: String,
        orderedItemEventIds: List<HexKey>,
        decision: RemoteFrostSigningDecision,
    ): RemoteSigningRequestItem? = router.requestRemoteFrostSigning(
        sessionId = sessionId,
        chatRoomId = chatRoomId,
        dkgSessionId = dkgSessionId,
        orderedItemEventIds = orderedItemEventIds,
        decision = decision,
    )
    override suspend fun confirmPendingRemoteFrostSigning(requestId: HexKey): Boolean {
        val status = router.confirmPendingRemoteFrostSigning(requestId) ?: return false
        return status == RemoteFrostSigningStatus.EXECUTED_APPROVED ||
            status == RemoteFrostSigningStatus.EXECUTED_DECLINED
    }
    override suspend fun rejectPendingRemoteFrostSigning(requestId: HexKey): Boolean =
        router.rejectPendingRemoteFrostSigning(requestId)
    override suspend fun dismissShareRotationObligation(dkgSessionId: String): Boolean =
        router.dismissShareRotationObligation(dkgSessionId)
    override suspend fun completeLocalUnlink(): Boolean = router.completeLocalUnlink()
}

interface DeviceGroupGateway {
    val activeIdentity: StateFlow<Identity?>
    val optedInPublicKeys: StateFlow<Set<String>>
    val activeOperations: StateFlow<DeviceGroupOperations?>

    fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean)
}

class RuntimeDeviceGroupGateway(
    private val runtime: GizaRuntime,
    scope: CoroutineScope = runtime.ioScope,
) : DeviceGroupGateway {
    override val activeIdentity: StateFlow<Identity?>
        get() = runtime.activeIdentity

    override val optedInPublicKeys: StateFlow<Set<String>>
        get() = runtime.deviceGroupOptIns

    override val activeOperations: StateFlow<DeviceGroupOperations?> =
        runtime.activeDeviceGroupRouter
            .map { router -> router?.let(::RouterDeviceGroupOperations) }
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = runtime.activeDeviceGroupRouter.value?.let(::RouterDeviceGroupOperations),
            )

    override fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) {
        runtime.setDeviceGroupOptIn(publicKey, enabled)
    }
}
