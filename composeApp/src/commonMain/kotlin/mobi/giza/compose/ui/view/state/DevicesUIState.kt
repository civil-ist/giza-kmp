package mobi.giza.compose.ui.view.state

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mobi.giza.compose.ExperimentalFeatures
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.DeviceGroupRouter
import mobi.giza.compose.managers.DeviceGroupSnapshot

enum class DeviceActionFeedback {
    AUTH_CANCELLED,
    AUTH_UNAVAILABLE,
    AUTH_CONTEXT_CHANGED,
    AUTH_FAILED,
    ACTION_FAILED,
}

data class DevicesUIState(
    val profilePublicKey: String,
    val dogfoodUiAvailable: Boolean = false,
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
    suspend fun setAddToAllChats(slot: HexKey, addToAllChats: Boolean): Boolean = true
    suspend fun removeDevice(slot: HexKey): Boolean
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
    override suspend fun setAddToAllChats(slot: HexKey, addToAllChats: Boolean): Boolean =
        router.setAddToAllChats(slot, addToAllChats)
    override suspend fun removeDevice(slot: HexKey): Boolean = router.removeDevice(slot)
    override suspend fun completeLocalUnlink(): Boolean = router.completeLocalUnlink()
}

interface DeviceGroupGateway {
    val activeIdentity: StateFlow<Identity?>
    val optedInPublicKeys: StateFlow<Set<String>>
    val activeOperations: StateFlow<DeviceGroupOperations?>

    fun isDogfoodUiAvailable(): Boolean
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

    override fun isDogfoodUiAvailable(): Boolean = ExperimentalFeatures.deviceGroupsDogfoodUi

    override fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) {
        runtime.setDeviceGroupOptIn(publicKey, enabled)
    }
}
