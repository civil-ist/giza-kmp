package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.getPlatform
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.DeviceUnlinkReason
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.LocalAuthorizationAction
import mobi.giza.compose.security.LocalAuthorizationRequest
import mobi.giza.compose.security.LocalAuthorizationResult
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.ui.view.state.DeviceActionFeedback
import mobi.giza.compose.ui.view.state.DeviceGroupGateway
import mobi.giza.compose.ui.view.state.DeviceGroupOperations
import mobi.giza.compose.ui.view.state.DevicesUIState
import mobi.giza.compose.ui.view.state.RuntimeDeviceGroupGateway

private const val DEFAULT_NEW_DEVICE_LABEL = "Linked device"

@OptIn(ExperimentalCoroutinesApi::class)
class DevicesViewModel(
    private val profilePublicKey: String,
    private val gateway: DeviceGroupGateway,
    private val tickIntervalMs: Long = 15_000L,
    private val defaultDeviceLabel: () -> String = { getPlatform().defaultDeviceLabel },
) : ViewModel() {
    private val normalizedProfileKey = profilePublicKey.lowercase()
    private val actionMutex = Mutex()
    private val actionInProgress = MutableStateFlow(false)
    private val selectedDeviceSlot = MutableStateFlow<HexKey?>(null)
    private val feedback = MutableStateFlow<DeviceActionFeedback?>(null)

    private val snapshotFlow = gateway.activeOperations.flatMapLatest { ops ->
        if (ops != null && ops.ownerPublicKey.equals(normalizedProfileKey, ignoreCase = true)) {
            ops.state
        } else {
            flowOf(null)
        }
    }

    val uiState: StateFlow<DevicesUIState> = combine(
        gateway.activeIdentity,
        gateway.optedInPublicKeys,
        snapshotFlow,
        actionInProgress,
        selectedDeviceSlot,
        feedback,
    ) { values ->
        val identity = values[0] as Identity?
        @Suppress("UNCHECKED_CAST")
        val optedInKeys = values[1] as Set<String>
        val snapshot = values[2] as DeviceGroupSnapshot?
        val busy = values[3] as Boolean
        val selectedSlot = values[4] as HexKey?
        val currentFeedback = values[5] as DeviceActionFeedback?

        val matches = matchesProfile(identity)
        val eligible = matches && identity?.supportsDeviceGroups == true
        val optedIn = eligible && optedInKeys.any { it.equals(normalizedProfileKey, ignoreCase = true) }
        val filteredSnapshot = snapshot?.takeIf {
            optedIn && it.ownerPublicKey.equals(normalizedProfileKey, ignoreCase = true)
        }
        DevicesUIState(
            profilePublicKey = profilePublicKey,
            isEligibleForDeviceGroups = eligible,
            isOptedIn = optedIn,
            snapshot = filteredSnapshot,
            actionInProgress = busy,
            selectedDeviceSlot = if (matches && optedIn) selectedSlot else null,
            feedback = currentFeedback,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = DevicesUIState(
            profilePublicKey = profilePublicKey,
        ),
    )

    init {
        viewModelScope.launch {
            var wasMatching = matchesProfile(gateway.activeIdentity.value)
            gateway.activeIdentity.collectLatest { identity ->
                val matchesNow = matchesProfile(identity)
                if (!matchesNow && wasMatching) {
                    selectedDeviceSlot.value = null
                    feedback.value = null
                }
                wasMatching = matchesNow
            }
        }

        viewModelScope.launch {
            gateway.activeOperations.collectLatest { ops ->
                if (ops == null || !ops.ownerPublicKey.equals(normalizedProfileKey, ignoreCase = true)) {
                    return@collectLatest
                }
                if (!isOperationalProfileActive()) return@collectLatest
                try {
                    ops.refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DatabaseStateRollbackException) {
                    throw e
                } catch (_: Throwable) {
                    // Retain last known snapshot via ops.state / readError.
                }
                if (tickIntervalMs <= 0L) return@collectLatest
                while (true) {
                    delay(tickIntervalMs)
                    if (!isOperationalProfileActive()) break
                    try {
                        ops.tick()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: DatabaseStateRollbackException) {
                        throw e
                    } catch (_: Throwable) {
                        // Ignore background tick failure; refresh/user retry can recover.
                    }
                }
            }
        }
    }

    fun setOptIn(enabled: Boolean): Boolean {
        val identity = gateway.activeIdentity.value
        if (!matchesProfile(identity) || identity?.supportsDeviceGroups != true) {
            return false
        }
        return runCatching {
            gateway.setDeviceGroupOptIn(profilePublicKey, enabled)
            if (!enabled) {
                selectedDeviceSlot.value = null
            }
            true
        }.getOrElse {
            feedback.value = DeviceActionFeedback.ACTION_FAILED
            false
        }
    }

    fun selectDevice(slot: HexKey?) {
        if (slot != null && !isOperationalProfileActive()) return
        selectedDeviceSlot.value = slot
    }

    fun clearFeedback() {
        feedback.value = null
    }

    fun launchRetryRefresh() {
        viewModelScope.launch { retryRefresh() }
    }

    fun launchStartLinking(
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        viewModelScope.launch { startLinking(authorizer, authTitle, authSubtitle) }
    }

    fun launchApproveIncomingLink(
        sessionId: HexKey,
        label: String,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        viewModelScope.launch { approveIncomingLink(sessionId, label, authorizer, authTitle, authSubtitle) }
    }

    fun launchRemoveDevice(
        slot: HexKey,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        launchRemoveDevice(slot, DeviceUnlinkReason.THIN_DEVICE, authorizer, authTitle, authSubtitle)
    }

    fun launchRemoveDevice(
        slot: HexKey,
        reason: DeviceUnlinkReason,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        viewModelScope.launch { removeDevice(slot, reason, authorizer, authTitle, authSubtitle) }
    }

    fun launchSetAllowRemoteFrostApproval(
        slot: HexKey,
        allowed: Boolean,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        viewModelScope.launch { setAllowRemoteFrostApproval(slot, allowed, authorizer, authTitle, authSubtitle) }
    }

    fun launchConfirmPendingRemoteFrostSigning(
        requestId: HexKey,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ) {
        viewModelScope.launch { confirmPendingRemoteFrostSigning(requestId, authorizer, authTitle, authSubtitle) }
    }

    fun launchRejectPendingRemoteFrostSigning(requestId: HexKey) {
        viewModelScope.launch { rejectPendingRemoteFrostSigning(requestId) }
    }

    fun launchDismissShareRotationObligation(dkgSessionId: String) {
        viewModelScope.launch { dismissShareRotationObligation(dkgSessionId) }
    }

    fun launchConfirmNewDeviceSas() {
        viewModelScope.launch { confirmNewDeviceSas() }
    }

    fun launchRejectNewDeviceSas() {
        viewModelScope.launch { rejectNewDeviceSas() }
    }

    fun launchCancelNewDevicePairing() {
        viewModelScope.launch { cancelNewDevicePairing() }
    }

    fun launchRejectIncomingLink(sessionId: HexKey) {
        viewModelScope.launch { rejectIncomingLink(sessionId) }
    }

    fun launchDeclineIncomingLink(sessionId: HexKey) {
        viewModelScope.launch { declineIncomingLink(sessionId) }
    }

    fun launchDismissIncomingLink(sessionId: HexKey) {
        viewModelScope.launch { dismissIncomingLink(sessionId) }
    }

    fun launchRenameDevice(slot: HexKey, newLabel: String) {
        viewModelScope.launch { renameDevice(slot, newLabel) }
    }

    fun launchSetKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean) {
        viewModelScope.launch { setKeepWhileInactive(slot, keepWhileInactive) }
    }

    fun launchSetBringHistory(slot: HexKey, bringHistory: Boolean) {
        viewModelScope.launch { setBringHistory(slot, bringHistory) }
    }

    fun launchCompleteLocalUnlink() {
        viewModelScope.launch { completeLocalUnlink() }
    }

    suspend fun retryRefresh(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.refresh()
    }

    suspend fun startLinking(
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        if (!requireAuthorization(LocalAuthorizationAction.START_LINKING, authorizer, authTitle, authSubtitle)) {
            return@runSingleFlight false
        }
        val currentOps = currentMatchingOperations() ?: run {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        if (currentOps !== ops) {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        ops.startPairing()
        true
    }

    suspend fun approveIncomingLink(
        sessionId: HexKey,
        label: String,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        if (!requireAuthorization(LocalAuthorizationAction.APPROVE_LINK, authorizer, authTitle, authSubtitle)) {
            return@runSingleFlight false
        }
        val currentOps = currentMatchingOperations() ?: run {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        if (currentOps !== ops) {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        val resolvedLabel = label.trim().ifBlank { DEFAULT_NEW_DEVICE_LABEL }
        ops.confirmExistingDevice(sessionId, resolvedLabel)
    }

    suspend fun removeDevice(
        slot: HexKey,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = removeDevice(slot, DeviceUnlinkReason.THIN_DEVICE, authorizer, authTitle, authSubtitle)

    suspend fun removeDevice(
        slot: HexKey,
        reason: DeviceUnlinkReason,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        if (!requireAuthorization(LocalAuthorizationAction.REMOVE_DEVICE, authorizer, authTitle, authSubtitle)) {
            return@runSingleFlight false
        }
        val currentOps = currentMatchingOperations() ?: run {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        if (currentOps !== ops) {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        val removed = if (reason == DeviceUnlinkReason.THIN_DEVICE) {
            ops.removeDevice(slot)
        } else {
            ops.removeDevice(slot, reason)
        }
        if (removed) {
            selectedDeviceSlot.value = null
        } else {
            feedback.value = DeviceActionFeedback.ACTION_FAILED
        }
        removed
    }

    suspend fun setAllowRemoteFrostApproval(
        slot: HexKey,
        allowed: Boolean,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        if (allowed) {
            if (!requireAuthorization(LocalAuthorizationAction.ALLOW_REMOTE_SIGNING, authorizer, authTitle, authSubtitle)) {
                return@runSingleFlight false
            }
            val currentOps = currentMatchingOperations() ?: run {
                feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
                return@runSingleFlight false
            }
            if (currentOps !== ops) {
                feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
                return@runSingleFlight false
            }
        }
        val ok = ops.setAllowRemoteFrostApproval(slot, allowed)
        if (!ok) {
            feedback.value = DeviceActionFeedback.ACTION_FAILED
        }
        ok
    }

    suspend fun confirmPendingRemoteFrostSigning(
        requestId: HexKey,
        authorizer: LocalDeviceAuthorizer,
        authTitle: String,
        authSubtitle: String,
    ): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        if (!requireAuthorization(LocalAuthorizationAction.CONFIRM_REMOTE_SIGNING, authorizer, authTitle, authSubtitle)) {
            return@runSingleFlight false
        }
        val currentOps = currentMatchingOperations() ?: run {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        if (currentOps !== ops) {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return@runSingleFlight false
        }
        val ok = ops.confirmPendingRemoteFrostSigning(requestId)
        if (!ok) {
            feedback.value = DeviceActionFeedback.ACTION_FAILED
        }
        ok
    }

    suspend fun rejectPendingRemoteFrostSigning(requestId: HexKey): Boolean =
        runSingleFlight(requiresOperationalProfile = true) { ops ->
            val ok = ops.rejectPendingRemoteFrostSigning(requestId)
            if (!ok) {
                feedback.value = DeviceActionFeedback.ACTION_FAILED
            }
            ok
        }

    suspend fun dismissShareRotationObligation(dkgSessionId: String): Boolean =
        runSingleFlight(requiresOperationalProfile = true) { ops ->
            val ok = ops.dismissShareRotationObligation(dkgSessionId)
            if (!ok) {
                feedback.value = DeviceActionFeedback.ACTION_FAILED
            }
            ok
        }

    suspend fun confirmNewDeviceSas(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.confirmNewDevice()
    }

    suspend fun rejectNewDeviceSas(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.rejectNewDeviceSas()
    }

    suspend fun cancelNewDevicePairing(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.cancelNewDevicePairing()
    }

    suspend fun resetNewDevicePairingUi(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.resetNewDevicePairingUi()
        true
    }

    suspend fun rejectIncomingLink(sessionId: HexKey): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.rejectIncomingPairing(sessionId)
    }

    suspend fun declineIncomingLink(sessionId: HexKey): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.declineIncomingPairing(sessionId)
    }

    suspend fun dismissIncomingLink(sessionId: HexKey): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        ops.dismissIncomingPrompt(sessionId)
        true
    }

    suspend fun renameDevice(slot: HexKey, newLabel: String): Boolean =
        runSingleFlight(requiresOperationalProfile = true) { ops ->
            val ok = ops.renameDevice(slot, newLabel)
            if (!ok) {
                feedback.value = DeviceActionFeedback.ACTION_FAILED
            }
            ok
        }

    suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean): Boolean =
        runSingleFlight(requiresOperationalProfile = true) { ops ->
            val ok = ops.setKeepWhileInactive(slot, keepWhileInactive)
            if (!ok) {
                feedback.value = DeviceActionFeedback.ACTION_FAILED
            }
            ok
        }

    suspend fun setBringHistory(slot: HexKey, bringHistory: Boolean): Boolean =
        runSingleFlight(requiresOperationalProfile = true) { ops ->
            val ok = ops.setBringHistory(slot, bringHistory)
            if (!ok) {
                feedback.value = DeviceActionFeedback.ACTION_FAILED
            }
            ok
        }

    suspend fun completeLocalUnlink(): Boolean = runSingleFlight(requiresOperationalProfile = true) { ops ->
        val ok = ops.completeLocalUnlink()
        if (ok) {
            selectedDeviceSlot.value = null
            gateway.setDeviceGroupOptIn(profilePublicKey, enabled = false)
        } else {
            feedback.value = DeviceActionFeedback.ACTION_FAILED
        }
        ok
    }

    private suspend fun requireAuthorization(
        action: LocalAuthorizationAction,
        authorizer: LocalDeviceAuthorizer,
        title: String,
        subtitle: String,
    ): Boolean {
        val active = gateway.activeIdentity.value
        if (!isOperationalProfileActive() || active == null) {
            feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
            return false
        }
        val result = authorizer.authorize(
            LocalAuthorizationRequest(
                action = action,
                accountPublicKey = active.nostrPublicKey,
                title = title,
                subtitle = subtitle,
            ),
        )
        return when (result) {
            LocalAuthorizationResult.Authorized -> {
                if (!isOperationalProfileActive()) {
                    feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
                    false
                } else {
                    true
                }
            }
            LocalAuthorizationResult.Cancelled -> {
                feedback.value = DeviceActionFeedback.AUTH_CANCELLED
                false
            }
            LocalAuthorizationResult.Unavailable -> {
                feedback.value = DeviceActionFeedback.AUTH_UNAVAILABLE
                false
            }
            LocalAuthorizationResult.ContextChanged -> {
                feedback.value = DeviceActionFeedback.AUTH_CONTEXT_CHANGED
                false
            }
            is LocalAuthorizationResult.Failed -> {
                feedback.value = DeviceActionFeedback.AUTH_FAILED
                false
            }
        }
    }

    private suspend fun runSingleFlight(
        requiresOperationalProfile: Boolean,
        block: suspend (DeviceGroupOperations) -> Boolean,
    ): Boolean {
        if (!actionMutex.tryLock()) return false
        return try {
            actionInProgress.value = true
            val ops = if (requiresOperationalProfile) currentMatchingOperations() else null
            if (requiresOperationalProfile && ops == null) {
                return false
            }
            try {
                block(checkNotNull(ops))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                feedback.value = classifyActionFailureFeedback(t)
                false
            }
        } finally {
            actionInProgress.value = false
            actionMutex.unlock()
        }
    }

    private fun classifyActionFailureFeedback(throwable: Throwable): DeviceActionFeedback {
        var current: Throwable? = throwable
        var steps = 0
        while (current != null && steps < 32) {
            when (current) {
                is SignerExceptions.TimedOutException -> return DeviceActionFeedback.SIGNER_TIMED_OUT
                is SignerExceptions.ManuallyUnauthorizedException,
                is SignerExceptions.AutomaticallyUnauthorizedException,
                is SignerExceptions.RunningOnBackgroundWithoutAutomaticPermissionException,
                is SignerExceptions.ReadOnlyException,
                is SignerExceptions.UnauthorizedDecryptionException,
                is SignerExceptions.UnsupportedMethodException,
                -> return DeviceActionFeedback.SIGNER_REJECTED
                is SignerExceptions.NothingToDecrypt -> return DeviceActionFeedback.ACTION_FAILED
                is SignerExceptions.SignerNotFoundException,
                is SignerExceptions.CouldNotPerformException,
                is SignerExceptions,
                -> return DeviceActionFeedback.SIGNER_UNAVAILABLE
            }
            val next = current.cause
            if (next === current) break
            current = next
            steps++
        }
        return DeviceActionFeedback.ACTION_FAILED
    }

    private fun matchesProfile(identity: Identity?): Boolean =
        identity != null && identity.nostrPublicKey.equals(normalizedProfileKey, ignoreCase = true)

    private fun isOperationalProfileActive(): Boolean {
        val identity = gateway.activeIdentity.value
        val optedIn = gateway.optedInPublicKeys.value.any { it.equals(normalizedProfileKey, ignoreCase = true) }
        return matchesProfile(identity) &&
            identity?.supportsDeviceGroups == true &&
            optedIn
    }

    private fun currentMatchingOperations(): DeviceGroupOperations? {
        if (!isOperationalProfileActive()) return null
        val ops = gateway.activeOperations.value ?: return null
        return ops.takeIf { it.ownerPublicKey.equals(normalizedProfileKey, ignoreCase = true) }
    }

    companion object {
        fun factory(
            profilePublicKey: String,
            runtime: GizaRuntime,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                DevicesViewModel(
                    profilePublicKey = profilePublicKey,
                    gateway = RuntimeDeviceGroupGateway(runtime),
                )
            }
        }
    }
}
