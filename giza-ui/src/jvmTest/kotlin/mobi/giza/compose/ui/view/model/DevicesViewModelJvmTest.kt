package mobi.giza.compose.ui.view.model

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.DeviceChatSyncSummary
import mobi.giza.compose.managers.DeviceGroupHistoryStatus
import mobi.giza.compose.managers.DeviceGroupReadError
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.DeviceRosterStatus
import mobi.giza.compose.managers.LinkedDeviceItem
import mobi.giza.compose.managers.UnsyncedChatReason
import mobi.giza.compose.managers.UnsyncedChatSyncItem
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.LocalAuthorizationAction
import mobi.giza.compose.security.LocalAuthorizationRequest
import mobi.giza.compose.security.LocalAuthorizationResult
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.ui.view.state.DeviceActionFeedback
import mobi.giza.compose.ui.view.state.DeviceGroupGateway
import mobi.giza.compose.ui.view.state.DeviceGroupOperations
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DevicesViewModelJvmTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @BeforeTest
    fun setupMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    private class FakeOperations(
        override val ownerPublicKey: HexKey,
        initialSnapshot: DeviceGroupSnapshot = DeviceGroupSnapshot(ownerPublicKey = ownerPublicKey),
    ) : DeviceGroupOperations {
        override val state = MutableStateFlow(initialSnapshot)
        var startCalls = 0
        var approveCalls = 0
        var removeCalls = 0
        var unlinkCalls = 0
        var refreshCalls = 0
        var nextRefreshResult = true
        var nextRefreshError: Throwable? = null
        val bringHistoryCalls = mutableListOf<Pair<HexKey, Boolean>>()
        var nextBringHistoryResult = true
        var nextBringHistoryError: Throwable? = null
        var bringHistoryGate: CompletableDeferred<Unit>? = null
        var lastApproveLabel: String? = null
        var startGate: CompletableDeferred<Unit>? = null

        override suspend fun refresh(): Boolean {
            refreshCalls++
            nextRefreshError?.let { throw it }
            if (nextRefreshResult) {
                state.value = state.value.copy(readError = null, hasLoadedSuccessfully = true)
            } else {
                state.value = state.value.copy(readError = DeviceGroupReadError.STATE_READ_FAILED)
            }
            return nextRefreshResult
        }

        override suspend fun tick() = Unit
        override suspend fun startPairing(): HexKey {
            startCalls++
            startGate?.await()
            return "s1"
        }
        override suspend fun confirmNewDevice() = true
        override suspend fun rejectNewDeviceSas() = true
        override suspend fun cancelNewDevicePairing() = true
        override suspend fun resetNewDevicePairingUi() = Unit
        override suspend fun confirmExistingDevice(sessionId: HexKey, label: String): Boolean {
            approveCalls++
            lastApproveLabel = label
            return true
        }
        override suspend fun rejectIncomingPairing(sessionId: HexKey) = true
        override suspend fun declineIncomingPairing(sessionId: HexKey) = true
        override suspend fun dismissIncomingPrompt(sessionId: HexKey) = Unit
        override suspend fun renameDevice(slot: HexKey, newLabel: String) = true
        override suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean) = true
        override suspend fun setBringHistory(slot: HexKey, bringHistory: Boolean): Boolean {
            bringHistoryCalls += slot to bringHistory
            bringHistoryGate?.await()
            nextBringHistoryError?.let { throw it }
            return nextBringHistoryResult
        }
        override suspend fun removeDevice(slot: HexKey): Boolean {
            removeCalls++
            return true
        }
        override suspend fun completeLocalUnlink(): Boolean {
            unlinkCalls++
            state.value = state.value.copy(isLinked = false, isUnlinked = false, thisDevice = null, otherDevices = emptyList())
            return true
        }
    }

    private class FakeGateway(
        initialIdentity: Identity?,
    ) : DeviceGroupGateway {
        override val activeIdentity = MutableStateFlow(initialIdentity)
        override val optedInPublicKeys = MutableStateFlow<Set<String>>(emptySet())
        override val activeOperations = MutableStateFlow<DeviceGroupOperations?>(null)

        override fun setDeviceGroupOptIn(publicKey: String, enabled: Boolean) {
            val normalized = publicKey.lowercase()
            optedInPublicKeys.value = if (enabled) {
                optedInPublicKeys.value + normalized
            } else {
                optedInPublicKeys.value - normalized
            }
        }
    }

    private fun signingIdentity(key: KeyPair = KeyPair()): Identity {
        val priv = PrivateKey(ByteVector32(checkNotNull(key.privKey)))
        fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
            tempFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
        }
        return Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(prefs("u")),
            internalPrefs = InternalPrefs(prefs("i")),
        )
    }

    private fun remoteIdentity(key: KeyPair = KeyPair()): Identity {
        val pubHex = key.pubKey.toHexKey()
        val priv = PrivateKey(ByteVector32(checkNotNull(key.privKey)))
        fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
            tempFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
        }
        return Identity.remoteSigner(
            id = priv.publicKey().xOnly().toWalletId(),
            config = RemoteSignerConfig(
                userPublicKey = pubHex,
                remoteSignerPublicKey = pubHex,
                relays = listOf("wss://relay.invalid"),
                clientPrivateKey = priv,
                hostKeySeed = ByteArray(32) { 1 },
            ),
            signer = NostrSignerInternal(key),
            userPrefs = UserPrefs(prefs("ur")),
            internalPrefs = InternalPrefs(prefs("ir")),
        )
    }

    @Test
    fun freshLocalAuthorizationGatesStartApproveAndRemoveAndRejectsAccountSwitch() = runBlocking {
        val idA = signingIdentity()
        val idB = signingIdentity()
        val gateway = FakeGateway(idA)
        val ops = FakeOperations(idA.nostrPublicKey)
        gateway.setDeviceGroupOptIn(idA.nostrPublicKey, true)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(idA.nostrPublicKey, gateway, tickIntervalMs = 0L) { "Desktop" }
        val recordedActions = mutableListOf<LocalAuthorizationAction>()

        val cancellingAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                recordedActions += request.action
                return LocalAuthorizationResult.Cancelled
            }
        }
        assertFalse(vm.startLinking(cancellingAuth, "Title", "Sub"))
        assertEquals(0, ops.startCalls)
        assertEquals(DeviceActionFeedback.AUTH_CANCELLED, vm.uiState.value.feedback)

        val unavailableAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                recordedActions += request.action
                return LocalAuthorizationResult.Unavailable
            }
        }
        assertFalse(vm.approveIncomingLink("sess1", "Phone", unavailableAuth, "Title", "Sub"))
        assertEquals(0, ops.approveCalls)
        assertEquals(DeviceActionFeedback.AUTH_UNAVAILABLE, vm.uiState.value.feedback)

        val switchingAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                recordedActions += request.action
                gateway.activeIdentity.value = idB
                return LocalAuthorizationResult.Authorized
            }
        }
        assertFalse(vm.removeDevice("slot1", switchingAuth, "Title", "Sub"))
        assertEquals(0, ops.removeCalls)
        assertEquals(DeviceActionFeedback.AUTH_CONTEXT_CHANGED, vm.uiState.value.feedback)

        gateway.activeIdentity.value = idA
        val okAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                recordedActions += request.action
                return LocalAuthorizationResult.Authorized
            }
        }
        assertTrue(vm.startLinking(okAuth, "Title", "Sub"))
        assertTrue(vm.approveIncomingLink("sess1", "Phone", okAuth, "Title", "Sub"))
        assertTrue(vm.removeDevice("slot1", okAuth, "Title", "Sub"))
        assertEquals(1, ops.startCalls)
        assertEquals(1, ops.approveCalls)
        assertEquals(1, ops.removeCalls)
        assertEquals(
            listOf(
                LocalAuthorizationAction.START_LINKING,
                LocalAuthorizationAction.APPROVE_LINK,
                LocalAuthorizationAction.REMOVE_DEVICE,
                LocalAuthorizationAction.START_LINKING,
                LocalAuthorizationAction.APPROVE_LINK,
                LocalAuthorizationAction.REMOVE_DEVICE,
            ),
            recordedActions,
        )
    }

    @Test
    fun doubleTapSingleFlightIneligibleRejectUnknownIsNotEmptyAndLocalUnlinkPreservesOtherProfiles() = runBlocking<Unit> {
        val remote = remoteIdentity()
        val remoteGateway = FakeGateway(remote)
        val remoteVm = DevicesViewModel(remote.nostrPublicKey, remoteGateway, tickIntervalMs = 0L)
        assertFalse(remoteVm.uiState.value.isEligibleForDeviceGroups)
        assertFalse(remoteVm.setOptIn(true))

        val idA = signingIdentity()
        val idB = signingIdentity()
        val priorOther = LinkedDeviceItem(
            slot = "slot-other",
            label = "Other Phone",
            client = "Giza",
            platform = "Android",
            linkedAt = 1_700_000_000L,
            lastActiveAt = 1_700_000_100L,
            status = DeviceRosterStatus.ACTIVE,
            keepWhileInactive = false,
            isThisDevice = false,
            canRemove = true,
        )
        val ops = FakeOperations(
            ownerPublicKey = idA.nostrPublicKey,
            initialSnapshot = DeviceGroupSnapshot(
                ownerPublicKey = idA.nostrPublicKey,
                isLinked = true,
                otherDevices = listOf(priorOther),
                hasLoadedSuccessfully = true,
            ),
        )
        val gateway = FakeGateway(idA)
        gateway.setDeviceGroupOptIn(idA.nostrPublicKey, true)
        gateway.setDeviceGroupOptIn(idB.nostrPublicKey, true)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(idA.nostrPublicKey, gateway, tickIntervalMs = 0L)
        // Double-tap concurrency guard
        val gate = CompletableDeferred<Unit>()
        ops.startGate = gate
        val okAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest) = LocalAuthorizationResult.Authorized
        }
        coroutineScope {
            val first = async { vm.startLinking(okAuth, "T", "S") }
            while (ops.startCalls == 0) delay(10)
            val second = vm.startLinking(okAuth, "T", "S")
            assertFalse(second)
            gate.complete(Unit)
            assertTrue(first.await())
            assertEquals(1, ops.startCalls)
        }
        ops.startGate = null

        // Unknown is not empty: read failure retains prior devices and clears on retry
        ops.nextRefreshResult = false
        assertFalse(vm.retryRefresh())
        assertEquals(DeviceGroupReadError.STATE_READ_FAILED, vm.uiState.value.snapshot?.readError)
        assertEquals(listOf(priorOther), vm.uiState.value.snapshot?.otherDevices)
        ops.nextRefreshResult = true
        assertTrue(vm.retryRefresh())
        assertNull(vm.uiState.value.snapshot?.readError)

        // Profile switch resets transient selection and completeLocalUnlink leaves idB opted in
        vm.selectDevice("slot-other")
        assertNotNull(vm.uiState.value.selectedDeviceSlot)
        gateway.activeIdentity.value = idB
        delay(20)
        assertNull(vm.uiState.value.selectedDeviceSlot)

        gateway.activeIdentity.value = idA
        delay(20)
        assertTrue(vm.completeLocalUnlink())
        assertFalse(idA.nostrPublicKey in gateway.optedInPublicKeys.value)
        assertTrue(idB.nostrPublicKey in gateway.optedInPublicKeys.value)
    }

    @Test
    fun approveIncomingLinkWithBlankLabelUsesNeutralFallback() = runBlocking<Unit> {
        val id = signingIdentity()
        val ops = FakeOperations(ownerPublicKey = id.nostrPublicKey)
        val gateway = FakeGateway(id)
        gateway.setDeviceGroupOptIn(id.nostrPublicKey, true)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(
            profilePublicKey = id.nostrPublicKey,
            gateway = gateway,
            tickIntervalMs = 0L,
            defaultDeviceLabel = { "Approver Desktop" },
        )
        val okAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest) = LocalAuthorizationResult.Authorized
        }
        assertTrue(vm.approveIncomingLink("sess1", "   ", okAuth, "Title", "Sub"))
        assertEquals("Linked device", ops.lastApproveLabel)
    }

    @Test
    fun supportedIdentityWithoutOptInRejectsPairingUntilOptedIn() = runBlocking<Unit> {
        val id = signingIdentity()
        val ops = FakeOperations(ownerPublicKey = id.nostrPublicKey)
        val gateway = FakeGateway(id)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(id.nostrPublicKey, gateway, tickIntervalMs = 0L)
        assertTrue(vm.uiState.value.isEligibleForDeviceGroups)
        assertFalse(vm.uiState.value.isOptedIn)
        assertNull(vm.uiState.value.snapshot)

        val okAuth = object : LocalDeviceAuthorizer {
            override suspend fun authorize(request: LocalAuthorizationRequest) = LocalAuthorizationResult.Authorized
        }
        assertFalse(vm.startLinking(okAuth, "Title", "Sub"))
        assertEquals(0, ops.startCalls)

        assertTrue(vm.setOptIn(true))
        assertTrue(vm.uiState.value.isOptedIn)
        assertTrue(vm.startLinking(okAuth, "Title", "Sub"))
        assertEquals(1, ops.startCalls)

        assertTrue(vm.setOptIn(false))
        assertFalse(vm.uiState.value.isOptedIn)
        assertNull(vm.uiState.value.snapshot)
        assertFalse(vm.startLinking(okAuth, "Title", "Sub"))
        assertEquals(1, ops.startCalls)
    }

    @Test
    fun setBringHistoryPropagatesToggleFailureSingleFlightAndOptInGate() = runBlocking<Unit> {
        val idA = signingIdentity()
        val idB = signingIdentity()
        val ops = FakeOperations(
            ownerPublicKey = idA.nostrPublicKey,
            initialSnapshot = DeviceGroupSnapshot(
                ownerPublicKey = idA.nostrPublicKey,
                isLinked = true,
                hasLoadedSuccessfully = true,
            ),
        )
        val gateway = FakeGateway(idA)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(idA.nostrPublicKey, gateway, tickIntervalMs = 0L)
        // Not opted in -> rejected without calling ops
        assertFalse(vm.setBringHistory("slot-1", false))
        assertTrue(ops.bringHistoryCalls.isEmpty())

        assertTrue(vm.setOptIn(true))
        assertTrue(vm.setBringHistory("slot-1", false))
        assertEquals(listOf("slot-1" to false), ops.bringHistoryCalls)
        assertNull(vm.uiState.value.feedback)

        // Single-flight double-tap guard
        val gate = CompletableDeferred<Unit>()
        ops.bringHistoryGate = gate
        coroutineScope {
            val first = async { vm.setBringHistory("slot-1", true) }
            while (ops.bringHistoryCalls.size < 2) delay(10)
            val second = vm.setBringHistory("slot-1", false)
            assertFalse(second)
            gate.complete(Unit)
            assertTrue(first.await())
        }
        ops.bringHistoryGate = null
        assertEquals(2, ops.bringHistoryCalls.size)

        // Failure sets ACTION_FAILED feedback
        ops.nextBringHistoryResult = false
        assertFalse(vm.setBringHistory("slot-1", true))
        assertEquals(DeviceActionFeedback.ACTION_FAILED, vm.uiState.value.feedback)

        // Profile switch rejects operational calls for old VM
        gateway.activeIdentity.value = idB
        delay(20)
        assertFalse(vm.setBringHistory("slot-1", false))
        assertEquals(3, ops.bringHistoryCalls.size)
    }

    @Test
    fun historyStatusAndChatSyncSummaryPropagateAndClearOnOptOutOrSwitch() = runBlocking<Unit> {
        val idA = signingIdentity()
        val idB = signingIdentity()
        val initialHistoryStatus = DeviceGroupHistoryStatus(
            owedHistoryCount = 2,
            keptDeliveryCount = 1,
            pendingOutboundDeliveryCount = 3,
            incompleteHistoryChatIds = setOf("chat-1"),
            hasRecoveryError = false,
        )
        val initialChatSyncSummary = DeviceChatSyncSummary(
            syncedChatCount = 4,
            remainingExpectedChats = 1L,
            unsyncedChats = listOf(
                UnsyncedChatSyncItem("chat-2", "Legacy", UnsyncedChatReason.LEGACY_PROFILE),
            ),
        )
        val ops = FakeOperations(
            ownerPublicKey = idA.nostrPublicKey,
            initialSnapshot = DeviceGroupSnapshot(
                ownerPublicKey = idA.nostrPublicKey,
                isLinked = true,
                hasLoadedSuccessfully = true,
                historyStatus = initialHistoryStatus,
                chatSyncSummary = initialChatSyncSummary,
            ),
        )
        val gateway = FakeGateway(idA)
        gateway.setDeviceGroupOptIn(idA.nostrPublicKey, true)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(idA.nostrPublicKey, gateway, tickIntervalMs = 0L)
        assertEquals(initialHistoryStatus, vm.uiState.value.snapshot?.historyStatus)
        assertEquals(initialChatSyncSummary, vm.uiState.value.snapshot?.chatSyncSummary)

        val updatedHistory = DeviceGroupHistoryStatus(hasRecoveryError = true)
        ops.state.value = ops.state.value.copy(historyStatus = updatedHistory)
        delay(20)
        assertEquals(updatedHistory, vm.uiState.value.snapshot?.historyStatus)

        // Opt-out clears snapshot
        assertTrue(vm.setOptIn(false))
        delay(20)
        assertNull(vm.uiState.value.snapshot)

        // Re-opt-in restores snapshot, switching identity clears it
        assertTrue(vm.setOptIn(true))
        delay(20)
        assertNotNull(vm.uiState.value.snapshot)
        gateway.activeIdentity.value = idB
        delay(20)
        assertNull(vm.uiState.value.snapshot)
    }

    @Test
    fun databaseStateRollbackExceptionPropagatesFromSingleFlightWhileRegularErrorsSetFeedback() = runBlocking<Unit> {
        val id = signingIdentity()
        val ops = FakeOperations(
            ownerPublicKey = id.nostrPublicKey,
            initialSnapshot = DeviceGroupSnapshot(
                ownerPublicKey = id.nostrPublicKey,
                isLinked = true,
                hasLoadedSuccessfully = true,
            ),
        )
        val gateway = FakeGateway(id)
        gateway.setDeviceGroupOptIn(id.nostrPublicKey, true)
        gateway.activeOperations.value = ops

        val vm = DevicesViewModel(id.nostrPublicKey, gateway, tickIntervalMs = 0L)
        assertNull(vm.uiState.value.feedback)

        // DatabaseStateRollbackException must propagate out of retryRefresh() without ACTION_FAILED.
        ops.nextRefreshError = DatabaseStateRollbackException("rollback on refresh")
        assertFailsWith<DatabaseStateRollbackException> {
            vm.retryRefresh()
        }
        assertFalse(vm.uiState.value.actionInProgress)
        assertNull(vm.uiState.value.feedback)

        // DatabaseStateRollbackException must propagate out of setBringHistory() without ACTION_FAILED.
        ops.nextRefreshError = null
        ops.nextBringHistoryError = DatabaseStateRollbackException("rollback on action")
        assertFailsWith<DatabaseStateRollbackException> {
            vm.setBringHistory("slot-1", false)
        }
        assertFalse(vm.uiState.value.actionInProgress)
        assertNull(vm.uiState.value.feedback)

        // Non-rollback exceptions still convert to ACTION_FAILED feedback cleanly.
        ops.nextBringHistoryError = null
        ops.nextRefreshError = IllegalStateException("transient failure")
        assertFalse(vm.retryRefresh())
        assertFalse(vm.uiState.value.actionInProgress)
        assertEquals(DeviceActionFeedback.ACTION_FAILED, vm.uiState.value.feedback)
    }
}
