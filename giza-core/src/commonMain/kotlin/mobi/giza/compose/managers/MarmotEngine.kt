package mobi.giza.compose.managers

import androidx.room3.Transactor
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.MarmotOutboundProcessor
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.ConvergenceResolution
import com.vitorpamplona.marmot.protocolCore.LocalOutboundGate
import com.vitorpamplona.marmot.protocolCore.MarmotPublishGate
import com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation
import com.vitorpamplona.marmot.protocolCore.PublishOutcome
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.security.DatabaseStateRollbackException

/**
 * quartz's Marmot engine, over this database, for the rooms on the current profile.
 *
 * `MlsGroupManager` holds the live `MlsGroup` of every group and persists through
 * [RoomMlsGroupStateStore]; `MarmotInboundProcessor` reads kind:445s against them,
 * settling same-epoch commits through its convergence engine and recognising
 * redelivery by the Marmot message id; `MarmotOutboundProcessor` builds the kind:445s
 * this device sends. Everything in docs/marmot-v2.md's "v2 says" column that is not a
 * wire shape lives in these three, and they are built around the store rather than
 * the app's own copy of their logic.
 *
 * **A room's profile picks its pipeline.** Legacy rooms keep the app's own path --
 * `MarmotInboundManager` over `MlsGroupCache`, unchanged -- and retire with it;
 * current-profile rooms go through here. A room is on one profile for its whole
 * life, so the two never hold the same group, which is what keeps the manager's live
 * instance the single writer of a current-profile room's state. The library's
 * processor also has no carve-out for the bare gift wrap a legacy room carries a
 * direct message in, which is the other reason legacy rooms stay where they are.
 *
 * One engine per database, owned by it ([GizaDatabase.marmotEngine]): the manager
 * keys groups by routing address, which is unique across identities, and a room row
 * belongs to one identity anyway.
 *
 * The library's KeyPackage rotation manager is constructed but not fed: Welcomes are
 * matched to this device's bundles by the app's own table, which is profile-aware
 * and matched by reference since Phase 1, and the processor reads the rotation
 * manager only on its own Welcome path, which the app does not use.
 *
 * Prior-epoch application messages use mls-kmp's verified former-epoch path, which checks
 * the full `FramedContentTBS` against the epoch's own tree and GroupContext and binds the
 * inner author to the sender leaf's identity in that epoch. [RetainedEpochAppGuard] adds
 * current-epoch probing and convergence-context checks around that path.
 *
 * The other one is closed. The secret tree's skipped keys reach the state the
 * manager would save -- mls-kmp carries them, which quartz's engine did not -- and
 * [processGroupEvent] writes that state after an application message, so they reach
 * the row as well (docs/mls-skipped-keys.md). Read inbound events through that
 * rather than through [inbound] directly, or the write is lost.
 *
 * Which state is written where is now split by what moved. An epoch change is a full
 * save, by the manager, as it applies. An application message received is a full
 * save, here. An application message *sent* moves only this leaf's place in the
 * secret tree, and that is a `MarmotSenderRatchet` row rather than the group --
 * which is why [groupFor] has to put the record back before the manager adopts a
 * group, and says there what goes wrong if it does not.
 */
class MarmotEngine(
    private val database: GizaDatabase,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    internal val deviceStores: DeviceGroupStores? = null,
    managerFactory: (MlsGroupStateStore, RoomPublishObligationStore) -> MarmotManager? = { _, _ -> null },
    private val restorePreflight: (suspend () -> Unit)? = null,
) {
    private val logger = Logger.withTag("MarmotEngine")

    private val lifecycleLock = PlatformLock()

    @kotlin.concurrent.Volatile
    private var active = true
    private var admittedDeviceGroupPublishes = 0
    private var publishDrainSignal: CompletableDeferred<Unit>? = null
    private var historyRecoveryJob: Job? = null
    private var historyRecoveryRescheduleRequested = false
    internal var historyRecoveryBaseDelayMsForTest: Long = HISTORY_RECOVERY_BASE_DELAY_MS
    private var remoteSignerRetryJob: Job? = null
    private var remoteSignerRetryNextDelayMs: Long? = null
    private var remoteSignerRetryTargetDelayMs: Long = Long.MAX_VALUE
    private var remoteSignerRetrySleeping = false
    internal var remoteSignerRetryDelayOverrideMsForTest: Long? = null
    private var deviceGroupRoomSyncJob: Job? = null
    private var deviceGroupRoomSyncRescheduleRequested = false
    private var leafCapabilityRefreshJob: Job? = null
    private var leafCapabilityRefreshRescheduleRequested = false
    private var leafCapabilityRefreshOwner: HexKey? = null
    internal var leafCapabilityRefreshBaseDelayMsForTest: Long = LEAF_CAPABILITY_REFRESH_BASE_DELAY_MS

    internal fun isLeafCapabilityRefreshPumpActiveForTest(): Boolean =
        lifecycleLock.withLock { leafCapabilityRefreshJob?.isActive == true }
    private val knownOrdinaryRoomIds = hashSetOf<HexKey>()
    private val pendingPostTxRoomRearms = hashMapOf<HexKey, Long>()
    private var postTxRoomRearmSeq = 0L
    private val roomForgetGenerations = hashMapOf<HexKey, Long>()
    private val inFlightOrdinaryRoomSaves = hashMapOf<HexKey, Int>()
    private var roomForgetSeq = 0L
    internal var deviceGroupRoomSyncBaseDelayMsForTest: Long = DEVICE_GROUP_ROOM_SYNC_BASE_DELAY_MS
    private var pendingDeviceGroupContinuationJob: Job? = null
    private var pendingDeviceGroupContinuationRearm = false
    private var convergenceSettlerJob: Job? = null
    private var convergenceSettlerRearm = false
    private var disbandRecoveryRetryJob: Job? = null
    private var disbandRecoveryRetryRearm = false

    @kotlin.concurrent.Volatile
    internal var deviceGroupContinuationRetryMsForTest: Long = DEVICE_GROUP_CONTINUATION_RETRY_MS
    @kotlin.concurrent.Volatile
    internal var beforeDrainExitCheckForTest: (suspend () -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var convergenceSettleTickMsForTest: Long = SETTLE_TICK_MS
    @kotlin.concurrent.Volatile
    internal var beforeSettleDueConvergenceForTest: (suspend () -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var disbandRecoveryRetryInitialMsForTest: Long = DISBAND_RECOVERY_RETRY_INITIAL_MS
    @kotlin.concurrent.Volatile
    internal var beforeDisbandRegenerationForTest: (suspend (HexKey) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var insideSettledResolutionFollowThroughForTest: (suspend (HexKey) -> Unit)? = null

    internal val isActive: Boolean
        get() = active

    private val roomStore = RoomMlsGroupStateStore(database) { active }
    val store: EngineMlsGroupStateStore = deviceStores?.let {
        RoutedMlsGroupStateStore(
            database = database,
            ownerPublicKey = it.ownerPublicKey,
            rooms = roomStore,
            devices = it.mls,
            active = { active },
            onMaterializeJoinedRoom = { routingId, stateBytes ->
                SiblingRoomMaterializer.materialize(
                    database = database,
                    ownerPublicKey = it.ownerPublicKey,
                    routingId = routingId,
                    stateBytes = stateBytes,
                )
            },
            onMigrateMisfiledRoom = { routingId, stateBytes ->
                it.migrateMisfiledOrdinaryGroup(routingId, stateBytes)
            },
        ).also { routed ->
            routed.beginOrdinaryRoomSave = ::beginOrdinaryRoomSave
            routed.finishOrdinaryRoomSave = ::finishOrdinaryRoomSave
            routed.onOrdinaryRoomStateDeleted = ::forgetKnownOrdinaryRoom
        }
    } ?: roomStore
    private val obligationStore = RoomPublishObligationStore(database) { active }
    // The factory receives these exact stores, so an injected manager cannot write through another pair.
    internal val manager = managerFactory(store, obligationStore)
    // `0x8011` is among what an ordinary leaf can carry, so a leaf without it counts as missing a
    // component and the refresh pump adds the proof (docs/post-quantum-ciphersuites.md, Phase 1);
    // [refreshableMissingComponents] drops it again for an account that signs elsewhere.
    val groupManager = manager?.groupManager ?: MlsGroupManager(store, CurrentProfileGroupFactory.withPqAdvertisement(PqIdentityProofs.ORDINARY_COMPONENTS, carriesV3 = true))

    /** Each local account's ML-DSA identity, behind the `0x8011` proof on its KeyPackages and leaves. */
    internal val pqProofs = PqIdentityProofs(database)

    /**
     * The signer of the profile this engine runs for, which signs the classical half of a leaf's
     * `0x8011` proof. Set by the host when the profile becomes active; null until then, and a
     * leaf refresh then adds no proof.
     */
    @kotlin.concurrent.Volatile
    var accountSigner: NostrSigner? = null
        set(value) {
            field = value
            // What a refreshed leaf lists: `0x0020` beside `0x0001` for an account that carries
            // `0x8011` (docs/post-quantum-ciphersuites.md, Phase 3). A device-group manager keeps its own.
            if (manager == null) groupManager.supportedCiphersuites = PqIdentityProofs.supportedCiphersuites(value)
        }

    /**
     * [MlsGroupManager.ownLeafMissingComponents], less `0x8011` when no signer on this device can
     * make its proof: a leaf refreshed without one would still lack it, and be refreshed forever.
     */
    internal suspend fun refreshableMissingComponents(routingId: HexKey): Set<Int> {
        val missing = groupManager.ownLeafMissingComponents(routingId)
        val signer = accountSigner
        val group = groupFor(routingId)
        val ownIdentity = group?.memberIdentityHex(group.leafIndex)
        val canProve = signer != null && PqIdentityProofs.carriesProof(signer) && ownIdentity.equals(signer.pubKey, ignoreCase = true)
        return if (canProve) missing else missing - AppComponentIds.ACCOUNT_IDENTITY_PROOF_V3
    }

    /**
     * Whether this device's own leaf in [routingId] is due a refresh: it lacks a component it can
     * carry ([refreshableMissingComponents]), or a suite this account runs that it does not list.
     */
    internal suspend fun ownLeafNeedsRefresh(routingId: HexKey): Boolean =
        refreshableMissingComponents(routingId).isNotEmpty() ||
            (manager == null && groupManager.ownLeafMissingCiphersuites(routingId).isNotEmpty())

    /**
     * A `0x8011` proof for this device's own leaf in [routingId], with the signature key it covers,
     * or null when no local signer can make one. Made outside any state transition (it signs and
     * reads the seed); the caller checks the key is still the leaf's before staging.
     */
    internal suspend fun ownLeafPqProof(routingId: HexKey): Pair<ByteArray, ByteArray>? {
        val signer = accountSigner ?: return null
        val group = groupFor(routingId) ?: return null
        if (group.memberIdentityHex(group.leafIndex)?.equals(signer.pubKey, ignoreCase = true) != true) return null
        val key = groupManager.ownLeafSignatureKey(routingId) ?: return null
        val suite = MlsCiphersuite.fromId(group.cipherSuite.id) ?: return null
        val proof = pqProofs.proofFor(signer, suite, key) ?: return null
        return proof to key
    }
    val inbound = manager?.inboundProcessor ?: MarmotInboundProcessor(
        groupManager,
        KeyPackageRotationManager(supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS),
    )
    val outbound = manager?.outboundProcessor ?: MarmotOutboundProcessor(groupManager)

    /**
     * Publish-before-apply for the commits this device makes: a commit is prepared
     * on a clone, recorded durably, broadcast, and installed only when a relay in its
     * scope has accepted it. See [RoomPublishObligationStore] and Phase 6.
     */
    val gate = manager?.publishGate ?: MarmotPublishGate(groupManager, obligationStore)

    @kotlin.concurrent.Volatile
    private var initializedRouter: DeviceGroupRouter? = null
    internal var beforeHistoryImportHookForTest: (suspend (HexKey, List<Event>) -> Unit)? = null
    internal val deviceGroupRouter: DeviceGroupRouter? by lazy {
        manager?.let { DeviceGroupRouter(this, database, it.publisher, deviceStores).also { router -> initializedRouter = router } }
    }

    init {
        if (deviceStores != null) {
            deviceStores.resolveOutboxRelaysForGroup = { nostrGroupId ->
                val liveRelays = groupManager.getGroup(nostrGroupId)?.roomRelays().orEmpty()
                if (liveRelays.isNotEmpty()) {
                    liveRelays
                } else {
                    val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(nostrGroupId)
                    database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom?.announcedRoomRelays().orEmpty()
                }
            }
        }
        manager?.deviceGroups?.let { deviceGroups ->
            deviceGroups.onOutboxUpdated = {
                if (active && restored) {
                    deviceGroupRouter?.scheduleOutboxRetry()
                }
            }
            deviceGroups.beforeHistoryImportEvents = { nostrGroupId, historyEvents ->
                check(active) { "The profile's Marmot engine has been retired" }
                beforeHistoryImportHookForTest?.invoke(nostrGroupId, historyEvents.map { it.event })
                val importedAt = Instant.fromEpochSeconds(
                    initializedRouter?.currentClockSeconds() ?: TimeUtils.now(),
                )
                val attachmentKeys = historyEvents.flatMap { item ->
                    item.keys.map { key ->
                        com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork.AttachmentKey(
                            nostrGroupId,
                            key.ciphertextSha256,
                            key.fileKey,
                        )
                    }
                }
                if (attachmentKeys.isNotEmpty()) {
                    deviceStores?.recordOverflowAttachmentKeys(attachmentKeys)
                }
                MarmotHistoryImporter.importHistoryEventsBatch(
                    database = database,
                    ownerPublicKey = manager.signer.pubKey,
                    nostrGroupId = nostrGroupId,
                    historyEvents = historyEvents,
                    importedAt = importedAt,
                    retentionSeconds = groupManager.getGroup(nostrGroupId)?.retentionSeconds(),
                    deviceStores = deviceStores,
                )
            }
        }
    }

    private val restoreMutex = Mutex()
    private val postRestoreMutex = Mutex()
    private val handledRewoundResolutionsLock = PlatformLock()
    private val handledRewoundResolutions = HashMap<HexKey, ArrayDeque<ConvergenceResolution>>()
    private val postTxLock = PlatformLock()
    private val txProbeInstanceId = "${hashCode().toUInt().toString(16)}_${kotlin.random.Random.nextLong().toULong().toString(16)}"
    private var nextTxProbeId = 0L
    private val activePostTxBarriers = ArrayList<Job>()
    private val disbandAttemptedEpochByGroup = HashMap<HexKey, Long>()
    private val pendingConvergenceResetGroups = LinkedHashSet<HexKey>()
    internal var afterGroupEventGuardedForTest: (() -> Unit)? = null
    internal var beforeEvictRejectedForTest: (suspend (String) -> Unit)? = null

    internal suspend fun hasPendingConvergenceResetForTest(): Boolean =
        withStateTransitionLock { pendingConvergenceResetGroups.isNotEmpty() }

    private suspend fun flushDeferredConvergenceResetIfSafeLocked(inOuterTx: Boolean = false): Boolean {
        if (pendingConvergenceResetGroups.isEmpty()) return true
        if (inOuterTx) return false
        val unrelatedOpenPasses = inbound.openConvergencePasses().keys
            .filter { it.lowercase() !in pendingConvergenceResetGroups }
        if (unrelatedOpenPasses.isNotEmpty()) {
            settleLater()
            return false
        }
        inbound.clearPendingCommits()
        groupManager.activeGroupIds().forEach { activeId ->
            inbound.trackGroup(activeId)
        }
        pendingConvergenceResetGroups.clear()
        val needsDisbandRetry = recoverPendingDisbandRequestsLocked()
        if (needsDisbandRetry) {
            scheduleDisbandRecoveryRetry()
        }
        return true
    }

    private suspend fun requireNotBlockedByDeferredConvergenceResetLocked(
        groupId: HexKey?,
        allowUnrelatedOpenPass: Boolean = false,
        inOuterTx: Boolean = false,
    ) {
        if (pendingConvergenceResetGroups.isEmpty()) return
        if (flushDeferredConvergenceResetIfSafeLocked(inOuterTx = inOuterTx)) return
        if (allowUnrelatedOpenPass && groupId != null) {
            val normalized = groupId.lowercase()
            val isUnrelatedOpenPass = normalized !in pendingConvergenceResetGroups &&
                inbound.openConvergencePasses().keys.any { it.equals(groupId, ignoreCase = true) }
            if (isUnrelatedOpenPass) return
        }
        settleLater()
        throw MarmotConvergencePendingException(
            "Convergence state is resetting after a rolled-back transaction; try again in a moment",
        )
    }

    private enum class DisbandRecoveryOutcome {
        NOT_REQUESTED,
        DISBANDED,
        IMPOSSIBLE,
        WAITING,
        REGENERATED,
        FAILED_RETRYABLE,
    }

    private class ActiveStateTransitionContext(
        val engine: MarmotEngine,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ActiveStateTransitionContext>
    }

    private data class PendingSettledBatch(
        val resolutions: List<ConvergenceResolution>,
        val commitProbeToken: String?,
        val rewoundClock: Long? = null,
    )

    internal suspend fun awaitPostTxSettlementBarriersForTest() {
        while (true) {
            val pending = postTxLock.withLock { activePostTxBarriers.toList() }
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }

    private suspend fun recordTxCommitProbe(transactor: Transactor): String {
        val token = postTxLock.withLock {
            nextTxProbeId += 1L
            "marmot_tx_${txProbeInstanceId}_$nextTxProbeId"
        }
        transactor.usePrepared("CREATE TEMP TABLE IF NOT EXISTS _marmot_tx_probe (token TEXT PRIMARY KEY)") {
            it.step()
        }
        transactor.usePrepared("INSERT INTO temp._marmot_tx_probe (token) VALUES (?)") {
            it.bindText(1, token)
            it.step()
        }
        return token
    }

    private suspend fun consumeTxCommitProbe(transactor: Transactor, token: String): Boolean {
        transactor.usePrepared("CREATE TEMP TABLE IF NOT EXISTS _marmot_tx_probe (token TEXT PRIMARY KEY)") {
            it.step()
        }
        val present = transactor.usePrepared("SELECT 1 FROM temp._marmot_tx_probe WHERE token = ?") {
            it.bindText(1, token)
            it.step()
        }
        if (present) {
            transactor.usePrepared("DELETE FROM temp._marmot_tx_probe WHERE token = ?") {
                it.bindText(1, token)
                it.step()
            }
        }
        return present
    }

    /**
     * Serializes live MLS state transitions ([processGroupEvent], [processDeviceGroupEvent],
     * [ingestWelcomeWithMaterializationRecovery], [prepareGatedCommit], [prepareEnvelopeObligation],
     * [confirmPublished], [discardRejected], [recoverRejectedCommit], and convergence settlement)
     * under a single unified global lock order:
     * `postRestoreMutex -> DeviceGroupRouter.mutex -> sideEffectsMutex -> stateTransitionMutex ->
     * {MarmotPublishGate -> MlsGroupManager -> Room writer (out-of-tx) |
     *  Room writer -> MlsGroupManager (inside outer @Transaction)} -> stateMutationMutex -> stateEpochMutex`.
     *
     * Out-of-transaction callers NEVER acquire Room's single SQLite writer connection before
     * `stateTransitionMutex` / `MlsGroupManager`; outer Room `@Transaction` entry points
     * (`NostrDao`, `MarmotOutboundDao`) acquire `stateTransitionMutex` via [withStateTransition]
     * strictly BEFORE opening their SQLite transaction and re-enter via [ActiveStateTransitionContext].
     */
    private val stateTransitionMutex = Mutex()

    /**
     * Serializes post-commit side effects (`applyConfirmedCommitSideEffects` and follow-up step
     * execution) strictly BEFORE [withStateTransitionLock] (`broadcastStatusMutex ->
     * sideEffectsMutex -> stateTransitionMutex -> ...`) so direct concurrent
     * `replayConfirmedSideEffects` calls are single-flight.
     */
    private val sideEffectsMutex = Mutex()
    internal var afterStateTransitionEntryCheckForTest: (() -> Unit)? = null
    internal var afterSideEffectsEntryCheckForTest: (() -> Unit)? = null
    internal var beforeSaveHiddenApplicationMessageForTest: (suspend (String) -> Unit)? = null

    private suspend fun <T> withStateTransitionLock(block: suspend () -> T): T {
        check(active) { "The profile's Marmot engine has been retired" }
        afterStateTransitionEntryCheckForTest?.invoke()
        val activeNested = coroutineContext[ActiveStateTransitionContext]
        if (activeNested != null && activeNested.engine === this) {
            return block()
        }
        return try {
            stateTransitionMutex.withLock {
                check(active) { "The profile's Marmot engine has been retired" }
                withContext(ActiveStateTransitionContext(this)) {
                    block()
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (active && scope.isActive && inbound.openConvergencePasses().isNotEmpty()) {
                    settleLater()
                }
            }
        }
    }

    private suspend fun <T> withStateTransitionAndSettlement(
        rewoundClock: Long? = null,
        block: suspend (onSettled: (List<ConvergenceResolution>) -> Unit) -> T,
    ): T {
        check(active) { "The profile's Marmot engine has been retired" }
        afterStateTransitionEntryCheckForTest?.invoke()
        val settledResolutions = ArrayList<ConvergenceResolution>()
        val onSettled: (List<ConvergenceResolution>) -> Unit = { settledResolutions.addAll(it) }
        suspend fun finalizeSettled() {
            if (!active) return
            val liveResolutions = settledResolutions.filter {
                it.groupId.lowercase() !in pendingConvergenceResetGroups
            }
            if (liveResolutions.isEmpty() && pendingConvergenceResetGroups.isEmpty()) return
            if (liveResolutions.isNotEmpty()) {
                val token = withContext(NonCancellable) {
                    database.useWriterConnection { transactor ->
                        if (transactor.inTransaction()) recordTxCommitProbe(transactor) else null
                    }
                }
                if (token == null) {
                    withContext(NonCancellable) {
                        if (active) {
                            handleSettledResolutions(liveResolutions, rewoundClock = rewoundClock)
                            flushDeferredConvergenceResetIfSafeLocked(inOuterTx = false)
                        }
                    }
                } else {
                    schedulePostTxSettlementBarrier(
                        PendingSettledBatch(
                            resolutions = liveResolutions,
                            commitProbeToken = token,
                            rewoundClock = rewoundClock,
                        ),
                    )
                }
            } else {
                val inOuterTx = withContext(NonCancellable) {
                    database.useWriterConnection { it.inTransaction() }
                }
                if (!inOuterTx && active) {
                    withContext(NonCancellable) {
                        if (active) {
                            flushDeferredConvergenceResetIfSafeLocked(inOuterTx = false)
                        }
                    }
                }
            }
        }
        val activeNested = coroutineContext[ActiveStateTransitionContext]
        if (activeNested != null && activeNested.engine === this) {
            return try {
                block(onSettled)
            } finally {
                finalizeSettled()
            }
        }
        return try {
            stateTransitionMutex.withLock {
                check(active) { "The profile's Marmot engine has been retired" }
                withContext(ActiveStateTransitionContext(this)) {
                    try {
                        block(onSettled)
                    } finally {
                        finalizeSettled()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (active && scope.isActive && inbound.openConvergencePasses().isNotEmpty()) {
                    settleLater()
                }
            }
        }
    }

    private suspend fun <T> withStateTransitionLockContext(block: suspend (inOuterTx: Boolean) -> T): T {
        check(active) { "The profile's Marmot engine has been retired" }
        val activeNested = coroutineContext[ActiveStateTransitionContext]
        if (activeNested != null && activeNested.engine === this) {
            val inOuterTx = database.useWriterConnection { it.inTransaction() }
            return block(inOuterTx)
        }
        return try {
            stateTransitionMutex.withLock {
                check(active) { "The profile's Marmot engine has been retired" }
                withContext(ActiveStateTransitionContext(this)) {
                    val inOuterTx = database.useWriterConnection { it.inTransaction() }
                    block(inOuterTx)
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (active && scope.isActive && inbound.openConvergencePasses().isNotEmpty()) {
                    settleLater()
                }
            }
        }
    }

    private suspend fun <T> withSideEffectsLock(block: suspend () -> T): T {
        check(active) { "The profile's Marmot engine has been retired" }
        afterSideEffectsEntryCheckForTest?.invoke()
        return sideEffectsMutex.withLock {
            check(active) { "The profile's Marmot engine has been retired" }
            block()
        }
    }

    internal suspend fun <T> withSideEffectsForTest(block: suspend () -> T): T =
        withSideEffectsLock(block)

    /**
     * Reconciles `gate`'s in-memory pending obligations AND outbound gates (`DISBANDING` /
     * `LEAVING`) against the committed durable `MarmotPublishObligation` and `MarmotOutboundGate`
     * tables whenever no outer SQLite transaction is active.
     *
     * If an outer Room `@Transaction` (e.g. `disband`, `leave`, `inviteMemberToChatRoom`,
     * `removeMember`) failed after mutating in-memory gate state, SQLite rolled back the durable
     * rows while `gate`'s in-memory maps retained them; reconciling both maps keeps the room
     * un-wedged for retries.
     */
    private suspend fun reconcilePendingGateWithStoreLocked(inOuterTx: Boolean) {
        if (inOuterTx) return
        val pendingInMemory = gate.allPending()
        if (pendingInMemory.isNotEmpty()) {
            val durableIds = database.marmotPublishObligationDao().getAll().mapTo(HashSet()) { it.obligationId }
            for (ob in pendingInMemory) {
                if (ob.obligationId !in durableIds) {
                    logger.w("Dropping rolled-back in-memory publish obligation ${ob.obligationId.take(8)}… for ${ob.groupId.take(8)}… absent from durable store")
                    cancelFollowUp(ob.obligationId)
                    gate.resolve(ob.obligationId, PublishOutcome.FAILED)
                }
            }
        }
        val inMemoryGates = gate.outboundGates.value
        if (inMemoryGates.isNotEmpty()) {
            val durableGates = database.marmotPublishObligationDao().getAllGates()
                .associate { it.groupId to it.gate }
            for ((groupId, inMemoryGate) in inMemoryGates) {
                val durableName = durableGates[groupId]
                if (durableName == null) {
                    logger.w("Clearing rolled-back in-memory outbound gate $inMemoryGate for ${groupId.take(8)}… absent from durable store")
                    gate.clearGate(groupId)
                } else if (durableName != inMemoryGate.name) {
                    val durableEnum = runCatching { LocalOutboundGate.valueOf(durableName) }.getOrNull()
                    if (durableEnum != null) {
                        gate.raiseGate(groupId, durableEnum)
                    } else {
                        gate.clearGate(groupId)
                    }
                }
            }
        }
    }

    /** Public reconciliation entry point invoked after an outer Room `@Transaction` fails. */
    suspend fun reconcileGateWithStore() {
        ensureRestored()
        withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
        }
    }

    /**
     * Store-consistent wrapper around `gate.outboundGate`: reconciles any rolled-back in-memory
     * outbound gate (`DISBANDING` / `LEAVING`) before reporting the active gate for [routingId].
     */
    suspend fun outboundGate(routingId: HexKey): LocalOutboundGate? {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            gate.outboundGate(routingId)
        }
    }

    /**
     * Store-consistent wrapper around `gate.canPrepareLocalCommit`: reconciles any in-memory
     * obligation whose outer SQLite transaction rolled back on `COMMIT` before reporting status.
     */
    suspend fun canPrepareLocalCommit(
        routingId: HexKey,
        ignoringGate: LocalOutboundGate? = null,
    ): Boolean {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            if (!flushDeferredConvergenceResetIfSafeLocked(inOuterTx = inOuterTx)) {
                return@withStateTransitionLockContext false
            }
            gate.canPrepareLocalCommit(routingId, ignoringGate = ignoringGate)
        }
    }

    enum class CommitApplyOutcome {
        /** Installed `pendingState` as the live group state and ran post-commit follow-through. */
        APPLIED,
        /** Live group state already matched `pendingState` (idempotent crash/re-echo recovery). */
        ALREADY_APPLIED,
        /** Obligation is no longer pending or live group moved onto a different branch/epoch. */
        NOT_APPLICABLE,
    }

    /**
     * The next step of a two-commit change, keyed strictly by `obligationId`:
     * removing an admin is a demotion and then the removal, and leaving as an admin
     * is a step-down and then the leave. Run when that obligation's commit is confirmed
     * and retained across failures until it succeeds; dropped when every relay refuses it
     * or the obligation is superseded.
     *
     * In memory on purpose: a restart between the two leaves a demoted member who has not
     * been removed, or an ex-admin who has not left, and either can be finished with one tap.
     * docs/member-admin-promotion.md, Phases 6 and 10.
     */
    private val followUpsByObligation = mutableMapOf<HexKey, suspend () -> Unit>()
    private val followUpsMutex = Mutex()

    /**
     * Registers [step] to run once the specific commit identified by [obligationId] is confirmed
     * and its post-commit membership/disband side effects succeed.
     *
     * Keyed strictly by `obligationId` (never a shared group slot) so a concurrent or failed
     * operation on the same group can never overwrite, steal, or cancel another commit's callback.
     */
    suspend fun registerFollowUp(obligationId: HexKey, step: suspend () -> Unit) {
        followUpsMutex.withLock { followUpsByObligation[obligationId] = step }
    }

    /** Drops the follow-up registered specifically for [obligationId], if any. */
    suspend fun cancelFollowUp(obligationId: HexKey) {
        followUpsMutex.withLock { followUpsByObligation.remove(obligationId) }
    }

    private suspend fun peekFollowUpForObligation(obligationId: HexKey): (suspend () -> Unit)? =
        followUpsMutex.withLock { followUpsByObligation[obligationId] }

    private suspend fun completeFollowUpForObligation(obligationId: HexKey, step: suspend () -> Unit) {
        followUpsMutex.withLock {
            if (followUpsByObligation[obligationId] === step) {
                followUpsByObligation.remove(obligationId)
            }
        }
    }
    @kotlin.concurrent.Volatile
    private var restored = false

    @kotlin.concurrent.Volatile
    private var postRestoreComplete = false

    @kotlin.concurrent.Volatile
    private var preflightWriteCompleted = false

    private val pendingPostRestoreQuarantinedGroupIds = linkedSetOf<HexKey>()
    private val pendingPostRestoreReloadGroupIds = linkedSetOf<HexKey>()
    private val isolatedMalformedLock = PlatformLock()
    private val isolatedMalformedGroupIds = linkedSetOf<HexKey>()
    private val unreadableStateGroupIds = linkedSetOf<HexKey>()
    @kotlin.concurrent.Volatile
    private var pendingPostRestoreSubscriptionSync: Boolean = false
    @kotlin.concurrent.Volatile
    private var pendingLazySubscriptionSync: Boolean = false
    @kotlin.concurrent.Volatile
    private var pendingDurableWalScrubChecked: Boolean = false

    internal var beforeEnvelopePreparationRecheckForTest: (suspend () -> Unit)? = null
    internal var beforePostRestoreGroupReloadForTest: ((HexKey) -> Unit)? = null
    internal var beforePostRestoreSubscriptionSyncForTest: (() -> Unit)? = null
    internal var beforeLeaveIsolatedMalformedCommitForTest: ((HexKey) -> Unit)? = null
    internal var scrubIsolatedLeaveForTest: (suspend (HexKey) -> Boolean)? = null
    internal var beforeLeaveIsolatedSubscriptionSyncForTest: ((HexKey) -> Unit)? = null
    internal var beforeLazySubscriptionSyncForTest: ((HexKey) -> Unit)? = null

    internal fun isIsolatedMalformedGroup(routingId: HexKey): Boolean = isolatedMalformedLock.withLock {
        routingId.lowercase() in isolatedMalformedGroupIds
    }

    internal fun isUnreadableStateGroup(routingId: HexKey): Boolean = isolatedMalformedLock.withLock {
        routingId.lowercase() in unreadableStateGroupIds
    }

    private fun markUnreadableStateGroup(routingId: HexKey, cause: Throwable) {
        isolatedMalformedLock.withLock {
            unreadableStateGroupIds += routingId.lowercase()
        }
        logger.w("Skipping group $routingId with unreadable or legacy MLS group state", cause)
    }

    private fun clearUnreadableStateGroup(routingId: HexKey) {
        isolatedMalformedLock.withLock {
            unreadableStateGroupIds -= routingId.lowercase()
        }
    }

    private fun isolateMalformedGroup(routingId: HexKey, cause: Throwable) {
        isolatedMalformedLock.withLock {
            isolatedMalformedGroupIds += routingId.lowercase()
        }
        logger.e("Isolating group $routingId due to malformed sender ratchet; healthy groups remain active", cause)
    }

    private suspend fun loadValidatedGroupState(routingId: HexKey): ByteArray? {
        val bytes = store.load(routingId) ?: return null
        try {
            MlsGroup.restore(MlsGroupState.decodeTls(bytes), MarmotGroupPolicy)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw UnreadableMlsGroupStateException(routingId, t)
        }
        return bytes
    }

    /**
     * Atomically leaves an isolated malformed-ratchet or unreadable-state room in one SQLite
     * transaction: clears `mlsGroupState`, persists `leftGroupAt`, removes retained epochs and
     * the sender-ratchet row, advances the monotonic state epoch, and clears isolation only
     * after commit succeeds.
     *
     * Returns `false` for healthy rooms, valid decodable legacy rooms, or rooms externally
     * repaired back to readable TLS state (clearing any stale unreadable marker). Transient DB
     * or cipher errors from [store.load] escape unwrapped and fail closed.
     */
    private suspend fun finishPostCommitIsolatedLeave(routingId: HexKey) {
        val scrubbed = scrubIsolatedLeaveForTest?.invoke(routingId)
            ?: database.scrubFreedPagesVerified()
        check(scrubbed) {
            "WAL truncate checkpoint did not complete for left room $routingId"
        }
        clearPendingWalScrubMarkers()
        pendingDurableWalScrubChecked = true
        beforeLeaveIsolatedSubscriptionSyncForTest?.invoke(routingId)
        manager?.subscriptionManager?.syncWithGroupManager(groupManager.activeGroupIds())
        pendingLazySubscriptionSync = false
        isolatedMalformedLock.withLock {
            isolatedMalformedGroupIds -= routingId.lowercase()
            unreadableStateGroupIds -= routingId.lowercase()
        }
    }

    internal suspend fun flushPendingDurableWalScrubIfNeeded(): Boolean {
        if (!hasPendingWalScrubMarker()) {
            pendingDurableWalScrubChecked = true
            return true
        }
        val scrubbed = scrubIsolatedLeaveForTest?.invoke(PENDING_WAL_SCRUB_NAME)
            ?: database.scrubFreedPagesVerified()
        if (!scrubbed) return false
        clearPendingWalScrubMarkers()
        pendingDurableWalScrubChecked = true
        return true
    }

    /**
     * Whether a verified scrub is owed: a marker under the library's owner, or under one an
     * earlier release of the host wrote it with ([mobi.giza.compose.HostLegacyNames.walScrubMarkerOwners]).
     */
    private suspend fun hasPendingWalScrubMarker(): Boolean {
        val dao = database.marmotDeviceGroupBlobDao()
        if (dao.get(PENDING_WAL_SCRUB_OWNER, PENDING_WAL_SCRUB_NAME) != null) return true
        return database.hostLegacyNames.walScrubMarkerOwners.any { owner ->
            dao.get(owner, PENDING_WAL_SCRUB_NAME) != null
        }
    }

    /** Only once the verified scrub has succeeded: every marker, the library's and the host's old ones. */
    private suspend fun clearPendingWalScrubMarkers() {
        val dao = database.marmotDeviceGroupBlobDao()
        database.hostLegacyNames.walScrubMarkerOwners.forEach { owner ->
            dao.delete(owner, PENDING_WAL_SCRUB_NAME)
        }
        dao.delete(PENDING_WAL_SCRUB_OWNER, PENDING_WAL_SCRUB_NAME)
    }

    private suspend fun syncSubscriptionsAfterLazyRestore(routingId: HexKey) {
        val subManager = manager?.subscriptionManager ?: run {
            pendingLazySubscriptionSync = false
            return
        }
        pendingLazySubscriptionSync = true
        beforeLazySubscriptionSyncForTest?.invoke(routingId)
        subManager.syncWithGroupManager(groupManager.activeGroupIds())
        pendingLazySubscriptionSync = false
    }

    internal suspend fun leaveIsolatedOrUnreadableRoom(
        chatRoomId: String,
        routingId: HexKey,
        leftAt: Instant,
    ): Boolean {
        return withStateTransitionLock {
            val existingRow = database.chatRoomDao().getChatRoomByIdIncludingDeleted(chatRoomId)
            if (existingRow != null && existingRow.leftGroupAt != null && existingRow.mlsGroupState == null) {
                if (groupManager.getGroup(routingId) != null) {
                    withContext(NonCancellable + RoutedMlsGroupStateStore.InMemoryEvictionContext(routingId)) {
                        groupManager.removeGroupState(routingId)
                    }
                }
                finishPostCommitIsolatedLeave(routingId)
                forgetKnownOrdinaryRoom(routingId)
                return@withStateTransitionLock true
            }
            val isIsolated = isIsolatedMalformedGroup(routingId)
            var isUnreadable = isUnreadableStateGroup(routingId)
            if (!isIsolated) {
                isUnreadable = try {
                    loadValidatedGroupState(routingId)
                    if (isUnreadable) clearUnreadableStateGroup(routingId)
                    false
                } catch (e: UnreadableMlsGroupStateException) {
                    markUnreadableStateGroup(routingId, e)
                    true
                }
            }
            if (!isIsolated && !isUnreadable) return@withStateTransitionLock false
            if (groupManager.getGroup(routingId) != null) {
                withContext(NonCancellable + RoutedMlsGroupStateStore.InMemoryEvictionContext(routingId)) {
                    groupManager.removeGroupState(routingId)
                }
            }
            val performAtomicLeave: suspend () -> Unit = {
                check(active) { "The profile's Marmot engine has been retired" }
                val targetRoomId = database.marmotRoutingDao().chatRoomIdFor(routingId)
                check(targetRoomId == chatRoomId) {
                    "Routing id $routingId resolved to $targetRoomId, expected $chatRoomId"
                }
                database.withMonotonicStateAdvance {
                    val fresh = database.chatRoomDao().getChatRoomByIdIncludingDeleted(chatRoomId)
                    if (fresh != null) {
                        database.chatRoomDao().upsert(
                            fresh.copy(
                                mlsGroupState = null,
                                leftGroupAt = fresh.leftGroupAt ?: leftAt,
                            )
                        )
                    } else {
                        database.chatRoomDao().updateMlsGroupState(chatRoomId, null)
                    }
                    database.marmotRetainedEpochSecretDao().deleteForChatRoomId(chatRoomId)
                    database.marmotSenderRatchetDao().deleteForChatRoomId(chatRoomId)
                    database.marmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(
                            ownerPublicKey = PENDING_WAL_SCRUB_OWNER,
                            name = PENDING_WAL_SCRUB_NAME,
                            bytes = byteArrayOf(1),
                        )
                    )
                    pendingDurableWalScrubChecked = false
                    beforeLeaveIsolatedMalformedCommitForTest?.invoke(routingId)
                }
            }
            val routedStore = store as? RoutedMlsGroupStateStore
            if (routedStore != null) {
                routedStore.withStateMutationLock {
                    check(!routedStore.isStoredDeviceGroup(routingId)) {
                        "Refusing ordinary room leave for hidden device group $routingId"
                    }
                    routedStore.clearRejectedMaterialization(routingId)
                    performAtomicLeave()
                }
            } else {
                performAtomicLeave()
            }
            finishPostCommitIsolatedLeave(routingId)
            forgetKnownOrdinaryRoom(routingId)
            true
        }
    }

    /**
     * Runs [block] serialized against live MLS state transitions ([processGroupEvent],
     * [processDeviceGroupEvent], [prepareGatedCommit], [confirmPublished], etc.) under the
     * unified global lock order:
     * `postRestoreMutex -> DeviceGroupRouter.mutex -> sideEffectsMutex -> stateTransitionMutex ->
     * {MarmotPublishGate -> MlsGroupManager -> Room writer (out-of-tx) |
     *  Room writer -> MlsGroupManager (inside outer @Transaction)} -> stateMutationMutex -> stateEpochMutex`.
     */
    internal suspend fun <T> withStateTransition(
        allowDuringDeferredConvergenceReset: Boolean = true,
        block: suspend () -> T,
    ): T = withStateTransitionLock {
        if (!allowDuringDeferredConvergenceReset && pendingConvergenceResetGroups.isNotEmpty()) {
            val inOuterTx = database.useWriterConnection { it.inTransaction() }
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = null,
                allowUnrelatedOpenPass = false,
                inOuterTx = inOuterTx,
            )
        }
        block()
    }

    internal fun cancelForWipe() {
        lifecycleLock.withLock {
            active = false
            historyRecoveryRescheduleRequested = false
            historyRecoveryJob?.cancel()
            historyRecoveryJob = null
            remoteSignerRetryNextDelayMs = null
            remoteSignerRetryTargetDelayMs = Long.MAX_VALUE
            remoteSignerRetrySleeping = false
            remoteSignerRetryJob?.cancel()
            remoteSignerRetryJob = null
            deviceGroupRoomSyncRescheduleRequested = false
            deviceGroupRoomSyncJob?.cancel()
            deviceGroupRoomSyncJob = null
            leafCapabilityRefreshRescheduleRequested = false
            leafCapabilityRefreshOwner = null
            leafCapabilityRefreshJob?.cancel()
            leafCapabilityRefreshJob = null
            knownOrdinaryRoomIds.clear()
            pendingPostTxRoomRearms.clear()
            roomForgetGenerations.clear()
            inFlightOrdinaryRoomSaves.clear()
            pendingDeviceGroupContinuationRearm = false
            convergenceSettlerRearm = false
            disbandRecoveryRetryRearm = false
            disbandRecoveryRetryJob?.cancel()
            disbandRecoveryRetryJob = null
        }
        scope.cancel()
    }

    internal fun <T> asyncEngineTask(block: suspend CoroutineScope.() -> T): Deferred<T>? =
        lifecycleLock.withLock {
            if (!active) null else scope.async(block = block)
        }

    internal fun launchEngineTask(block: suspend CoroutineScope.() -> Unit): Job? =
        lifecycleLock.withLock {
            if (!active) null else scope.launch(block = block)
        }

    /** Cancels engine work and waits for in-flight restore, transition, and router work to exit. */
    internal suspend fun awaitDrained() {
        val waitForPublishes = lifecycleLock.withLock {
            active = false
            historyRecoveryRescheduleRequested = false
            historyRecoveryJob?.cancel()
            historyRecoveryJob = null
            remoteSignerRetryNextDelayMs = null
            remoteSignerRetryTargetDelayMs = Long.MAX_VALUE
            remoteSignerRetrySleeping = false
            remoteSignerRetryJob?.cancel()
            remoteSignerRetryJob = null
            deviceGroupRoomSyncRescheduleRequested = false
            deviceGroupRoomSyncJob?.cancel()
            deviceGroupRoomSyncJob = null
            leafCapabilityRefreshRescheduleRequested = false
            leafCapabilityRefreshOwner = null
            leafCapabilityRefreshJob?.cancel()
            leafCapabilityRefreshJob = null
            knownOrdinaryRoomIds.clear()
            pendingPostTxRoomRearms.clear()
            roomForgetGenerations.clear()
            inFlightOrdinaryRoomSaves.clear()
            pendingDeviceGroupContinuationRearm = false
            convergenceSettlerRearm = false
            disbandRecoveryRetryRearm = false
            disbandRecoveryRetryJob?.cancel()
            disbandRecoveryRetryJob = null
            if (admittedDeviceGroupPublishes > 0) {
                publishDrainSignal ?: CompletableDeferred<Unit>().also { publishDrainSignal = it }
            } else {
                null
            }
        }
        scope.coroutineContext[Job]?.cancelAndJoin()
        waitForPublishes?.await()
        restoreMutex.withLock {}
        postRestoreMutex.withLock {}
        sideEffectsMutex.withLock {}
        stateTransitionMutex.withLock {}
        initializedRouter?.awaitIdle()
    }

    /**
     * Atomically checks [active], records an in-flight device-group publication, and executes
     * [onAdmitted] under [lifecycleLock] so [cancelForWipe] and [awaitDrained] are strictly
     * linearizable against pairing publication admission across threads.
     */
    internal suspend fun <T> withAdmittedDeviceGroupPublish(
        onAdmitted: () -> Unit,
        publish: suspend () -> T,
    ): T {
        lifecycleLock.withLock {
            check(active) { "The profile's Marmot engine has been retired" }
            admittedDeviceGroupPublishes += 1
            try {
                onAdmitted()
            } catch (t: Throwable) {
                releaseDeviceGroupPublishLocked()
                throw t
            }
        }
        return try {
            publish()
        } finally {
            lifecycleLock.withLock {
                releaseDeviceGroupPublishLocked()
            }
        }
    }

    private fun releaseDeviceGroupPublishLocked() {
        admittedDeviceGroupPublishes -= 1
        if (admittedDeviceGroupPublishes == 0 && !active) {
            publishDrainSignal?.complete(Unit)
            publishDrainSignal = null
        }
    }

    /**
     * Load every group from the store, once, and seed convergence with each.
     *
     * Convergence cannot see a fork in a group whose current state it never
     * retained, so a restored group is tracked before its first inbound commit.
     */
    suspend fun ensureRestored() {
        check(active) { "The profile's Marmot engine has been retired" }
        if (restored &&
            pendingDurableWalScrubChecked &&
            (manager == null || (postRestoreComplete && !pendingLazySubscriptionSync))
        ) return
        val insideOuterTx = database.useWriterConnection { it.inTransaction() }
        if (restored && insideOuterTx) return
        database.drainRetiredEngines(excluding = this)
        check(active) { "The profile's Marmot engine has been retired" }
        restoreMutex.withLock {
            check(active) { "The profile's Marmot engine has been retired" }
            if (!restored) {
                val pendingResetInOuterTx = if (restorePreflight != null) {
                    restorePreflight.invoke()
                    false
                } else {
                    val recovery = deviceStores?.preflightRecoveryWithResult(allowCanonicalizationWrite = !insideOuterTx)
                    if (!insideOuterTx) {
                        if (recovery?.unlinkScrubPendingLocalReset == true) {
                            resumePendingLocalUnlinkReset(manager?.deviceGroups, deviceStores)
                        }
                        recovery?.quarantinedGroupIds?.let { pendingPostRestoreQuarantinedGroupIds.addAll(it) }
                        recovery?.migratedGroupIds?.let { pendingPostRestoreReloadGroupIds.addAll(it) }
                        preflightWriteCompleted = true
                        false
                    } else {
                        recovery?.unlinkScrubPendingLocalReset == true
                    }
                }
                if (pendingResetInOuterTx) {
                    throw IllegalStateException(
                        "Pending local unlink reset must complete outside an enclosing transaction before MarmotEngine restore",
                    )
                }
                restoreGroupsVerified(targetGroupIds = null, isolateMalformed = true)
                val activeGroups = groupManager.activeGroupIds()
                if (manager != null) {
                    val expectedGroups = store.listGroups().filterNot { isIsolatedMalformedGroup(it) || isUnreadableStateGroup(it) }
                    check(expectedGroups.all { it in activeGroups }) {
                        "Marmot restore skipped one or more persisted groups"
                    }
                    manager.subscriptionManager.syncWithGroupManager(activeGroups)
                }
                activeGroups.forEach { inbound.trackGroup(it) }
                // After the groups: an obligation restored names states of a group the
                // manager has to hold already.
                gate.restore()
                if (manager != null) {
                    manager.keyPackageRotationManager.restoreFromStore()
                    manager.deviceGroups?.start()
                }
                check(active) { "The profile's Marmot engine has been retired" }
                restored = true
                logger.d("Restored ${groupManager.activeGroupIds().size} group(s)")
            }
        }
        if (manager != null && !postRestoreComplete && !insideOuterTx) {
            postRestoreMutex.withLock {
                check(active) { "The profile's Marmot engine has been retired" }
                if (!postRestoreComplete) {
                    if (restorePreflight == null && !preflightWriteCompleted) {
                        val recovery = deviceStores?.preflightRecoveryWithResult(allowCanonicalizationWrite = true)
                        if (recovery?.unlinkScrubPendingLocalReset == true) {
                            resumePendingLocalUnlinkReset(manager.deviceGroups, deviceStores)
                        }
                        recovery?.quarantinedGroupIds?.let { pendingPostRestoreQuarantinedGroupIds.addAll(it) }
                        recovery?.migratedGroupIds?.let { pendingPostRestoreReloadGroupIds.addAll(it) }
                        preflightWriteCompleted = true
                    }
                    val activeIds = groupManager.activeGroupIds()
                    store.listGroups().filterNotTo(pendingPostRestoreReloadGroupIds) {
                        it in activeIds || isIsolatedMalformedGroup(it) || isUnreadableStateGroup(it)
                    }
                    if (pendingPostRestoreQuarantinedGroupIds.isNotEmpty() || pendingPostRestoreReloadGroupIds.isNotEmpty()) {
                        pendingPostRestoreSubscriptionSync = true
                    }
                    if (pendingPostRestoreQuarantinedGroupIds.isNotEmpty() ||
                        pendingPostRestoreReloadGroupIds.isNotEmpty() ||
                        pendingPostRestoreSubscriptionSync
                    ) {
                        withStateTransitionLock {
                            val routedStore = store as? RoutedMlsGroupStateStore
                            for (groupId in pendingPostRestoreQuarantinedGroupIds.toList()) {
                                if (groupManager.getGroup(groupId) != null) {
                                    withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(groupId)) {
                                        groupManager.removeGroupState(groupId)
                                    }
                                }
                                if (routedStore?.activeOwnRoomExists(groupId) == true) {
                                    pendingPostRestoreReloadGroupIds += groupId
                                }
                                pendingPostRestoreQuarantinedGroupIds -= groupId
                            }
                            for (groupId in pendingPostRestoreReloadGroupIds.toList()) {
                                if (groupManager.getGroup(groupId) == null) {
                                    try {
                                        restoreGroupFromStore(groupId)
                                    } catch (e: MalformedSenderRatchetException) {
                                        isolateMalformedGroup(groupId, e)
                                    } catch (e: UnreadableMlsGroupStateException) {
                                        markUnreadableStateGroup(groupId, e)
                                    }
                                } else {
                                    inbound.trackGroup(groupId)
                                }
                                pendingPostRestoreReloadGroupIds -= groupId
                            }
                            if (pendingPostRestoreSubscriptionSync) {
                                beforePostRestoreSubscriptionSyncForTest?.invoke()
                                manager.subscriptionManager.syncWithGroupManager(groupManager.activeGroupIds())
                                if (pendingPostRestoreQuarantinedGroupIds.isEmpty() &&
                                    pendingPostRestoreReloadGroupIds.isEmpty()
                                ) {
                                    pendingPostRestoreSubscriptionSync = false
                                }
                            }
                        }
                    }
                    // Ordinary-room retries belong to Giza's owner-stamped broadcast reconciliation.
                    // Retry only this owner's hidden groups here, never another profile's obligations.
                    deviceStores?.mls?.listGroups()?.forEach { groupId ->
                        if (!isIsolatedMalformedGroup(groupId) && !isUnreadableStateGroup(groupId)) {
                            withStateTransitionLock {
                                manager.retryPendingPublishObligations(onlyGroupId = groupId)
                            }
                        }
                    }
                    deviceGroupRouter?.flushPendingInboundLinkWelcomes(flushOutbox = false)
                    deviceGroupRouter?.flushPendingWelcomes()
                    val hasDeferredKpAfterRestore = deviceGroupRouter?.flushPendingAppEventsForRestore() == true
                    val hasDeferredPairingAfterRestore = deviceGroupRouter?.restorePendingPairingContinuationsForRestore() == true
                    deviceGroupRouter?.flushPendingSiblingWelcomes()
                    deviceGroupRouter?.completePendingFirstCommit(flushOutbox = false)
                    deviceGroupRouter?.flushDeviceGroupOutbox()
                    if (deviceGroupRouter != null && (hasDeferredKpAfterRestore || hasDeferredPairingAfterRestore)) {
                        scheduleRemoteSignerRetryPump(deviceGroupRouter, 1_000L)
                    }
                    val needsDisbandRetry = withStateTransitionLock {
                        recoverPendingDisbandRequestsLocked()
                    }
                    if (needsDisbandRetry) {
                        scheduleDisbandRecoveryRetry()
                    }
                    if (inbound.openConvergencePasses().isNotEmpty()) {
                        settleLater()
                    }
                    var scheduleHistoryPump = false
                    try {
                        val historyStatus = deviceGroupRouter?.recoverHistoryAfterRestore()
                        scheduleHistoryPump = historyStatus?.hasPendingWork == true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Post-restore history recovery failed; scheduling background retry: ${t.message}", t)
                        scheduleHistoryPump = true
                    }
                    val restoredActiveIds = groupManager.activeGroupIds()
                    lifecycleLock.withLock {
                        knownOrdinaryRoomIds.addAll(restoredActiveIds.map { it.lowercase() })
                    }
                    val scheduleRoomSyncPump = try {
                        deviceGroupRouter?.hasTrustedDeviceGroup() == true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Post-restore device-group check failed; scheduling background retry: ${t.message}", t)
                        true
                    }
                    postRestoreComplete = true
                    if (scheduleHistoryPump) {
                        scheduleHistoryRecoveryPump()
                    }
                    if (scheduleRoomSyncPump) {
                        scheduleDeviceGroupRoomSyncPump()
                    }
                }
            }
        }
        if (!pendingDurableWalScrubChecked && !insideOuterTx) {
            withStateTransitionLock {
                if (!pendingDurableWalScrubChecked) {
                    flushPendingDurableWalScrubIfNeeded()
                }
            }
        }
        if (manager != null && pendingLazySubscriptionSync && !insideOuterTx) {
            withStateTransitionLock {
                if (pendingLazySubscriptionSync) {
                    beforeLazySubscriptionSyncForTest?.invoke("")
                    manager.subscriptionManager.syncWithGroupManager(groupManager.activeGroupIds())
                    pendingLazySubscriptionSync = false
                }
            }
        }
    }

    /**
     * Launches a single-flight, engine-owned background recovery pump with exponential backoff
     * whenever pending history work remains (owed history, unacknowledged outbound deliveries,
     * or deferred inbound deliveries), independent of whether the Devices UI is open.
     *
     * Runs inside [scope] so [awaitDrained] and [cancelForWipe] cleanly cancel and join it.
     */
    internal fun scheduleHistoryRecoveryPump(
        targetRouter: DeviceGroupRouter? = null,
        callerJob: Job? = null,
    ) {
        val router = targetRouter ?: initializedRouter ?: deviceGroupRouter ?: return
        lifecycleLock.withLock {
            if (!active) return@withLock
            if (callerJob != null && callerJob === historyRecoveryJob && callerJob.isCancelled) {
                return@withLock
            }
            if (historyRecoveryJob?.isActive == true) {
                historyRecoveryRescheduleRequested = true
                return@withLock
            }
            historyRecoveryRescheduleRequested = false
            historyRecoveryJob = scope.launch {
                var delayMs = historyRecoveryBaseDelayMsForTest.coerceAtLeast(1L)
                var exitedCleanly = false
                try {
                    while (active) {
                        delay(delayMs)
                        if (!active) {
                            exitedCleanly = true
                            break
                        }
                        val status = try {
                            router.recoverHistoryAfterRestore()
                        } catch (e: CancellationException) {
                            if (!active || coroutineContext[Job]?.isCancelled == true) {
                                throw e
                            }
                            logger.w("History recovery pump hit dependency cancellation while active; retrying with backoff: ${e.message}", e)
                            DeviceGroupHistoryStatus(hasRecoveryError = true)
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            logger.w("History recovery pump stopping after rollback exception: ${e.message}", e)
                            exitedCleanly = true
                            break
                        } catch (t: Throwable) {
                            logger.w("History recovery pump pass failed; retrying with backoff: ${t.message}", t)
                            DeviceGroupHistoryStatus(hasRecoveryError = true)
                        }
                        if (!status.hasPendingWork && !status.hasRecoveryError) {
                            val shouldContinue = lifecycleLock.withLock {
                                if (historyRecoveryRescheduleRequested && active) {
                                    historyRecoveryRescheduleRequested = false
                                    delayMs = historyRecoveryBaseDelayMsForTest.coerceAtLeast(1L)
                                    true
                                } else {
                                    false
                                }
                            }
                            if (!shouldContinue) {
                                exitedCleanly = true
                                break
                            }
                        } else {
                            delayMs = (delayMs * 2L).coerceAtMost(HISTORY_RECOVERY_MAX_DELAY_MS)
                        }
                    }
                    exitedCleanly = true
                } finally {
                    val needsRestart = lifecycleLock.withLock {
                        if (historyRecoveryJob === coroutineContext[Job]) {
                            historyRecoveryJob = null
                        }
                        val workerCancelled = coroutineContext[Job]?.isCancelled == true
                        val requested = !workerCancelled && (historyRecoveryRescheduleRequested || !exitedCleanly) && active
                        historyRecoveryRescheduleRequested = false
                        requested
                    }
                    if (needsRestart) {
                        scheduleHistoryRecoveryPump(router)
                    }
                }
            }
        }
    }

    /**
     * Launches a single-flight, engine-owned background retry pump for deferred remote-signer
     * device-group work (pairing wraps, pending approvals, pending inbound Welcomes, and private
     * KeyPackage issuance) armed at the earliest backoff deadline, independent of whether the
     * Devices UI is open.
     */
    internal fun scheduleRemoteSignerRetryPump(
        targetRouter: DeviceGroupRouter? = null,
        delayMs: Long,
    ) {
        val router = targetRouter ?: initializedRouter ?: deviceGroupRouter ?: return
        val effectiveDelayMs = (remoteSignerRetryDelayOverrideMsForTest ?: delayMs).coerceAtLeast(1L)
        lifecycleLock.withLock {
            if (!active) return@withLock
            if (remoteSignerRetryJob?.isActive == true) {
                val existingNext = remoteSignerRetryNextDelayMs
                remoteSignerRetryNextDelayMs = if (existingNext == null) {
                    effectiveDelayMs
                } else {
                    minOf(existingNext, effectiveDelayMs)
                }
                if (remoteSignerRetrySleeping && effectiveDelayMs < remoteSignerRetryTargetDelayMs) {
                    // An earlier deadline arrived while sleeping; cancel current sleeper so finally restarts sooner.
                    remoteSignerRetryJob?.cancel()
                }
                return@withLock
            }
            remoteSignerRetryNextDelayMs = null
            remoteSignerRetryTargetDelayMs = effectiveDelayMs
            remoteSignerRetrySleeping = false
            remoteSignerRetryJob = scope.launch {
                var currentDelayMs = effectiveDelayMs
                try {
                    while (active) {
                        lifecycleLock.withLock { remoteSignerRetrySleeping = true }
                        try {
                            delay(currentDelayMs)
                        } finally {
                            lifecycleLock.withLock { remoteSignerRetrySleeping = false }
                        }
                        if (!active) break
                        val nextDelayMs = try {
                            router.runRemoteSignerRetryPass()
                        } catch (e: CancellationException) {
                            if (!active || coroutineContext[Job]?.isCancelled == true) {
                                throw e
                            }
                            logger.w("Remote-signer retry pump hit dependency cancellation while active; retrying: ${e.message}", e)
                            currentDelayMs.coerceAtMost(300_000L)
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            logger.w("Remote-signer retry pump stopping after rollback exception: ${e.message}", e)
                            null
                        } catch (t: Throwable) {
                            logger.w("Remote-signer retry pump pass failed; retrying: ${t.message}", t)
                            (currentDelayMs * 2L).coerceAtMost(300_000L)
                        }
                        val scheduledNext = lifecycleLock.withLock {
                            val pending = remoteSignerRetryNextDelayMs
                            remoteSignerRetryNextDelayMs = null
                            val resolved = when {
                                !active -> null
                                nextDelayMs != null && pending != null -> minOf(nextDelayMs, pending)
                                nextDelayMs != null -> nextDelayMs
                                else -> pending
                            }
                            val effectiveNext = resolved?.let { (remoteSignerRetryDelayOverrideMsForTest ?: it).coerceAtLeast(1L) }
                            remoteSignerRetryTargetDelayMs = effectiveNext ?: Long.MAX_VALUE
                            effectiveNext
                        }
                        if (scheduledNext == null) break
                        currentDelayMs = scheduledNext
                    }
                } finally {
                    val restartDelay = lifecycleLock.withLock {
                        if (remoteSignerRetryJob === coroutineContext[Job]) {
                            remoteSignerRetryJob = null
                        }
                        remoteSignerRetryTargetDelayMs = Long.MAX_VALUE
                        val pending = remoteSignerRetryNextDelayMs
                        remoteSignerRetryNextDelayMs = null
                        if (active) pending else null
                    }
                    if (restartDelay != null) {
                        scheduleRemoteSignerRetryPump(router, restartDelay)
                    }
                }
            }
        }
    }

    internal data class DeviceGroupRoomSyncPassResult(
        val needsMoreWork: Boolean,
        val madeProgress: Boolean = false,
    )

    /**
     * Launches a single-flight, engine-owned background room-sync pump with backoff whenever a
     * linked device group has multi-device work pending (PrivateKeyPackage exchange, sibling room
     * admission, repair, inventory publication, or un-acked outbound app events), independent of
     * whether the Devices UI is open.
     *
     * Runs inside [scope] so [awaitDrained] and [cancelForWipe] cleanly cancel and join it.
     */
    internal fun roomForgetGenerationsSizeForTest(): Int = lifecycleLock.withLock {
        roomForgetGenerations.size
    }

    internal fun beginOrdinaryRoomSave(routingId: String): Long {
        val normalized = routingId.lowercase()
        return lifecycleLock.withLock {
            inFlightOrdinaryRoomSaves[normalized] = (inFlightOrdinaryRoomSaves[normalized] ?: 0) + 1
            roomForgetGenerations[normalized] ?: 0L
        }
    }

    private fun pruneRoomForgetGenerationIfIdleLocked(normalized: HexKey) {
        if ((inFlightOrdinaryRoomSaves[normalized] ?: 0) == 0 && normalized !in pendingPostTxRoomRearms) {
            roomForgetGenerations.remove(normalized)
        }
    }

    internal fun forgetKnownOrdinaryRoom(routingId: String) {
        val normalized = routingId.lowercase()
        lifecycleLock.withLock {
            knownOrdinaryRoomIds.remove(normalized)
            pendingPostTxRoomRearms.remove(normalized)
            if ((inFlightOrdinaryRoomSaves[normalized] ?: 0) > 0) {
                roomForgetGenerations[normalized] = ++roomForgetSeq
            } else {
                roomForgetGenerations.remove(normalized)
            }
        }
    }

    private fun finishOrdinaryRoomSave(
        routingId: String,
        savedOrdinaryRoom: Boolean,
        inOuterTx: Boolean,
        preSaveForgetGen: Long,
    ) {
        val normalized = routingId.lowercase()
        if (!savedOrdinaryRoom) {
            lifecycleLock.withLock {
                val remaining = (inFlightOrdinaryRoomSaves[normalized] ?: 0) - 1
                if (remaining > 0) {
                    inFlightOrdinaryRoomSaves[normalized] = remaining
                } else {
                    inFlightOrdinaryRoomSaves.remove(normalized)
                }
                pruneRoomForgetGenerationIfIdleLocked(normalized)
            }
            return
        }
        if (!inOuterTx) {
            val (armRoomSync, leafRefreshOwner) = lifecycleLock.withLock {
                val remaining = (inFlightOrdinaryRoomSaves[normalized] ?: 0) - 1
                if (remaining > 0) {
                    inFlightOrdinaryRoomSaves[normalized] = remaining
                } else {
                    inFlightOrdinaryRoomSaves.remove(normalized)
                }
                val currentGen = roomForgetGenerations[normalized] ?: 0L
                val result = if (currentGen != preSaveForgetGen) {
                    false to null
                } else {
                    val isNew = knownOrdinaryRoomIds.add(normalized)
                    val shouldArmAny = isNew && postRestoreComplete && active
                    (shouldArmAny && initializedRouter != null) to
                        (if (shouldArmAny) leafCapabilityRefreshOwner else null)
                }
                pruneRoomForgetGenerationIfIdleLocked(normalized)
                result
            }
            if (armRoomSync) {
                scheduleDeviceGroupRoomSyncPump()
            }
            if (leafRefreshOwner != null) {
                scheduleLeafCapabilityRefreshPump(leafRefreshOwner)
            }
            return
        }
        var token = 0L
        val shouldLaunch = lifecycleLock.withLock {
            val remaining = (inFlightOrdinaryRoomSaves[normalized] ?: 0) - 1
            if (remaining > 0) {
                inFlightOrdinaryRoomSaves[normalized] = remaining
            } else {
                inFlightOrdinaryRoomSaves.remove(normalized)
            }
            val currentGen = roomForgetGenerations[normalized] ?: 0L
            if (currentGen != preSaveForgetGen ||
                !postRestoreComplete || !active || (initializedRouter == null && leafCapabilityRefreshOwner == null) ||
                normalized in knownOrdinaryRoomIds || normalized in pendingPostTxRoomRearms
            ) {
                pruneRoomForgetGenerationIfIdleLocked(normalized)
                false
            } else {
                token = ++postTxRoomRearmSeq
                pendingPostTxRoomRearms[normalized] = token
                true
            }
        }
        if (!shouldLaunch) return
        val launched = launchEngineTask {
            var committed = false
            var checkFailed = false
            try {
                // Wait for the outer writer transaction to commit or roll back.
                database.useWriterConnection { transactor ->
                    check(!transactor.inTransaction()) {
                        "Post-tx room-sync rearm unexpectedly entered an active transaction"
                    }
                }
                committed = (store as? RoutedMlsGroupStateStore)?.activeOwnRoomExists(routingId) == true
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                checkFailed = true
                logger.w("Post-tx room-sync rearm check failed for ${routingId.take(8)}…: ${t.message}", t)
            } finally {
                val (armRoomSync, leafRefreshOwner) = lifecycleLock.withLock {
                    val tokenMatches = pendingPostTxRoomRearms[normalized] == token
                    if (tokenMatches) {
                        pendingPostTxRoomRearms.remove(normalized)
                    }
                    val genMatches = (roomForgetGenerations[normalized] ?: 0L) == preSaveForgetGen
                    pruneRoomForgetGenerationIfIdleLocked(normalized)
                    when {
                        !tokenMatches || !genMatches || !postRestoreComplete || !active -> false to null
                        committed -> {
                            knownOrdinaryRoomIds.add(normalized)
                            (initializedRouter != null) to leafCapabilityRefreshOwner
                        }
                        checkFailed -> {
                            // Transient barrier/DB failure: schedule a fallback pump pass without latching.
                            (initializedRouter != null) to leafCapabilityRefreshOwner
                        }
                        else -> false to null
                    }
                }
                if (armRoomSync) {
                    scheduleDeviceGroupRoomSyncPump()
                }
                if (leafRefreshOwner != null) {
                    scheduleLeafCapabilityRefreshPump(leafRefreshOwner)
                }
            }
        }
        if (launched == null) {
            lifecycleLock.withLock {
                if (pendingPostTxRoomRearms[normalized] == token) {
                    pendingPostTxRoomRearms.remove(normalized)
                }
                pruneRoomForgetGenerationIfIdleLocked(normalized)
            }
        }
    }

    internal data class LeafCapabilityRefreshResult(
        val refreshedCount: Int = 0,
        val needsMoreWork: Boolean = false,
    )

    /**
     * Scans active current-profile ordinary rooms owned by [ownerPublicKey] and stages up to
     * [MAX_LEAF_REFRESHES_PER_PASS] exempt self-update commits for any room whose own leaf is
     * missing components in [GIZA_ORDINARY_SUPPORTED_COMPONENTS] (e.g., `0x800d`).
     *
     * Runs independently of Device Groups so single-device accounts also upgrade their leaves.
     */
    internal suspend fun refreshOwnLeafCapabilitiesOnce(
        ownerPublicKey: HexKey,
    ): LeafCapabilityRefreshResult {
        if (!active) return LeafCapabilityRefreshResult()
        ensureRestored()
        val normalizedOwner = ownerPublicKey.lowercase()
        val rooms = database.chatRoomDao().getChatRoomListByUserPublicKey(normalizedOwner)
        val fallbackRelays = Relays.DefaultDMRelayList.map { it.url }
        var refreshed = 0
        var needsMoreWork = false
        for (local in rooms) {
            if (!active) break
            val room = local.chatRoom
            if (!room.userPublicKey.equals(normalizedOwner, ignoreCase = true)) continue
            if (room.leftGroupAt != null || room.deletedAt != null) continue
            if (room.marmotProfile() != MarmotProfile.CURRENT) continue
            val routingId = local.routingId
            val group = groupFor(routingId) ?: continue
            if (!group.isLocalMember()) continue
            val state = group.currentGroupState()
            if (!state.isCurrentProfile || state.isDisbanded) continue
            if (DeviceRosterRules.rosterOf(group.view().extensions) != null) continue
            if (!ownLeafNeedsRefresh(routingId)) continue
            if (refreshed >= MAX_LEAF_REFRESHES_PER_PASS) {
                needsMoreWork = true
                break
            }
            if (!canPrepareLocalCommit(routingId) || !inbound.convergenceStatus(routingId).allowsOutboundWork) {
                needsMoreWork = true
                continue
            }
            val targetRelays = (
                group.roomRelays()
                    .ifEmpty { room.announcedRoomRelays() }
                    .ifEmpty { fallbackRelays }
                ).distinct()
            if (targetRelays.isEmpty()) continue
            val staged = try {
                database.marmotOutboundDao().refreshOwnLeafCapabilities(local, targetRelays)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Leaf capability refresh failed for ${room.id.take(8)}…: ${t.message}", t)
                false
            }
            if (staged) {
                refreshed++
            } else {
                needsMoreWork = true
            }
        }
        return LeafCapabilityRefreshResult(refreshedCount = refreshed, needsMoreWork = needsMoreWork)
    }

    /**
     * Starts a bounded, single-flight background pump refreshing this account's own MLS leaves
     * in pre-`0x800d` current-profile rooms.
     */
    internal fun scheduleLeafCapabilityRefreshPump(ownerPublicKey: HexKey) {
        val normalizedOwner = ownerPublicKey.trim().lowercase()
        if (normalizedOwner.isEmpty()) return
        lifecycleLock.withLock {
            if (!active) return@withLock
            leafCapabilityRefreshOwner = normalizedOwner
            if (leafCapabilityRefreshJob?.isActive == true) {
                leafCapabilityRefreshRescheduleRequested = true
                return@withLock
            }
            leafCapabilityRefreshRescheduleRequested = false
            leafCapabilityRefreshJob = scope.launch {
                var delayMs = leafCapabilityRefreshBaseDelayMsForTest.coerceAtLeast(1L)
                var idlePasses = 0
                var exitedCleanly = false
                try {
                    while (active) {
                        delay(delayMs)
                        if (!active) {
                            exitedCleanly = true
                            break
                        }
                        val owner = lifecycleLock.withLock { leafCapabilityRefreshOwner } ?: run {
                            exitedCleanly = true
                            break
                        }
                        val passResult = try {
                            refreshOwnLeafCapabilitiesOnce(owner)
                        } catch (e: CancellationException) {
                            if (!active || coroutineContext[Job]?.isCancelled == true) {
                                throw e
                            }
                            logger.w("Leaf capability refresh pump hit dependency cancellation: ${e.message}", e)
                            LeafCapabilityRefreshResult(needsMoreWork = true)
                        } catch (e: DatabaseStateRollbackException) {
                            logger.w("Leaf capability refresh pump stopping after rollback: ${e.message}", e)
                            exitedCleanly = true
                            break
                        } catch (t: Throwable) {
                            logger.w("Leaf capability refresh pump pass failed: ${t.message}", t)
                            LeafCapabilityRefreshResult(needsMoreWork = true)
                        }
                        if (!passResult.needsMoreWork) {
                            val shouldContinue = lifecycleLock.withLock {
                                if (leafCapabilityRefreshRescheduleRequested && active) {
                                    leafCapabilityRefreshRescheduleRequested = false
                                    delayMs = leafCapabilityRefreshBaseDelayMsForTest.coerceAtLeast(1L)
                                    idlePasses = 0
                                    true
                                } else {
                                    false
                                }
                            }
                            if (!shouldContinue) {
                                exitedCleanly = true
                                break
                            }
                        } else if (passResult.refreshedCount > 0) {
                            idlePasses = 0
                            delayMs = leafCapabilityRefreshBaseDelayMsForTest.coerceAtLeast(1L)
                        } else {
                            idlePasses++
                            if (idlePasses >= MAX_LEAF_CAPABILITY_REFRESH_IDLE_PASSES) {
                                exitedCleanly = true
                                break
                            }
                            delayMs = (delayMs * 2L).coerceAtMost(LEAF_CAPABILITY_REFRESH_MAX_DELAY_MS)
                        }
                    }
                    exitedCleanly = true
                } finally {
                    val restartOwner = lifecycleLock.withLock {
                        if (leafCapabilityRefreshJob === coroutineContext[Job]) {
                            leafCapabilityRefreshJob = null
                        }
                        val workerCancelled = coroutineContext[Job]?.isCancelled == true
                        val requested = !workerCancelled && (leafCapabilityRefreshRescheduleRequested || !exitedCleanly) && active
                        leafCapabilityRefreshRescheduleRequested = false
                        if (requested) leafCapabilityRefreshOwner else null
                    }
                    if (restartOwner != null) {
                        scheduleLeafCapabilityRefreshPump(restartOwner)
                    }
                }
            }
        }
    }

    internal fun rearmLeafCapabilityRefreshOnRoomJoin(ownerPublicKey: HexKey) {
        val normalized = ownerPublicKey.trim().lowercase()
        if (normalized.isEmpty()) return
        val shouldRearm = lifecycleLock.withLock {
            active && leafCapabilityRefreshOwner == normalized
        }
        if (shouldRearm) {
            scheduleLeafCapabilityRefreshPump(normalized)
        }
    }

    internal fun scheduleDeviceGroupRoomSyncPump(
        targetRouter: DeviceGroupRouter? = null,
        callerJob: Job? = null,
    ) {
        val router = targetRouter ?: initializedRouter ?: deviceGroupRouter ?: return
        lifecycleLock.withLock {
            if (!active) return@withLock
            if (callerJob != null && callerJob === deviceGroupRoomSyncJob && callerJob.isCancelled) {
                return@withLock
            }
            if (deviceGroupRoomSyncJob?.isActive == true) {
                deviceGroupRoomSyncRescheduleRequested = true
                return@withLock
            }
            deviceGroupRoomSyncRescheduleRequested = false
            deviceGroupRoomSyncJob = scope.launch {
                var delayMs = deviceGroupRoomSyncBaseDelayMsForTest.coerceAtLeast(1L)
                var exitedCleanly = false
                try {
                    while (active) {
                        delay(delayMs)
                        if (!active) {
                            exitedCleanly = true
                            break
                        }
                        val passResult = try {
                            router.runBackgroundRoomSyncPass()
                        } catch (e: CancellationException) {
                            if (!active || coroutineContext[Job]?.isCancelled == true) {
                                throw e
                            }
                            logger.w("Device-group room sync pump hit dependency cancellation while active; retrying with backoff: ${e.message}", e)
                            DeviceGroupRoomSyncPassResult(needsMoreWork = true)
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            logger.w("Device-group room sync pump stopping after rollback exception: ${e.message}", e)
                            exitedCleanly = true
                            break
                        } catch (t: Throwable) {
                            logger.w("Device-group room sync pump pass failed; retrying with backoff: ${t.message}", t)
                            DeviceGroupRoomSyncPassResult(needsMoreWork = true)
                        }
                        if (!passResult.needsMoreWork) {
                            val shouldContinue = lifecycleLock.withLock {
                                if (deviceGroupRoomSyncRescheduleRequested && active) {
                                    deviceGroupRoomSyncRescheduleRequested = false
                                    delayMs = deviceGroupRoomSyncBaseDelayMsForTest.coerceAtLeast(1L)
                                    true
                                } else {
                                    false
                                }
                            }
                            if (!shouldContinue) {
                                exitedCleanly = true
                                break
                            }
                        } else {
                            val rescheduled = lifecycleLock.withLock {
                                val flag = deviceGroupRoomSyncRescheduleRequested
                                deviceGroupRoomSyncRescheduleRequested = false
                                flag
                            }
                            delayMs = if (passResult.madeProgress || rescheduled) {
                                deviceGroupRoomSyncBaseDelayMsForTest.coerceAtLeast(1L)
                            } else {
                                (delayMs * 2L).coerceAtMost(DEVICE_GROUP_ROOM_SYNC_MAX_DELAY_MS)
                            }
                        }
                    }
                    exitedCleanly = true
                } finally {
                    val needsRestart = lifecycleLock.withLock {
                        if (deviceGroupRoomSyncJob === coroutineContext[Job]) {
                            deviceGroupRoomSyncJob = null
                        }
                        val workerCancelled = coroutineContext[Job]?.isCancelled == true
                        val requested = !workerCancelled && (deviceGroupRoomSyncRescheduleRequested || !exitedCleanly) && active
                        deviceGroupRoomSyncRescheduleRequested = false
                        requested
                    }
                    if (needsRestart) {
                        scheduleDeviceGroupRoomSyncPump(router)
                    }
                }
            }
        }
    }

    /**
     * The live group addressed by [routingId], or null when this device holds no
     * state for it.
     *
     * A room made or joined after the restore is loaded from its row the first time
     * it is asked for and handed to the manager, which owns it from then on.
     */
    /**
     * Full per-group restore reloading MLS state, sender ratchet, and retained epoch secrets
     * (unlike bare `adoptGroup`, which omits retained exporter epochs).
     */
    /**
     * Full verified restore reloading MLS state, validated sender ratchet, and retained epoch
     * secrets for [targetGroupIds] (or every persisted group when `null`). Evicts any partially
     * loaded group on error/incompleteness so stale generations or missing recovery windows can
     * never remain active in memory.
     *
     * When [isolateMalformed] is true (cold-start restore), a permanently malformed sender-ratchet
     * row isolates only that affected group while healthy groups finish restoring and syncing.
     */
    private suspend fun restoreGroupsVerified(
        targetGroupIds: Set<HexKey>?,
        isolateMalformed: Boolean = false,
    ) {
        val expectedIds = targetGroupIds ?: store.listGroups().toSet()
        val restoreCtx = RoutedMlsGroupStateStore.ScopedRestoreContext(groupIds = targetGroupIds)
        var firstFailure: Throwable? = null
        try {
            withContext(restoreCtx) {
                groupManager.restoreAll()
            }
        } catch (t: Throwable) {
            firstFailure = t
        }
        for (groupId in expectedIds) {
            val groupFailure = restoreCtx.failureFor(groupId)
            val expectedRetained = restoreCtx.expectedRetainedCount(groupId)
            val loadedGroup = groupManager.getGroup(groupId)
            val hasExpectedRetained = loadedGroup != null &&
                (expectedRetained == 0 || groupManager.retainedExporterSecrets(groupId).size >= expectedRetained)
            val complete = groupFailure == null &&
                restoreCtx.isComplete(groupId) &&
                loadedGroup != null &&
                hasExpectedRetained
            if (!complete) {
                if (loadedGroup != null) {
                    withContext(NonCancellable + RoutedMlsGroupStateStore.InMemoryEvictionContext(groupId)) {
                        groupManager.removeGroupState(groupId)
                    }
                }
                if (isolateMalformed && groupFailure is MalformedSenderRatchetException) {
                    isolateMalformedGroup(groupId, groupFailure)
                    continue
                }
                if (isolateMalformed && groupFailure is UnreadableMlsGroupStateException) {
                    markUnreadableStateGroup(groupId, groupFailure)
                    continue
                }
                if (firstFailure == null) {
                    firstFailure = groupFailure ?: IllegalStateException("Marmot restore incomplete for $groupId")
                }
            }
        }
        firstFailure?.let { throw it }
    }

    private suspend fun restoreGroupFromStore(groupId: HexKey) {
        beforePostRestoreGroupReloadForTest?.invoke(groupId)
        restoreGroupsVerified(targetGroupIds = setOf(groupId), isolateMalformed = false)
        inbound.trackGroup(groupId)
    }

    private suspend fun resumePendingLocalUnlinkReset(
        deviceGroups: com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager?,
        stores: DeviceGroupStores?,
    ) {
        if (stores == null) return
        if (stores.currentUnlinkScrubPhase() != DeviceGroupStores.UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET) return
        checkNotNull(deviceGroups) {
            "Pending local unlink reset cannot complete without MarmotDeviceGroupManager before MarmotEngine restore"
        }
        withStateTransition(allowDuringDeferredConvergenceReset = false) {
            deviceGroups.resetLocalCopy()
            stores.clearEpochLeafSlots()
            stores.sweepWorkAndHistoryAfterReset()
            stores.markLocalResetCompleteInScrubFence()
        }
    }

    internal enum class DeviceGroupReloadResult {
        READY,
        STALE_TARGET,
        RETRY_FAILED,
    }

    /**
     * Reloads or verifies the currently trusted non-unlinked device group inside [withStateTransition],
     * checking live vs. durable state/ratchet parity, resetting & reseeding convergence, and syncing
     * relay subscriptions before returning [DeviceGroupReloadResult.READY].
     */
    internal suspend fun restoreTrustedDeviceGroupLocked(expectedGroupId: HexKey?): DeviceGroupReloadResult {
        if (!active) return DeviceGroupReloadResult.RETRY_FAILED
        val stores = deviceStores ?: return DeviceGroupReloadResult.STALE_TARGET
        val deviceGroups = manager?.deviceGroups ?: return DeviceGroupReloadResult.RETRY_FAILED
        val trust = deviceGroups.trust()
        if (!trust.trustsDeviceGroup || trust.unlinked || stores.isWorkScrubbedUntilRelink()) {
            return DeviceGroupReloadResult.STALE_TARGET
        }
        val currentTrustedId = trust.trustedNostrGroupId ?: return DeviceGroupReloadResult.STALE_TARGET
        if (expectedGroupId != null && !expectedGroupId.equals(currentTrustedId, ignoreCase = true)) {
            return DeviceGroupReloadResult.STALE_TARGET
        }
        val targetId = store.listGroups().firstOrNull { it.equals(currentTrustedId, ignoreCase = true) }
            ?: currentTrustedId.lowercase()

        fun nullableBytesEqual(a: ByteArray?, b: ByteArray?): Boolean = when {
            a == null -> b == null
            else -> b != null && a.contentEquals(b)
        }

        fun sidecarBindingMatchesState(state: MlsGroupState, sidecar: OwnSenderRatchet): Boolean =
            sidecar.epoch == state.groupContext.epoch &&
                sidecar.leafIndex == state.myLeafIndex &&
                OwnSenderRatchet.binderFor(state.epochSecrets.encryptionSecret).contentEquals(sidecar.treeBinder)

        fun buildExpectedSnapshot(state: MlsGroupState, sidecarBytes: ByteArray?): Pair<ByteArray, ByteArray?>? {
            val expectedGroup = MlsGroup.restore(state, MarmotGroupPolicy)
            val baseRatchet = expectedGroup.exportOwnSenderRatchet()
            if (sidecarBytes != null) {
                val sidecar = OwnSenderRatchet.decodeTlsOrNull(sidecarBytes) ?: return null
                if (!sidecarBindingMatchesState(state, sidecar)) return null
                if (baseRatchet != null) {
                    if (
                        sidecar.handshakeGeneration == baseRatchet.handshakeGeneration &&
                        !sidecar.handshakeSecret.contentEquals(baseRatchet.handshakeSecret)
                    ) {
                        return null
                    }
                    if (
                        sidecar.applicationGeneration == baseRatchet.applicationGeneration &&
                        !sidecar.applicationSecret.contentEquals(baseRatchet.applicationSecret)
                    ) {
                        return null
                    }
                }
                expectedGroup.restoreOwnSenderRatchet(sidecar)
            }
            return expectedGroup.saveState().encodeTls() to expectedGroup.exportOwnSenderRatchet()?.encodeTls()
        }

        suspend fun matchesExactSnapshot(
            group: MlsGroup?,
            expectedStateBytes: ByteArray,
            expectedRatchetBytes: ByteArray?,
            expectedRetainedCount: Int,
        ): Boolean {
            if (group == null) return false
            if (expectedRetainedCount > 0 && groupManager.retainedExporterSecrets(targetId).size < expectedRetainedCount) {
                return false
            }
            val liveStateBytes = group.saveState().encodeTls()
            if (!liveStateBytes.contentEquals(expectedStateBytes)) return false
            val liveRatchetBytes = group.exportOwnSenderRatchet()?.encodeTls()
            return nullableBytesEqual(liveRatchetBytes, expectedRatchetBytes)
        }

        suspend fun evictAndFailReload(): DeviceGroupReloadResult {
            if (groupManager.getGroup(targetId) != null) {
                withContext(NonCancellable + RoutedMlsGroupStateStore.InMemoryEvictionContext(targetId)) {
                    groupManager.removeGroupState(targetId)
                }
            }
            return DeviceGroupReloadResult.RETRY_FAILED
        }

        val durableStateBytes = store.load(targetId) ?: return DeviceGroupReloadResult.STALE_TARGET
        val durableState = MlsGroupState.decodeTls(durableStateBytes)
        val durableRatchetBytes = store.loadSenderRatchet(targetId)
        val expectedRetainedCount = store.loadRetainedEpochs(targetId).size
        val (expectedStateBytes, expectedRatchetBytes) =
            buildExpectedSnapshot(durableState, durableRatchetBytes) ?: return evictAndFailReload()
        val liveGroup = groupManager.getGroup(targetId)
        val liveMatchesDurable = matchesExactSnapshot(
            group = liveGroup,
            expectedStateBytes = expectedStateBytes,
            expectedRatchetBytes = expectedRatchetBytes,
            expectedRetainedCount = expectedRetainedCount,
        )

        if (!liveMatchesDurable) {
            if (liveGroup != null) {
                withContext(NonCancellable + RoutedMlsGroupStateStore.InMemoryEvictionContext(targetId)) {
                    groupManager.removeGroupState(targetId)
                }
            }
            restoreGroupFromStore(targetId)
        }

        val postStateBytes = store.load(targetId) ?: return DeviceGroupReloadResult.STALE_TARGET
        val postState = MlsGroupState.decodeTls(postStateBytes)
        val postSidecarBytes = store.loadSenderRatchet(targetId)
        val postRetainedCount = store.loadRetainedEpochs(targetId).size
        val (postExpectedStateBytes, postExpectedRatchetBytes) =
            buildExpectedSnapshot(postState, postSidecarBytes) ?: return evictAndFailReload()
        val restoredGroup = groupManager.getGroup(targetId)
        if (!matchesExactSnapshot(restoredGroup, postExpectedStateBytes, postExpectedRatchetBytes, postRetainedCount)) {
            return evictAndFailReload()
        }

        val inOuterTx = database.useWriterConnection { it.inTransaction() }
        if (!nullableBytesEqual(postSidecarBytes, postExpectedRatchetBytes)) {
            if (postExpectedRatchetBytes == null || inOuterTx) {
                return evictAndFailReload()
            }
            val healed = stores.healSenderRatchetIfStateAndSidecarMatch(
                nostrGroupId = targetId,
                expectedStateBytes = postStateBytes,
                expectedPreviousSidecarBytes = postSidecarBytes,
                ratchetBytes = postExpectedRatchetBytes,
            )
            if (!healed) {
                return evictAndFailReload()
            }
            val reReadStateBytes = store.load(targetId) ?: return DeviceGroupReloadResult.STALE_TARGET
            val reReadState = MlsGroupState.decodeTls(reReadStateBytes)
            val reReadSidecarBytes = store.loadSenderRatchet(targetId)
            val reReadRetainedCount = store.loadRetainedEpochs(targetId).size
            val reReadExpected = buildExpectedSnapshot(reReadState, reReadSidecarBytes) ?: return evictAndFailReload()
            val reReadOk = nullableBytesEqual(reReadSidecarBytes, reReadExpected.second) &&
                matchesExactSnapshot(
                    group = groupManager.getGroup(targetId),
                    expectedStateBytes = reReadExpected.first,
                    expectedRatchetBytes = reReadExpected.second,
                    expectedRetainedCount = reReadRetainedCount,
                )
            if (!reReadOk) {
                return evictAndFailReload()
            }
        }

        pendingConvergenceResetGroups += targetId.lowercase()
        val flushed = flushDeferredConvergenceResetIfSafeLocked(inOuterTx = inOuterTx)
        if (!flushed) {
            return DeviceGroupReloadResult.RETRY_FAILED
        }
        manager.subscriptionManager.syncWithGroupManager(groupManager.activeGroupIds())
        return if (groupManager.getGroup(targetId) != null) {
            DeviceGroupReloadResult.READY
        } else {
            DeviceGroupReloadResult.RETRY_FAILED
        }
    }

    internal suspend fun loadGroupInStateTransitionLocked(routingId: HexKey): MlsGroup? {
        if (isIsolatedMalformedGroup(routingId)) return null
        groupManager.getGroup(routingId)?.let { cached ->
            if (pendingLazySubscriptionSync) {
                syncSubscriptionsAfterLazyRestore(routingId)
            }
            return cached
        }
        val loadedBytes = try {
            loadValidatedGroupState(routingId)
        } catch (e: UnreadableMlsGroupStateException) {
            markUnreadableStateGroup(routingId, e)
            return null
        }
        if (loadedBytes == null) return null
        clearUnreadableStateGroup(routingId)
        try {
            restoreGroupFromStore(routingId)
        } catch (e: MalformedSenderRatchetException) {
            isolateMalformedGroup(routingId, e)
            return null
        }
        syncSubscriptionsAfterLazyRestore(routingId)
        return groupManager.getGroup(routingId)
    }

    suspend fun groupFor(routingId: HexKey): MlsGroup? {
        ensureRestored()
        if (isIsolatedMalformedGroup(routingId)) return null
        if (!pendingLazySubscriptionSync) {
            groupManager.getGroup(routingId)?.let { return it }
        }
        return withStateTransitionLock {
            loadGroupInStateTransitionLocked(routingId)
        }
    }

    /**
     * Move [group] up to the sender ratchet position its own row records, as
     * `MlsGroupManager.restoreAll` does for the groups it loads.
     *
     * **Before `adoptGroup`, not after.** Adopting persists, and persisting rewrites
     * the ratchet row from the group it was handed -- so a group adopted at the
     * restored state's older position overwrites the record with that position, and
     * the generations between the two are published a second time under keys and
     * nonces already used. This is the half of the split the library cannot do for
     * the app: `restoreAll` is its own path and applies the record itself, while this
     * one is the app's, for a room first touched after that restore.
     *
     * The library decides whether the record applies at all: it is accepted only for
     * the epoch, the leaf and the exact secret tree it was taken from, and then only
     * where it moves a chain forward. So a record that does not belong to this state
     * is simply not applied.
     */
    private suspend fun applySenderRatchetRecord(routingId: HexKey, group: MlsGroup) {
        val bytes = store.loadSenderRatchet(routingId) ?: return
        val record = OwnSenderRatchet.decodeTlsOrNull(bytes) ?: return
        if (group.restoreOwnSenderRatchet(record)) {
            logger.d("${routingId.take(8)}… resumes at application generation ${record.applicationGeneration}")
        }
    }

    /**
     * Read one kind:445 against this database's groups, and write what the library
     * leaves in memory.
     *
     * The processor's own persistence is the manager's: a commit that advanced the
     * epoch is saved as it is applied, a staged proposal is saved as it is staged.
     * An application message is the one result that moves state and writes nothing,
     * because the manager has no small record for the receive side the way it has for
     * the send side -- decrypting generation N+1 before N derives N's key and keeps it
     * (RFC 9420 §9.1), and those keys are `(leafIndex, generation)` pairs for other
     * members' ratchets, which live in the group state and nowhere else.
     *
     * Not writing them does not lose the late message, and it is worth being exact
     * about that, because the opposite is what the original bug was.
     * `MlsGroupState` carries the skipped keys beside the ratchet positions they
     * belong to, so a state saved without a receive is an older *coherent* state, and
     * a position that has not passed the late generation derives it forward. quartz's
     * engine saved the positions and dropped the keys, which is the pair that lost
     * messages. What an unwritten row costs is the deriving -- every generation since
     * the last full save, re-derived on each restart, against `SecretTree`'s
     * thousand-step forward cap.
     *
     * The reason the write is here is the send side. Until the sender ratchet became
     * its own row, every sent message wrote the whole state, so the row could not
     * fall far behind inside an epoch; now nothing else would update it between epoch
     * changes, and a long-lived room would drift. It is a full save, which is the cost
     * the legacy pipeline has always paid -- `MlsGroupCache` saves the whole state
     * after every inbound event -- and it is paid on the receive path, where the
     * device is already doing an AEAD open and a database write for the event itself.
     *
     * The snapshot is taken through `readGroup`, under the lock the manager applies
     * commits under, so it cannot catch a commit half applied.
     *
     * See docs/mls-skipped-keys.md and docs/marmot-kmp.md, Phase 8.
     */
    suspend fun processGroupEvent(groupEvent: GroupEvent): GroupEventResult {
        mobi.giza.compose.extensions.QuartzLogRedaction.install()
        ensureRestored()
        return withStateTransitionAndSettlement { onSettled ->
            if (pendingConvergenceResetGroups.isNotEmpty()) {
                val inOuterTx = database.useWriterConnection { it.inTransaction() }
                requireNotBlockedByDeferredConvergenceResetLocked(
                    groupId = groupEvent.groupId(),
                    allowUnrelatedOpenPass = true,
                    inOuterTx = inOuterTx,
                )
            }
            val groupResult = RetainedEpochAppGuard.processGroupEventVerified(
                groupManager = groupManager,
                inbound = inbound,
                groupEvent = groupEvent,
                onSettledResolutions = onSettled,
            )
            afterGroupEventGuardedForTest?.invoke()
            if (groupResult is GroupEventResult.ApplicationMessage) {
                val encoded = groupManager.readGroup(groupResult.groupId) { it.saveState().encodeTls() }
                if (encoded != null) {
                    check(active) { "The profile's Marmot engine has been retired" }
                    store.save(groupResult.groupId, encoded, advanceRollbackEpoch = false)
                }
            }
            groupResult
        }
    }

    /** Processes one hidden device-group event through the engine guard while atomically staging any application sidecar. */
    internal suspend fun processDeviceGroupEvent(
        groupEvent: GroupEvent,
        rewoundClock: Long? = null,
        beforeSaveApplicationMessage: (suspend (GroupEventResult.ApplicationMessage) -> Boolean)? = null,
    ): GroupEventResult {
        mobi.giza.compose.extensions.QuartzLogRedaction.install()
        ensureRestored()
        return withStateTransitionAndSettlement(rewoundClock = rewoundClock) { onSettled ->
            if (pendingConvergenceResetGroups.isNotEmpty()) {
                val inOuterTx = database.useWriterConnection { it.inTransaction() }
                requireNotBlockedByDeferredConvergenceResetLocked(
                    groupId = groupEvent.groupId(),
                    allowUnrelatedOpenPass = true,
                    inOuterTx = inOuterTx,
                )
            }
            val activeManager = manager
            val targetGroupId = groupEvent.groupId()
            val echoedObligation = if (activeManager != null && targetGroupId != null) {
                gate.pendingFor(targetGroupId).firstOrNull { obligation ->
                    try {
                        Event.fromJson(obligation.outboundBytes.decodeToString()).id == groupEvent.id
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                }
            } else {
                null
            }
            if (echoedObligation != null) {
                val prevResolution = inbound.lastContestedResolution(targetGroupId!!)
                return@withStateTransitionAndSettlement try {
                    checkNotNull(activeManager).processGroupEvent(groupEvent)
                } finally {
                    val nextResolution = inbound.lastContestedResolution(targetGroupId)
                    if (nextResolution != null && nextResolution !== prevResolution) {
                        onSettled(listOf(nextResolution))
                    }
                }
            }
            val result = RetainedEpochAppGuard.processGroupEventVerified(
                groupManager = groupManager,
                inbound = inbound,
                groupEvent = groupEvent,
                onSettledResolutions = onSettled,
            )
            if (result is GroupEventResult.ApplicationMessage) {
                val encoded = groupManager.readGroup(result.groupId) { it.saveState().encodeTls() }
                if (encoded != null) {
                    beforeSaveHiddenApplicationMessageForTest?.invoke(result.groupId)
                    check(active) { "The profile's Marmot engine has been retired" }
                    if (beforeSaveApplicationMessage != null) {
                        if (store is RoutedMlsGroupStateStore) {
                            store.saveAtomicWith(result.groupId, encoded, advanceRollbackEpoch = false) {
                                beforeSaveApplicationMessage(result)
                            }
                        } else {
                            database.withMonotonicStateAdvance(shouldAdvance = { it }) {
                                val didSidecar = beforeSaveApplicationMessage(result)
                                store.save(result.groupId, encoded, advanceRollbackEpoch = false)
                                didSidecar
                            }
                        }
                    } else {
                        store.save(result.groupId, encoded, advanceRollbackEpoch = false)
                    }
                } else if (beforeSaveApplicationMessage != null) {
                    beforeSaveApplicationMessage(result)
                }
            }
            if (result is GroupEventResult.CommitPending && result.forkDetected) {
                settleLater()
            }
            when (result) {
                is GroupEventResult.ApplicationMessage ->
                    activeManager?.subscriptionManager?.updateGroupSince(result.groupId, groupEvent.createdAt)
                is GroupEventResult.CommitProcessed ->
                    activeManager?.subscriptionManager?.updateGroupSince(result.groupId, groupEvent.createdAt)
                is GroupEventResult.ProposalStaged ->
                    activeManager?.subscriptionManager?.updateGroupSince(result.groupId, groupEvent.createdAt)
                else -> Unit
            }
            result
            }
    }

    /**
     * Atomically verifies convergence + outbound gate state, stages a local commit on a clone,
     * and either installs it immediately ([installImmediately], founding Add only) or records a
     * durable [MarmotPublishObligation] under [withStateTransitionLock] so commit preparation can
     * never interleave with inbound commits or confirmations.
     */
    suspend fun prepareGatedCommit(
        routingId: HexKey,
        relays: List<String>,
        ignoringGate: LocalOutboundGate? = null,
        installImmediately: Boolean = false,
        onConfirmed: (suspend () -> Unit)? = null,
        persistInTransaction: (suspend (CommitResult, HexKey?) -> Unit)? = null,
        stage: suspend (MlsGroupManager, HexKey) -> MlsGroupManager.StagedCommit,
    ): Pair<CommitResult, HexKey?> {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = routingId,
                allowUnrelatedOpenPass = false,
                inOuterTx = inOuterTx,
            )
            groupFor(routingId)
                ?: throw MarmotMissingChatGroupException("No live group for $routingId")
            if (!inbound.convergenceStatus(routingId).allowsOutboundWork) {
                throw MarmotConvergencePendingException(
                    "The room is still settling two members' conflicting changes; try again in a moment"
                )
            }
            if (!installImmediately && !gate.canPrepareLocalCommit(routingId, ignoringGate = ignoringGate)) {
                throw MarmotCommitPendingException(
                    "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
                )
            }
            val staged = stage(groupManager, routingId)
            require(
                GovernanceGate.isValidFramedCommit(
                    priorState = staged.priorState,
                    framedCommitBytes = staged.result.framedCommitBytes,
                    preCommitExporterSecret = staged.result.preCommitExporterSecret,
                    pendingState = staged.pendingState,
                ),
            ) {
                "Refusing to stage MLS commit with invalid or contaminated framedCommitBytes"
            }
            if (installImmediately) {
                database.withMonotonicStateAdvance {
                    groupManager.installState(routingId, staged.pendingState)
                    persistInTransaction?.invoke(staged.result, null)
                }
                staged.result to null
            } else {
                var preparedObligationId: HexKey? = null
                val result = try {
                    database.withMonotonicStateAdvance {
                        val obligation = gate.prepare(
                            groupId = routingId,
                            staged = staged,
                            outboundBytes = staged.result.framedCommitBytes,
                            recipientScope = relays,
                        )
                        preparedObligationId = obligation.obligationId
                        persistInTransaction?.invoke(staged.result, obligation.obligationId)
                        staged.result to obligation.obligationId
                    }
                } catch (t: Throwable) {
                    preparedObligationId?.let { id ->
                        withContext(NonCancellable) {
                            // Fail closed against deleting committed state: ONLY resolve FAILED
                            // when inside an unwinding outer tx OR a successful durable lookup
                            // proves the obligation row was rolled back. If SQLite committed (e.g.
                            // post-commit platform finalization threw) or lookup itself failed
                            // transiently, preserve the gate and bind onConfirmed.
                            val provenAbsentInDb = inOuterTx || runCatching {
                                database.marmotPublishObligationDao().getAll().none { it.obligationId == id }
                            }.getOrDefault(false)
                            if (provenAbsentInDb) {
                                cancelFollowUp(id)
                                runCatching { gate.resolve(id, PublishOutcome.FAILED) }
                            } else if (onConfirmed != null) {
                                registerFollowUp(id, onConfirmed)
                            }
                        }
                    }
                    throw t
                }
                if (onConfirmed != null) {
                    withContext(NonCancellable) {
                        registerFollowUp(result.second, onConfirmed)
                    }
                }
                result
            }
        }
    }

    /**
     * Atomically verifies live group context matches [staged.priorState], builds the carrier
     * application event, raises the publish gate, executes [persistInTransaction] in the same
     * SQLite transaction (rolling back both durable rows and in-memory gate state on pre-commit
     * failure, while preserving committed obligations on post-commit platform finalization failure),
     * and binds any [onConfirmed] callback strictly to the resulting `obligationId` under
     * [withStateTransitionLock].
     *
     * Returns `null` without side effects when [shouldPrepare] evaluates to `false` under
     * [withStateTransitionLock] (for example when a concurrent retry already transitioned the proposal).
     */
    suspend fun prepareEnvelopeObligation(
        routingId: HexKey,
        staged: MlsGroupManager.StagedCommit,
        payload: ByteArray,
        relays: List<String>,
        onConfirmed: (suspend () -> Unit)? = null,
        shouldPrepare: (suspend () -> Boolean)? = null,
        persistInTransaction: (suspend (GroupEvent, MarmotPublishObligation) -> Unit)? = null,
    ): Pair<GroupEvent, MarmotPublishObligation>? {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = routingId,
                allowUnrelatedOpenPass = false,
                inOuterTx = inOuterTx,
            )
            if (shouldPrepare != null && !shouldPrepare()) {
                return@withStateTransitionLockContext null
            }
            val group = groupFor(routingId)
                ?: throw MarmotMissingChatGroupException("No live group for $routingId")
            if (!inbound.convergenceStatus(routingId).allowsOutboundWork) {
                throw MarmotConvergencePendingException(
                    "The room is still settling two members' conflicting changes; try again in a moment"
                )
            }
            if (!gate.canPrepareLocalCommit(routingId)) {
                throw MarmotCommitPendingException(
                    "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
                )
            }
            val liveContextBytes = group.saveState().groupContext.toTlsBytes()
            val priorContextBytes = staged.priorState.groupContext.toTlsBytes()
            if (!liveContextBytes.contentEquals(priorContextBytes)) {
                throw IllegalStateException(
                    "Live group state changed before governed envelope commit could be staged"
                )
            }
            require(
                GovernanceGate.isValidFramedCommit(
                    priorState = staged.priorState,
                    framedCommitBytes = staged.result.framedCommitBytes,
                    preCommitExporterSecret = staged.result.preCommitExporterSecret,
                    pendingState = staged.pendingState,
                ),
            ) {
                "Refusing to publish governed envelope with invalid or contaminated framedCommitBytes"
            }
            var preparedObligationId: HexKey? = null
            val prepared = try {
                database.withMonotonicStateAdvance(shouldAdvance = { it != null }) {
                    if (shouldPrepare != null) {
                        beforeEnvelopePreparationRecheckForTest?.invoke()
                    }
                    if (shouldPrepare != null && !shouldPrepare()) {
                        return@withMonotonicStateAdvance null
                    }
                    val carrier = outbound.buildGroupEventFromBytes(routingId, payload).signedEvent
                    val obligation = gate.prepare(
                        groupId = routingId,
                        staged = staged,
                        outboundBytes = staged.result.framedCommitBytes,
                        recipientScope = relays,
                    )
                    preparedObligationId = obligation.obligationId
                    persistInTransaction?.invoke(carrier, obligation)
                    carrier to obligation
                }
            } catch (t: Throwable) {
                preparedObligationId?.let { id ->
                    withContext(NonCancellable) {
                        // Fail closed against deleting committed state: ONLY resolve FAILED
                        // when inside an unwinding outer tx OR a successful durable lookup
                        // proves the obligation row was rolled back.
                        val provenAbsentInDb = inOuterTx || runCatching {
                            database.marmotPublishObligationDao().getAll().none { it.obligationId == id }
                        }.getOrDefault(false)
                        if (provenAbsentInDb) {
                            cancelFollowUp(id)
                            runCatching { gate.resolve(id, PublishOutcome.FAILED) }
                        } else if (onConfirmed != null) {
                            registerFollowUp(id, onConfirmed)
                        }
                    }
                }
                throw t
            }
            if (prepared != null && onConfirmed != null) {
                withContext(NonCancellable) {
                    registerFollowUp(prepared.second.obligationId, onConfirmed)
                }
            }
            prepared
        }
    }

    private suspend fun commitRowMatchesObligationPendingState(
        row: MarmotCommitResult,
        obligation: MarmotPublishObligation,
        exporterForValidation: ByteArray,
    ): Boolean? {
        val isLegacyObligationId = exporterForValidation.isNotEmpty() &&
            obligation.obligationId == MarmotPublishObligation.idFor(exporterForValidation)
        // NEVER trust `row.rejectedObligationBytes` as ownership proof, and ALWAYS verify against
        // `NostrEvent(row.id)` first when present so a previously healed or poisoned
        // `row.framedCommitBytes` cannot pass for another commit's obligation (GPT-P1 / Kimi-P1 #1).
        if (exporterForValidation.isNotEmpty()) {
            val exactEvent = database.nostrEventDao().getNostrEventById(row.id)
            if (exactEvent != null) {
                if (exactEvent.kind != GroupEvent.KIND) {
                    return false
                }
                val ge = GroupEvent(
                    exactEvent.id,
                    exactEvent.pubKey,
                    exactEvent.createdAt.epochSeconds,
                    exactEvent.tags,
                    exactEvent.content,
                    exactEvent.sig,
                )
                val extracted = GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = obligation.priorState,
                    groupEvent = ge,
                    preCommitExporterSecret = exporterForValidation,
                    chatRoomId = row.chatRoomId,
                )
                if (extracted != null) {
                    if (GovernanceGate.isValidFramedCommit(
                            priorState = obligation.priorState,
                            framedCommitBytes = extracted,
                            preCommitExporterSecret = exporterForValidation,
                            pendingState = obligation.pendingState,
                        )
                    ) {
                        return true
                    }
                    if (GovernanceGate.isValidFramedCommit(
                            priorState = obligation.priorState,
                            framedCommitBytes = extracted,
                            preCommitExporterSecret = exporterForValidation,
                            pendingState = null,
                        )
                    ) {
                        return false
                    }
                }
                // Present NostrEvent(row.id) could not be authenticated/matched: do NOT fall
                // through to mutable `row.framedCommitBytes`.
                return null
            }
        }
        val storedCommit = row.framedCommitBytes
        if (storedCommit.isNotEmpty()) {
            val matchesPending = GovernanceGate.isValidFramedCommit(
                priorState = obligation.priorState,
                framedCommitBytes = storedCommit,
                preCommitExporterSecret = exporterForValidation,
                pendingState = obligation.pendingState,
            )
            if (!isLegacyObligationId &&
                MarmotPublishObligation.idFor(storedCommit) == obligation.obligationId &&
                matchesPending
            ) {
                return true
            }
            if (!matchesPending &&
                GovernanceGate.isValidFramedCommit(
                    priorState = obligation.priorState,
                    framedCommitBytes = storedCommit,
                    preCommitExporterSecret = exporterForValidation,
                    pendingState = null,
                )
            ) {
                return false
            }
        }
        return null
    }

    private suspend fun resolveAuthoritativeCommitRowLocked(
        obligation: MarmotPublishObligation,
        commitEventId: HexKey?,
        exporterSecret: ByteArray?,
    ): Pair<MarmotCommitResult?, Boolean> {
        val exporterForValidation = exporterSecret ?: ByteArray(0)
        if (commitEventId != null) {
            val exactRow = database.marmotCommitResultDao().getMarmotCommitRequestById(commitEventId)
                ?: return null to true
            if (exactRow.obligationId != null && exactRow.obligationId != obligation.obligationId) {
                return null to true
            }
            val match = commitRowMatchesObligationPendingState(exactRow, obligation, exporterForValidation)
            if (match == true) {
                return exactRow to false
            }
            if (match == false) {
                return null to true
            }
            // `match == null` (unprovable): refuse if colliding siblings exist under the same
            // obligationId so an unproven event never discards or wipes another commit's obligation;
            // allow sole pre-fix unrecoverable rows to reach destructive cleanup (GLM-P2).
            val siblings = database.marmotCommitResultDao().getAllByObligationId(obligation.obligationId)
            return if (siblings.any { it.id != commitEventId }) {
                null to true
            } else {
                exactRow to false
            }
        }
        val candidates = database.marmotCommitResultDao().getAllByObligationId(obligation.obligationId)
        if (candidates.isEmpty()) return null to false
        if (candidates.size == 1) {
            val single = candidates.single()
            if (commitRowMatchesObligationPendingState(single, obligation, exporterForValidation) == false) {
                return null to false
            }
            return single to false
        }
        // Multiple legacy rows share idFor(preCommitExporterSecret): select only a row
        // cryptographically bound to this obligation's exact pendingState (never guess).
        val exactMatches = candidates.filter { candidate ->
            commitRowMatchesObligationPendingState(candidate, obligation, exporterForValidation) == true
        }
        return exactMatches.singleOrNull() to false
    }

    private suspend fun markConfirmedTargetRowLocked(
        obligation: MarmotPublishObligation,
        commitEventId: HexKey?,
        confirmedAt: Instant,
    ) {
        val exporterSecret = runCatching {
            MlsGroup.restore(obligation.priorState, MarmotGroupPolicy).exporterSecret()
        }.getOrNull()
        val exporterForValidation = exporterSecret ?: ByteArray(0)
        val isLegacyObligationId = exporterForValidation.isNotEmpty() &&
            obligation.obligationId == MarmotPublishObligation.idFor(exporterForValidation)
        val (targetRow, explicitMismatch) = resolveAuthoritativeCommitRowLocked(
            obligation = obligation,
            commitEventId = commitEventId,
            exporterSecret = exporterSecret,
        )
        if (!explicitMismatch && targetRow != null) {
            if (isLegacyObligationId &&
                commitRowMatchesObligationPendingState(targetRow, obligation, exporterForValidation) != true
            ) {
                return
            }
            database.marmotCommitResultDao().markConfirmedById(
                nostrEventId = targetRow.id,
                confirmedAt = confirmedAt,
            )
        }
    }

    /**
     * Validates [obligation]'s `outboundBytes` against `priorState` and `pendingState`, and heals
     * or fails closed any legacy pre-fix obligation whose `outboundBytes` stored
     * `preCommitExporterSecret` instead of TLS-framed MLS commit bytes (H5 conditional, covering
     * surviving `PUBLISHED` / rejected / replay obligations that already passed
     * `GovernanceManager.publish()`).
     *
     * Must be invoked while holding [stateTransitionMutex] (via [withStateTransitionLock] or
     * [withStateTransitionLockContext]).
     */
    private suspend fun sanitizeOrFailObligationLocked(
        obligation: MarmotPublishObligation,
        commitEventId: HexKey? = null,
        resolveFromGateOnUnrecoverable: Boolean,
        preserveStateOnUnrecoverable: Boolean = false,
        rejectExpiredUnconfirmed: Boolean = false,
    ): MarmotPublishObligation? {
        val priorExporterSecret = runCatching {
            MlsGroup.restore(obligation.priorState, MarmotGroupPolicy).exporterSecret()
        }.getOrNull()
        val (commitRow, explicitMismatch) = resolveAuthoritativeCommitRowLocked(
            obligation = obligation,
            commitEventId = commitEventId,
            exporterSecret = priorExporterSecret,
        )
        if (explicitMismatch) {
            logger.w(
                "Refusing cross-commit obligation match for event ${commitEventId?.take(8)}… " +
                    "sharing legacy obligation ${obligation.obligationId.take(8)}…",
            )
            return null
        }
        if (rejectExpiredUnconfirmed &&
            commitRow != null &&
            commitRow.confirmedAt == null &&
            commitRow.deletedAt != null
        ) {
            return null
        }
        val exporterSecret = commitRow?.preCommitExporterSecret?.takeIf { it.isNotEmpty() }
            ?: priorExporterSecret
        val exporterForValidation = exporterSecret ?: ByteArray(0)
        val isLegacyObligationId = exporterForValidation.isNotEmpty() &&
            obligation.obligationId == MarmotPublishObligation.idFor(exporterForValidation)
        val rowProvenOwner = commitRow != null &&
            commitRowMatchesObligationPendingState(commitRow, obligation, exporterForValidation) == true

        if (
            GovernanceGate.isValidFramedCommit(
                priorState = obligation.priorState,
                framedCommitBytes = obligation.outboundBytes,
                preCommitExporterSecret = exporterForValidation,
                pendingState = obligation.pendingState,
            )
        ) {
            if (!isLegacyObligationId || rowProvenOwner) {
                return obligation
            }
            logger.w(
                "Refusing legacy obligation ${obligation.obligationId.take(8)}… lacking row-owned cryptographic pendingState proof; preserving state",
            )
            return null
        }

        val chatRoomId = commitRow?.chatRoomId
            ?: runCatching { database.marmotRoutingDao().chatRoomIdFor(obligation.groupId) }.getOrNull()
        val expectedPriorCtx = obligation.priorState.groupContext.toTlsBytes()
        val expectedPendingCtx = obligation.pendingState.groupContext.toTlsBytes()

        fun isValidCandidate(candidate: ByteArray?): ByteArray? =
            candidate?.takeIf {
                GovernanceGate.isValidFramedCommit(
                    priorState = obligation.priorState,
                    framedCommitBytes = it,
                    preCommitExporterSecret = exporterForValidation,
                    pendingState = obligation.pendingState,
                )
            }

        // 1. Authoritative commit row keyed specifically to this obligationId / commitEventId.
        var recovered: ByteArray? = if (!isLegacyObligationId || rowProvenOwner) {
            isValidCandidate(commitRow?.framedCommitBytes)
        } else {
            null
        }

        // 2. Matching governed proposal requiring BOTH exact priorState AND pendingState GroupContexts,
        //    and bound to commitRow.id when legacy ID collision is possible.
        if (recovered == null && chatRoomId != null && exporterSecret != null && exporterSecret.isNotEmpty() && (!isLegacyObligationId || rowProvenOwner)) {
            val proposals = database.governanceProposalDao().getForRoom(chatRoomId)
            for (proposal in proposals) {
                if (proposal.epoch != obligation.priorState.groupContext.epoch) continue
                val exactStateMatch = runCatching {
                    val pPrior = MlsGroupState.decodeTls(proposal.priorStateHex.hexToByteArray())
                    val pPending = MlsGroupState.decodeTls(proposal.pendingStateHex.hexToByteArray())
                    pPrior.groupContext.toTlsBytes().contentEquals(expectedPriorCtx) &&
                        pPending.groupContext.toTlsBytes().contentEquals(expectedPendingCtx)
                }.getOrDefault(false)
                if (!exactStateMatch) continue
                val decrypted = runCatching {
                    val ev = Event.fromJson(proposal.commitEventJson)
                    GroupEventEncryption.decrypt(ev.content, exporterSecret)
                }.getOrNull()
                recovered = isValidCandidate(decrypted)
                if (recovered != null) break
            }
        }

        // 3. Exact commit/carrier NostrEvent referenced by commitRow.id ONLY (authenticates both
        //    bare commits and governed GovernanceCarrierEvent/OwnCommitEvent envelopes).
        if (recovered == null && commitRow != null && exporterSecret != null && exporterSecret.isNotEmpty()) {
            val exactEvent = database.nostrEventDao().getNostrEventById(commitRow.id)
            if (exactEvent != null && exactEvent.kind == GroupEvent.KIND) {
                val ge = GroupEvent(
                    exactEvent.id,
                    exactEvent.pubKey,
                    exactEvent.createdAt.epochSeconds,
                    exactEvent.tags,
                    exactEvent.content,
                    exactEvent.sig,
                )
                val extracted = GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = obligation.priorState,
                    groupEvent = ge,
                    preCommitExporterSecret = exporterSecret,
                    chatRoomId = commitRow.chatRoomId,
                )
                recovered = isValidCandidate(extracted)
            }
        }

        val recoveredAllowed = recovered != null && (!isLegacyObligationId || rowProvenOwner)
        if (recovered != null && recoveredAllowed) {
            // Preserve `obligation.obligationId` in memory: `MarmotPublishObligation.decodeTls`
            // derives `obligationId = idFor(outboundBytes)`, so re-encoding `recovered` into
            // `MarmotPublishObligation` / `rejectedObligationBytes` would change `obligationId`
            // away from `commitRow.obligationId` and `followUpsByObligation`. Both columns are
            // already AEAD-encrypted at rest and deleted/cleared upon confirmation; healing
            // `commitRow.framedCommitBytes` and returning `healed` guarantees `inbound.recordLocalCommit`
            // and `GovernanceGate.commitMembershipDelta` only ever see validated TLS commit bytes.
            val healed = MarmotPublishObligation(
                obligationId = obligation.obligationId,
                groupId = obligation.groupId,
                outboundBytes = recovered,
                recipientScope = obligation.recipientScope,
                priorState = obligation.priorState,
                pendingState = obligation.pendingState,
            )
            val needsCommitRowHeal = commitRow != null && !commitRow.framedCommitBytes.contentEquals(recovered)
            if (needsCommitRowHeal) {
                database.withMonotonicStateAdvance {
                    database.marmotCommitResultDao().upsert(
                        commitRow.copy(
                            framedCommitBytes = recovered,
                            updatedAt = Clock.System.now(),
                        ),
                    )
                }
                database.scrubFreedPages()
            }
            logger.w(
                "Healed legacy contaminated publish obligation ${obligation.obligationId.take(8)}… " +
                    "for ${obligation.groupId.take(8)}… from authenticated commit event",
            )
            return healed
        }

        // If the commit was ALREADY confirmed (`confirmedAt != null`) or the caller explicitly asks
        // to preserve recovery state (`replayConfirmedSideEffects`), NEVER destroy
        // `rejectedObligationBytes` / `framedCommitBytes`, NEVER mark `deletedAt` / `STALE`, and
        // NEVER cancel follow-ups: the caller must fail explicitly so recovery state remains intact.
        if (preserveStateOnUnrecoverable || commitRow?.confirmedAt != null) {
            logger.w(
                "Confirmed commit ${obligation.obligationId.take(8)}… on ${obligation.groupId.take(8)}… " +
                    "has unrecoverable contaminated bytes; preserving recovery snapshot for explicit retry",
            )
            return null
        }

        val wasInGate = gate.allPending().any { it.obligationId == obligation.obligationId }
        val now = Clock.System.now()
        database.withMonotonicStateAdvance(
            shouldAdvance = { (resolveFromGateOnUnrecoverable && wasInGate) || commitRow != null },
        ) {
            if (resolveFromGateOnUnrecoverable && wasInGate) {
                gate.resolve(obligation.obligationId, PublishOutcome.FAILED)
            }
            if (commitRow != null) {
                database.marmotCommitResultDao().upsert(
                    commitRow.copy(
                        framedCommitBytes = ByteArray(0),
                        rejectedObligationBytes = null,
                        deletedAt = commitRow.deletedAt ?: now,
                        updatedAt = now,
                    ),
                )
            }
            if (chatRoomId != null) {
                val matchingProposals = database.governanceProposalDao().getForRoom(chatRoomId).filter { proposal ->
                    (proposal.stage == GovernanceProposalStage.SIGNING ||
                        proposal.stage == GovernanceProposalStage.PUBLISHED) &&
                        proposal.epoch == obligation.priorState.groupContext.epoch &&
                        runCatching {
                            val pPrior = MlsGroupState.decodeTls(proposal.priorStateHex.hexToByteArray())
                            val pPending = MlsGroupState.decodeTls(proposal.pendingStateHex.hexToByteArray())
                            pPrior.groupContext.toTlsBytes().contentEquals(expectedPriorCtx) &&
                                pPending.groupContext.toTlsBytes().contentEquals(expectedPendingCtx)
                        }.getOrDefault(false)
                }
                for (proposal in matchingProposals) {
                    database.governanceProposalDao().upsert(
                        proposal.copy(
                            stage = GovernanceProposalStage.STALE,
                            updatedAt = now,
                        ),
                    )
                }
            }
        }
        cancelFollowUp(obligation.obligationId)
        database.scrubFreedPages()
        logger.w(
            "Refusing unrecoverable contaminated publish obligation ${obligation.obligationId.take(8)}… " +
                "for ${obligation.groupId.take(8)}…; discarded obligation and scrubbed commit bytes",
        )
        return null
    }

    internal suspend fun sanitizeObligationForTest(
        obligation: MarmotPublishObligation,
        commitEventId: HexKey? = null,
        resolveFromGateOnUnrecoverable: Boolean = true,
    ): MarmotPublishObligation? = withStateTransitionLockContext {
        sanitizeOrFailObligationLocked(
            obligation = obligation,
            commitEventId = commitEventId,
            resolveFromGateOnUnrecoverable = resolveFromGateOnUnrecoverable,
        )
    }

    /**
     * A relay accepted the commit behind [obligationId]: validates the full live `GroupContext`
     * against the obligation's `priorState` / `pendingState` under [withStateTransitionLock] so a
     * late OK can never overwrite an already-applied inbound commit, installs `pendingState` and
     * stamps `MarmotCommitResult.confirmedAt` in the same atomic transaction, and informs
     * convergence of the commit we authored. Any obligation-bound follow-up is retained until
     * room lookup, membership reconciliation, and `continueDisband` succeed so a transient
     * failure remains resumable on retry.
     */
    suspend fun confirmPublished(
        obligationId: HexKey,
        commitEventId: HexKey? = null,
    ): CommitApplyOutcome {
        ensureRestored()
        val expected = gate.allPending().firstOrNull { it.obligationId == obligationId }
        val (outcome, confirmedObligation) = fencingCommit(expected) { withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = null,
                allowUnrelatedOpenPass = false,
                inOuterTx = inOuterTx,
            )
            val rawObligation = gate.allPending().firstOrNull { it.obligationId == obligationId }
                ?: return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            val obligation = sanitizeOrFailObligationLocked(
                obligation = rawObligation,
                commitEventId = commitEventId,
                resolveFromGateOnUnrecoverable = true,
            ) ?: return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            val group = groupFor(obligation.groupId)
            val liveContextBytes = group?.saveState()?.groupContext?.toTlsBytes()
            val pendingContextBytes = obligation.pendingState.groupContext.toTlsBytes()
            val priorContextBytes = obligation.priorState.groupContext.toTlsBytes()

            if (liveContextBytes != null && liveContextBytes.contentEquals(pendingContextBytes)) {
                database.withMonotonicStateAdvance {
                    gate.resolve(obligationId, PublishOutcome.FAILED)
                    markConfirmedTargetRowLocked(
                        obligation = obligation,
                        commitEventId = commitEventId,
                        confirmedAt = Clock.System.now(),
                    )
                }
                inbound.recordLocalCommit(
                    groupId = obligation.groupId,
                    framedCommitBytes = obligation.outboundBytes,
                    sourceEpoch = obligation.priorState.groupContext.epoch,
                    preState = obligation.priorState,
                )
                return@withStateTransitionLockContext (CommitApplyOutcome.ALREADY_APPLIED to obligation)
            }

            if (liveContextBytes == null || !liveContextBytes.contentEquals(priorContextBytes)) {
                // Live group already advanced onto another branch/epoch (e.g. an inbound commit B
                // landed while this local commit A was in flight): refuse to overwrite live state
                // and drop the stale obligation and its own follow-up from the gate.
                gate.resolve(obligationId, PublishOutcome.FAILED)
                cancelFollowUp(obligationId)
                logger.w(
                    "Refusing stale confirmPublished for ${obligationId.take(8)}… on ${obligation.groupId.take(8)}…: " +
                        "live GroupContext (epoch=${group?.epoch}) does not match priorState (epoch=${obligation.priorState.groupContext.epoch})"
                )
                return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            }

            database.withMonotonicStateAdvance {
                gate.resolve(obligationId, PublishOutcome.CONFIRMED)
                markConfirmedTargetRowLocked(
                    obligation = obligation,
                    commitEventId = commitEventId,
                    confirmedAt = Clock.System.now(),
                )
            }
            inbound.recordLocalCommit(
                groupId = obligation.groupId,
                framedCommitBytes = obligation.outboundBytes,
                sourceEpoch = obligation.priorState.groupContext.epoch,
                preState = obligation.priorState,
            )
            logger.i("Commit ${obligationId.take(8)}… confirmed; ${obligation.groupId.take(8)}… is at epoch ${obligation.pendingState.groupContext.epoch}")
            CommitApplyOutcome.APPLIED to obligation
        } }
        database.flushPendingWalScrubIfNeeded()

        if (confirmedObligation != null && (outcome == CommitApplyOutcome.APPLIED || outcome == CommitApplyOutcome.ALREADY_APPLIED)) {
            applyConfirmedCommitSideEffects(confirmedObligation, allowFollowUp = true)
            rearmRoomSyncIfPendingSiblingAdd(confirmedObligation.obligationId)
            rearmLeafCapabilityRefreshIfNeeded()
        }
        return outcome
    }

    private suspend fun rearmLeafCapabilityRefreshIfNeeded() {
        val owner = lifecycleLock.withLock { if (active) leafCapabilityRefreshOwner else null } ?: return
        val hasMissing = try {
            withStateTransitionLock {
                groupManager.activeGroupIds().any { groupManager.ownLeafMissingComponents(it).isNotEmpty() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed checking missing leaf components for refresh rearm: ${t.message}", t)
            false
        }
        if (hasMissing) {
            scheduleLeafCapabilityRefreshPump(owner)
        }
    }

    private suspend fun rearmRoomSyncIfPendingSiblingAdd(obligationId: HexKey) {
        if (!active || initializedRouter == null) return
        val shouldArm = try {
            deviceStores?.loadPendingSiblingAdds()?.any {
                it.obligationId.equals(obligationId, ignoreCase = true)
            } == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w(
                "Failed checking PendingSiblingAdd for ${obligationId.take(8)}…; scheduling fallback room-sync pass: ${t.message}",
                t,
            )
            true
        }
        if (shouldArm) {
            scheduleDeviceGroupRoomSyncPump()
        }
    }

    /** Returns the TLS-encoded pending [MarmotPublishObligation] bytes for [obligationId], if still pending. */
    suspend fun pendingObligationBytes(
        obligationId: HexKey,
        commitEventId: HexKey? = null,
    ): ByteArray? {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            val raw = gate.allPending().firstOrNull { it.obligationId == obligationId }
                ?: return@withStateTransitionLockContext null
            // Verify recoverability (failing closed and dropping unrecoverable contaminated rows),
            // then return `raw.encodeTls()` so `decodeTls` preserves the exact `obligationId`.
            sanitizeOrFailObligationLocked(
                obligation = raw,
                commitEventId = commitEventId,
                resolveFromGateOnUnrecoverable = true,
            ) ?: return@withStateTransitionLockContext null
            raw.encodeTls()
        }
    }

    /**
     * Replays convergence tracking (when live state still matches `pendingState`) and always
     * replays idempotent post-commit membership/disband side effects for a commit that is ALREADY
     * durably confirmed (`confirmedAt` / `viewedAt`).
     *
     * Any follow-up bound strictly to this obligation's ID is retained across fallible side effects
     * and consumed only after those side effects succeed (when live state still matches
     * `pendingState`), so a transient throw never loses the second step and a stale replay never
     * touches another commit's follow-up.
     */
    suspend fun replayConfirmedSideEffects(
        obligationBytes: ByteArray,
        commitEventId: HexKey? = null,
    ) {
        ensureRestored()
        val rawObligation = try {
            MarmotPublishObligation.decodeTls(obligationBytes)
        } catch (err: Throwable) {
            logger.w("Failed to decode retained obligation for confirmed replay: ${err.message}")
            throw IllegalStateException("Failed to decode retained obligation for confirmed replay", err)
        }

        val (matchesLivePending, sanitized) = withStateTransitionLock {
            val healedOrValid = sanitizeOrFailObligationLocked(
                obligation = rawObligation,
                commitEventId = commitEventId,
                resolveFromGateOnUnrecoverable = false,
                preserveStateOnUnrecoverable = true,
            ) ?: return@withStateTransitionLock (false to null)
            val group = groupFor(healedOrValid.groupId) ?: return@withStateTransitionLock (false to healedOrValid)
            val liveContextBytes = group.saveState().groupContext.toTlsBytes()
            val pendingContextBytes = healedOrValid.pendingState.groupContext.toTlsBytes()
            if (liveContextBytes.contentEquals(pendingContextBytes)) {
                inbound.recordLocalCommit(
                    groupId = healedOrValid.groupId,
                    framedCommitBytes = healedOrValid.outboundBytes,
                    sourceEpoch = healedOrValid.priorState.groupContext.epoch,
                    preState = healedOrValid.priorState,
                )
                true to healedOrValid
            } else {
                cancelFollowUp(healedOrValid.obligationId)
                false to healedOrValid
            }
        }
        database.flushPendingWalScrubIfNeeded()
        val validObligation = sanitized ?: throw IllegalStateException(
            "Confirmed commit ${rawObligation.obligationId.take(8)}… has unrecoverable contaminated obligation bytes; preserving recovery snapshot for retry",
        )

        applyConfirmedCommitSideEffects(validObligation, allowFollowUp = matchesLivePending)
    }

    /**
     * Recovers a commit that was previously discarded via [discardRejected] when a relay later
     * echoes the exact signed commit event (M9).
     *
     * Runs the complete `groupContext.toTlsBytes()` comparison, `installState`, and durable
     * `MarmotCommitResult.confirmedAt` marking atomically under [withStateTransitionLock]:
     * - If live `groupContext` already equals `pendingState.groupContext`, idempotently stamps
     *   `confirmedAt`, replays convergence recording and post-commit side effects
     *   ([CommitApplyOutcome.ALREADY_APPLIED]).
     * - If live `groupContext` equals `priorState.groupContext`, atomically snapshots any
     *   conflicting unconfirmed replacement obligation onto its `MarmotCommitResult`, resolves it
     *   out of `gate`, installs `pendingState`, and stamps `confirmedAt` ([CommitApplyOutcome.APPLIED]).
     * - Otherwise refuses to overwrite live state and returns [CommitApplyOutcome.NOT_APPLICABLE].
     */
    suspend fun recoverRejectedCommit(
        obligationBytes: ByteArray,
        commitEventId: HexKey? = null,
    ): CommitApplyOutcome {
        ensureRestored()
        val rawObligation = runCatching { MarmotPublishObligation.decodeTls(obligationBytes) }
            .onFailure { logger.w("Failed to decode retained rejected obligation: ${it.message}") }
            .getOrNull()
            ?: return CommitApplyOutcome.NOT_APPLICABLE

        val (outcome, sanitizedObligation) = fencingCommit(rawObligation) { withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = null,
                allowUnrelatedOpenPass = false,
                inOuterTx = inOuterTx,
            )
            val obligation = sanitizeOrFailObligationLocked(
                obligation = rawObligation,
                commitEventId = commitEventId,
                resolveFromGateOnUnrecoverable = false,
                rejectExpiredUnconfirmed = true,
            ) ?: return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            val group = groupFor(obligation.groupId)
                ?: return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            val liveContextBytes = group.saveState().groupContext.toTlsBytes()
            val pendingContextBytes = obligation.pendingState.groupContext.toTlsBytes()

            // Idempotent crash/re-echo recovery: pendingState is already installed, so ensure
            // confirmedAt is stamped and recordLocalCommit (idempotent); any follow-up bound to
            // this obligationId is consumed only after side effects succeed below.
            if (liveContextBytes.contentEquals(pendingContextBytes)) {
                markConfirmedTargetRowLocked(
                    obligation = obligation,
                    commitEventId = commitEventId,
                    confirmedAt = Clock.System.now(),
                )
                inbound.recordLocalCommit(
                    groupId = obligation.groupId,
                    framedCommitBytes = obligation.outboundBytes,
                    sourceEpoch = obligation.priorState.groupContext.epoch,
                    preState = obligation.priorState,
                )
                return@withStateTransitionLockContext (CommitApplyOutcome.ALREADY_APPLIED to obligation)
            }

            // Require exact full GroupContext match (version, cipherSuite, groupId, epoch,
            // treeHash, confirmedTranscriptHash, extensions) against priorState before installing.
            val priorContextBytes = obligation.priorState.groupContext.toTlsBytes()
            if (!liveContextBytes.contentEquals(priorContextBytes)) {
                cancelFollowUp(obligation.obligationId)
                logger.w(
                    "Cannot recover rejected commit ${obligation.obligationId.take(8)}… for ${obligation.groupId.take(8)}…: " +
                        "live GroupContext (epoch=${group.epoch}) does not match priorState (epoch=${obligation.priorState.groupContext.epoch})"
                )
                return@withStateTransitionLockContext (CommitApplyOutcome.NOT_APPLICABLE to null)
            }

            val conflictingPending = gate.pendingFor(obligation.groupId)
                .filter { it.priorState.groupContext.toTlsBytes().contentEquals(priorContextBytes) }
            database.withMonotonicStateAdvance {
                // If an unconfirmed local replacement commit B is currently staged against the same
                // priorState, retain B's serialized obligation on B's MarmotCommitResult BEFORE
                // resolving B out of the gate. That way, if a relay later sends OK for B, B's
                // confirmation path runs recoverRejectedCommit(B), sees liveState == A != B, and
                // marks B superseded instead of falsely delivering B's Welcome or marking B PUBLISHED.
                for (pending in conflictingPending) {
                    val (pendingCommitRow, mismatch) = resolveAuthoritativeCommitRowLocked(
                        obligation = pending,
                        commitEventId = null,
                        exporterSecret = runCatching {
                            MlsGroup.restore(pending.priorState, MarmotGroupPolicy).exporterSecret()
                        }.getOrNull(),
                    )
                    if (!mismatch &&
                        pendingCommitRow != null &&
                        pendingCommitRow.id != commitEventId &&
                        pendingCommitRow.rejectedObligationBytes == null
                    ) {
                        val pendingBytes = pending.encodeTls()
                        database.marmotCommitResultDao().upsert(
                            pendingCommitRow.copy(
                                rejectedObligationBytes = pendingBytes,
                                updatedAt = Clock.System.now(),
                            )
                        )
                    }
                    gate.resolve(pending.obligationId, PublishOutcome.FAILED)
                    // Drop any follow-up bound specifically to the superseded replacement commit.
                    cancelFollowUp(pending.obligationId)
                }

                groupManager.installState(obligation.groupId, obligation.pendingState)
                markConfirmedTargetRowLocked(
                    obligation = obligation,
                    commitEventId = commitEventId,
                    confirmedAt = Clock.System.now(),
                )
            }
            inbound.recordLocalCommit(
                groupId = obligation.groupId,
                framedCommitBytes = obligation.outboundBytes,
                sourceEpoch = obligation.priorState.groupContext.epoch,
                preState = obligation.priorState,
            )
            logger.i(
                "Recovered rejected commit ${obligation.obligationId.take(8)}… from exact relay echo; " +
                    "${obligation.groupId.take(8)}… advanced to epoch ${obligation.pendingState.groupContext.epoch}"
            )
            CommitApplyOutcome.APPLIED to obligation
        } }
        database.flushPendingWalScrubIfNeeded()

        if (sanitizedObligation != null && (outcome == CommitApplyOutcome.APPLIED || outcome == CommitApplyOutcome.ALREADY_APPLIED)) {
            applyConfirmedCommitSideEffects(sanitizedObligation, allowFollowUp = true)
            rearmRoomSyncIfPendingSiblingAdd(sanitizedObligation.obligationId)
            rearmLeafCapabilityRefreshIfNeeded()
        }
        return outcome
    }

    /**
     * [apply], an own commit described by [obligation] being applied, with whoever it removes
     * withdrawn from peer signalling first and the room's members read back from the group after
     * (docs/p2p-media-webtorrent.md, D4). Outside the state-transition lock, which no signal takes.
     */
    private suspend fun <T> fencingCommit(obligation: MarmotPublishObligation?, apply: suspend () -> T): T {
        if (obligation == null) return apply()
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(obligation.groupId) ?: return apply()
        val leaving = GovernanceGate.commitMembershipDeltaOrNull(obligation.priorState, obligation.outboundBytes)
            ?: MarmotInboundManager.memberKeysOf(MlsGroup.restore(obligation.priorState), chatRoomId).also {
                check(it.isNotEmpty()) {
                    "Refusing to apply commit ${obligation.obligationId.take(8)}… with empty priorState roster for room ${chatRoomId.take(8)}…"
                }
            }
        return mobi.giza.compose.nostr.media.MembershipFence.shared.changing(
            chatRoomId = chatRoomId,
            leaving = leaving,
            settled = { groupFor(obligation.groupId)?.let { MarmotInboundManager.memberKeysOf(it, chatRoomId) } },
            apply = apply,
        )
    }

    private suspend fun applyConfirmedCommitSideEffects(
        obligation: MarmotPublishObligation,
        allowFollowUp: Boolean,
    ) = withSideEffectsLock {
        // The room follows the state it just gained -- a member removed, a group
        // disbanded -- without a caption for what this device asked for itself,
        // which was written when it asked. A disband that has a step left takes it.
        // Note: rejectedObligationBytes is scrubbed by DatabaseNostrRepository strictly AFTER
        // all post-commit follow-through (including Welcome delivery) succeeds so crashes are
        // resumable (M9). Likewise, any follow-up bound to obligation.obligationId is removed
        // ONLY AFTER room lookup, membership reconciliation, continueDisband, and step() itself
        // succeed so a transient failure never drops the required second step.
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(obligation.groupId)
        val localChatRoom = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return@withSideEffectsLock
        val group = groupManager.getGroup(obligation.groupId) ?: return@withSideEffectsLock
        val priorIncarnations = runCatching {
            PromotionManager.allMemberIncarnations(MlsGroup.restore(obligation.priorState))
        }.getOrNull()
        val validCommit = GovernanceGate.isValidFramedCommit(
            priorState = obligation.priorState,
            framedCommitBytes = obligation.outboundBytes,
            pendingState = obligation.pendingState,
        )
        val commitMembershipDelta = if (validCommit) {
            GovernanceGate.commitMembershipDelta(
                priorState = obligation.priorState,
                framedCommitBytes = obligation.outboundBytes,
            )
        } else {
            emptySet()
        }
        val accountInternalDeviceChange = if (validCommit) {
            GovernanceGate.isAccountInternalDeviceCommit(
                priorState = obligation.priorState,
                framedCommitBytes = obligation.outboundBytes,
                pendingState = obligation.pendingState,
            )
        } else {
            false
        }
        MarmotInboundManager.processGroupMembershipChanges(
            database, localChatRoom, group, announceAdditions = false,
            priorAdmins = MarmotGroupPolicy.adminIdentitiesIn(obligation.priorState.groupContext.extensions),
            priorIncarnations = priorIncarnations,
            commitMembershipDelta = commitMembershipDelta,
            accountInternalDeviceChange = accountInternalDeviceChange,
            // This device's own commit, dated now.
            commitCreatedAt = null,
        )
        check(active) { "The profile's Marmot engine has been retired" }
        database.marmotOutboundDao().continueDisband(localChatRoom)
        if (allowFollowUp) {
            val step = peekFollowUpForObligation(obligation.obligationId)
            if (step != null) {
                check(active) { "The profile's Marmot engine has been retired" }
                try {
                    step()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    logger.w("The step after ${obligation.groupId.take(8)}…'s commit failed; retaining follow-up for retry: ${t.message}")
                    throw t
                }
                withContext(NonCancellable) {
                    completeFollowUpForObligation(obligation.obligationId, step)
                }
            }
        }
    }

    /**
     * Every relay in scope refused [obligationId]: discard its pending state.
     *
     * The live group never advanced, so there is nothing to undo; the gate drops
     * the clone, the lifecycle returns to `STABLE`, and the next commit may be
     * prepared. Nothing is told to convergence -- a commit no relay carries is
     * not a branch any member will ever see. Returns whether there was an
     * obligation to discard.
     */
    suspend fun discardRejected(
        obligationId: HexKey,
        commitEventId: HexKey? = null,
    ): Boolean {
        ensureRestored()
        return withStateTransitionLockContext { inOuterTx ->
            reconcilePendingGateWithStoreLocked(inOuterTx)
            val obligation = gate.allPending().firstOrNull { it.obligationId == obligationId } ?: return@withStateTransitionLockContext false
            if (commitEventId != null) {
                val exporterSecret = runCatching {
                    MlsGroup.restore(obligation.priorState, MarmotGroupPolicy).exporterSecret()
                }.getOrNull()
                val (_, explicitMismatch) = resolveAuthoritativeCommitRowLocked(
                    obligation = obligation,
                    commitEventId = commitEventId,
                    exporterSecret = exporterSecret,
                )
                if (explicitMismatch) {
                    logger.w(
                        "Refusing discardRejected for non-authoritative event ${commitEventId.take(8)}… " +
                            "sharing obligation ${obligationId.take(8)}…",
                    )
                    return@withStateTransitionLockContext false
                }
            }
            gate.resolve(obligationId, PublishOutcome.FAILED)
            cancelFollowUp(obligationId)
            logger.w("Commit ${obligationId.take(8)}… discarded; ${obligation.groupId.take(8)}… stays at epoch ${obligation.priorState.groupContext.epoch}")
            true
        }
    }

    /** Evicts any in-memory group whose store materialization failed closed, preserving prior valid persisted state. */
    suspend fun evictRejectedMaterializations(): Set<String> {
        if (!active) return emptySet()
        val routedStore = store as? RoutedMlsGroupStateStore ?: return emptySet()
        val initialRejected = routedStore.snapshotRejectedMaterializations()
        if (initialRejected.isEmpty()) return emptySet()
        beforeEvictRejectedForTest?.let { hook ->
            for (routingId in initialRejected.keys) {
                hook(routingId)
            }
        }
        return withStateTransitionLock {
            val rejected = routedStore.snapshotRejectedMaterializations()
            if (rejected.isEmpty()) return@withStateTransitionLock emptySet()
            val evicted = linkedSetOf<String>()
            val ownDeviceGroupId = manager?.deviceGroups?.deviceGroupNostrId()?.lowercase()
            for ((routingId, snapshotRejection) in rejected) {
                val rejectionToEvict = routedStore.withStateMutationLock {
                    val rejection = routedStore.currentRejectedMaterialization(routingId)
                    if (rejection == null || rejection.generation != snapshotRejection.generation) {
                        return@withStateMutationLock null
                    }
                    if (!rejection.forceEvict && ownDeviceGroupId != null && routingId.equals(ownDeviceGroupId, ignoreCase = true)) {
                        routedStore.clearRejectedMaterialization(routingId, expectedGeneration = rejection.generation)
                        return@withStateMutationLock null
                    }
                    if (!rejection.forceEvict) {
                        val shouldSkip = try {
                            routedStore.hasValidStoredDeviceGroupState(routingId) ||
                                routedStore.activeOwnRoomExists(routingId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w("Failed to verify materialization status for $routingId: ${t.message}", t)
                            return@withStateMutationLock null
                        }
                        if (shouldSkip) {
                            routedStore.clearRejectedMaterialization(routingId, expectedGeneration = rejection.generation)
                            return@withStateMutationLock null
                        }
                    }
                    rejection.preWelcomeSnapshot?.let { snap ->
                        val reverted = try {
                            database.withMonotonicStateAdvance {
                                val prior = snap.priorRow
                                if (prior != null) {
                                    if (prior.userPublicKey.equals(routedStore.ownerPublicKey, ignoreCase = true)) {
                                        database.chatRoomDao().upsert(prior)
                                        if (prior.mlsGroupState == null) {
                                            database.marmotSenderRatchetDao().deleteForChatRoomId(snap.roomId)
                                            database.marmotRetainedEpochSecretDao().deleteForChatRoomId(snap.roomId)
                                        }
                                    }
                                } else {
                                    val current = database.chatRoomDao().getChatRoomByIdIncludingDeleted(snap.roomId)
                                    if (current != null && current.userPublicKey.equals(routedStore.ownerPublicKey, ignoreCase = true)) {
                                        val revertAt = Clock.System.now()
                                        database.chatRoomDao().upsert(
                                            current.copy(
                                                mlsGroupState = null,
                                                deletedAt = revertAt,
                                                updatedAt = revertAt,
                                            ),
                                        )
                                        database.marmotSenderRatchetDao().deleteForChatRoomId(snap.roomId)
                                        database.marmotRetainedEpochSecretDao().deleteForChatRoomId(snap.roomId)
                                    }
                                }
                            }
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w("Failed to revert half-materialized room ${snap.roomId.take(8)}…: ${t.message}", t)
                            false
                        }
                        if (!reverted) return@withStateMutationLock null
                    }
                    rejection
                } ?: continue

                val evictionCtx = RoutedMlsGroupStateStore.RejectedEvictionContext(
                    routingId = routingId,
                    expectedGeneration = rejectionToEvict.generation,
                    allowReAdopt = !rejectionToEvict.forceEvict,
                )
                try {
                    withContext(evictionCtx) {
                        groupManager.removeGroupState(routingId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Failed to evict unmaterialized group $routingId: ${t.message}", t)
                    continue
                }
                if (evictionCtx.staleEviction) {
                    try {
                        groupFor(routingId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Failed to re-adopt group $routingId after stale eviction: ${t.message}", t)
                    }
                    continue
                }
                evicted += routingId
                if (evictionCtx.foundPersistedRoom) {
                    try {
                        groupFor(routingId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Failed to re-adopt rematerialized room $routingId: ${t.message}", t)
                    }
                }
            }
            evicted
        }
    }

    internal suspend fun ingestWelcomeWithMaterializationRecovery(welcome: WelcomeEvent): MarmotIngestResult {
        ensureRestored()
        return withStateTransitionLock {
            requireNotBlockedByDeferredConvergenceResetLocked(
                groupId = null,
                allowUnrelatedOpenPass = false,
                inOuterTx = false,
            )
            val activeManager = checkNotNull(manager) { "MarmotManager is required to ingest a Welcome" }
            evictRejectedMaterializations()
            try {
                withContext(
                    SiblingRoomMaterializer.JoinTimestampContext(Instant.fromEpochSeconds(welcome.createdAt)) +
                        RoutedMlsGroupStateStore.WelcomeMaterializationContext(),
                ) {
                    activeManager.ingestWelcome(welcome)
                }
            } finally {
                withContext(NonCancellable) {
                    evictRejectedMaterializations()
                }
            }
        }
    }

    /**
     * Wait for [routingId]'s convergence pass, if one is open, to settle.
     *
     * Outbound work against a state that may lose is work no peer can read once
     * the other branch wins -- a message keyed under the losing epoch, or worse,
     * a commit that makes a three-way fork -- so a message or a commit waits for
     * the pass first: `convergenceStatus(...).allowsOutboundWork` is the
     * library's word for it. A pass settles at the quiescence window, so the wait
     * is a second or two, and it ticks the processor itself rather than relying
     * on [settleLater] having been armed. Past [MAX_SETTLE_WAIT_TICKS] it gives
     * up with [MarmotConvergencePendingException]; the caller's row stays queued
     * and is tried again. The bound is short because most callers hold a Room
     * transaction while they wait.
     */
    internal suspend fun handleRewoundDeviceGroupIfNew(
        groupId: HexKey,
        resolution: ConvergenceResolution,
        now: Long? = null,
    ): Boolean {
        if (!resolution.rewound) return false
        val deviceGroups = manager?.deviceGroups ?: return false
        if (!deviceGroups.isOwnDeviceGroup(groupId)) return false
        val normalizedGroupId = groupId.lowercase()
        val claimed = handledRewoundResolutionsLock.withLock {
            val history = handledRewoundResolutions.getOrPut(normalizedGroupId) { ArrayDeque() }
            if (history.any { it === resolution }) {
                false
            } else {
                if (history.size >= MAX_TRACKED_REWOUND_RESOLUTIONS) {
                    history.removeFirst()
                }
                history.addLast(resolution)
                true
            }
        }
        if (!claimed) return false
        try {
            if (now != null) {
                deviceGroups.onDeviceGroupRewound(groupId, now)
            } else {
                deviceGroups.onDeviceGroupRewound(groupId)
            }
            return true
        } catch (t: Throwable) {
            handledRewoundResolutionsLock.withLock {
                handledRewoundResolutions[normalizedGroupId]?.removeAll { it === resolution }
            }
            throw t
        }
    }

    private suspend fun resolveDisbandRequestLocked(groupId: HexKey): DisbandRecoveryOutcome {
        val currentManager = manager ?: return DisbandRecoveryOutcome.NOT_REQUESTED
        if (gate.outboundGate(groupId) != LocalOutboundGate.DISBANDING) {
            disbandAttemptedEpochByGroup.remove(groupId)
            return DisbandRecoveryOutcome.NOT_REQUESTED
        }
        if (groupId.lowercase() in pendingConvergenceResetGroups) {
            return DisbandRecoveryOutcome.WAITING
        }
        val group = groupManager.getGroup(groupId)
        if (group?.currentGroupState()?.isDisbanded == true) {
            disbandAttemptedEpochByGroup.remove(groupId)
            val outcome = currentManager.resolveDisbandRequest(groupId)
            logger.d("Disband request for ${groupId.take(8)}… settled as $outcome")
            return DisbandRecoveryOutcome.DISBANDED
        }
        val view = currentManager.groupView(groupId)
        if (view == null || currentManager.signer.pubKey !in view.adminPubkeys) {
            disbandAttemptedEpochByGroup.remove(groupId)
            val outcome = currentManager.resolveDisbandRequest(groupId)
            logger.d("Disband request for ${groupId.take(8)}… settled as $outcome")
            return DisbandRecoveryOutcome.IMPOSSIBLE
        }
        if (!gate.canPrepareLocalCommit(groupId, LocalOutboundGate.DISBANDING) ||
            inbound.openConvergencePasses().containsKey(groupId)
        ) {
            return DisbandRecoveryOutcome.WAITING
        }
        val epoch = group?.epoch ?: return DisbandRecoveryOutcome.WAITING
        if (disbandAttemptedEpochByGroup[groupId] == epoch) {
            return DisbandRecoveryOutcome.WAITING
        }
        return try {
            beforeDisbandRegenerationForTest?.invoke(groupId)
            currentManager.disbandGroup(groupId)
            if (inbound.openConvergencePasses().isNotEmpty()) {
                settleLater()
            }
            if (!inbound.openConvergencePasses().containsKey(groupId) &&
                groupManager.getGroup(groupId)?.currentGroupState()?.isDisbanded == true
            ) {
                disbandAttemptedEpochByGroup.remove(groupId)
                val outcome = currentManager.resolveDisbandRequest(groupId)
                logger.d("Disband request for ${groupId.take(8)}… settled as $outcome")
                DisbandRecoveryOutcome.DISBANDED
            } else {
                disbandAttemptedEpochByGroup[groupId] = epoch
                DisbandRecoveryOutcome.REGENERATED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed regenerating disband commit for ${groupId.take(8)}… at epoch $epoch: ${t.message}", t)
            DisbandRecoveryOutcome.FAILED_RETRYABLE
        }
    }

    private suspend fun recoverPendingDisbandRequestsLocked(): Boolean {
        var needsRetry = false
        val disbandingGroupIds = gate.outboundGates.value
            .filterValues { it == LocalOutboundGate.DISBANDING }
            .keys
            .toList()
        for (groupId in disbandingGroupIds) {
            val outcome = resolveDisbandRequestLocked(groupId)
            if (outcome == DisbandRecoveryOutcome.FAILED_RETRYABLE) {
                needsRetry = true
            }
        }
        return needsRetry
    }

    private fun scheduleDisbandRecoveryRetry() {
        lifecycleLock.withLock {
            if (!active || !scope.isActive) return@withLock
            if (disbandRecoveryRetryJob?.isActive == true) {
                disbandRecoveryRetryRearm = true
                return@withLock
            }
            launchDisbandRecoveryRetryLocked()
        }
    }

    private fun launchDisbandRecoveryRetryLocked() {
        disbandRecoveryRetryRearm = false
        val job = scope.launch {
            var backoffMs = disbandRecoveryRetryInitialMsForTest.coerceAtLeast(1L)
            var attempts = 0
            try {
                while (active && attempts < MAX_DISBAND_RECOVERY_RETRIES) {
                    delay(backoffMs)
                    if (!active) return@launch
                    attempts += 1
                    val needsRetry = try {
                        withStateTransitionLock { recoverPendingDisbandRequestsLocked() }
                    } catch (e: CancellationException) {
                        if (!coroutineContext.isActive || !active) throw e
                        logger.w("Disband recovery retry hit dependency cancellation; retrying: ${e.message}", e)
                        true
                    } catch (e: DatabaseStateRollbackException) {
                        logger.e("Disband recovery retry aborted on rollback detection", e)
                        return@launch
                    } catch (t: Throwable) {
                        logger.w("Disband recovery retry failed: ${t.message}", t)
                        true
                    }
                    if (!needsRetry) {
                        val shouldExit = lifecycleLock.withLock {
                            if (disbandRecoveryRetryRearm && active) {
                                disbandRecoveryRetryRearm = false
                                false
                            } else {
                                disbandRecoveryRetryJob = null
                                true
                            }
                        }
                        if (shouldExit) return@launch
                        backoffMs = disbandRecoveryRetryInitialMsForTest.coerceAtLeast(1L)
                    } else {
                        backoffMs = (backoffMs * 2).coerceAtMost(MAX_DISBAND_RECOVERY_RETRY_DELAY_MS)
                    }
                }
                if (attempts >= MAX_DISBAND_RECOVERY_RETRIES) {
                    logger.w("Disband recovery retry reached max attempts ($MAX_DISBAND_RECOVERY_RETRIES)")
                }
            } finally {
                lifecycleLock.withLock {
                    if (disbandRecoveryRetryJob === coroutineContext[Job]) {
                        disbandRecoveryRetryJob = null
                        if (!active || !scope.isActive) {
                            disbandRecoveryRetryRearm = false
                        } else if (disbandRecoveryRetryRearm) {
                            launchDisbandRecoveryRetryLocked()
                        }
                    }
                }
            }
        }
        disbandRecoveryRetryJob = job
    }

    private suspend fun applySettledResolutionFollowThroughLocked(
        resolution: ConvergenceResolution,
        rewoundClock: Long? = null,
    ) {
        insideSettledResolutionFollowThroughForTest?.invoke(resolution.groupId)
        logger.i(
            "Convergence for ${resolution.groupId.take(8)}…: ${resolution.status}, epoch ${resolution.canonicalEpoch}" +
                if (resolution.rewound) " -- REWOUND, the state that was canonical lost" else "",
        )
        val currentManager = manager ?: return
        try {
            currentManager.syncGroupSystemRows(resolution.groupId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Could not derive settled state for ${resolution.groupId.take(8)}…: ${t.message}", t)
        }
        try {
            handleRewoundDeviceGroupIfNew(resolution.groupId, resolution, rewoundClock)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed handling rewound device group ${resolution.groupId.take(8)}…: ${t.message}", t)
        }
        try {
            val outcome = resolveDisbandRequestLocked(resolution.groupId)
            if (outcome == DisbandRecoveryOutcome.FAILED_RETRYABLE) {
                scheduleDisbandRecoveryRetry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed resolving disband request for ${resolution.groupId.take(8)}…: ${t.message}", t)
        }
    }

    internal suspend fun handleSettledResolutions(
        resolutions: List<ConvergenceResolution>,
        rewoundClock: Long? = null,
    ) {
        for (resolution in resolutions) {
            applySettledResolutionFollowThroughLocked(resolution, rewoundClock = rewoundClock)
        }
    }

    private suspend fun settleDueConvergenceLocked(): List<ConvergenceResolution> {
        beforeSettleDueConvergenceForTest?.invoke()
        val liveResolutions = inbound.settleDueConvergence()
            .filter { it.groupId.lowercase() !in pendingConvergenceResetGroups }
        handleSettledResolutions(liveResolutions)
        flushDeferredConvergenceResetIfSafeLocked(inOuterTx = false)
        return liveResolutions
    }

    internal suspend fun resolveConvergenceNow(routingId: HexKey): ConvergenceResolution? {
        ensureRestored()
        return withStateTransitionAndSettlement { onSettled ->
            if (pendingConvergenceResetGroups.isNotEmpty()) {
                val inOuterTx = database.useWriterConnection { it.inTransaction() }
                requireNotBlockedByDeferredConvergenceResetLocked(
                    groupId = routingId,
                    allowUnrelatedOpenPass = true,
                    inOuterTx = inOuterTx,
                )
            }
            groupFor(routingId)
            beforeSettleDueConvergenceForTest?.invoke()
            inbound.resolveConvergence(routingId)?.also { current ->
                onSettled(listOf(current))
            }
        }
    }

    private suspend fun reconcileGroupFromDurableStoreLocked(groupId: HexKey) {
        val durableBytes = store.load(groupId) ?: return
        val durableState = MlsGroupState.decodeTls(durableBytes)
        val durableContext = durableState.groupContext.toTlsBytes()
        val liveContext = groupManager.readGroup(groupId) {
            it.saveState().groupContext.toTlsBytes()
        }
        if (liveContext != null && liveContext.contentEquals(durableContext)) return
        val restored = MlsGroup.restore(durableState, MarmotGroupPolicy)
        applySenderRatchetRecord(groupId, restored)
        if (groupManager.getGroup(groupId) != null) {
            groupManager.installState(groupId, restored.saveState())
        } else {
            groupManager.adoptGroup(groupId, restored)
        }
    }

    private fun schedulePostTxSettlementBarrier(batch: PendingSettledBatch) {
        if (batch.resolutions.isEmpty() || !active) return
        val token = batch.commitProbeToken ?: return
        val launched = launchEngineTask {
            try {
                try {
                    stateTransitionMutex.withLock {
                        check(active) { "The profile's Marmot engine has been retired" }
                        withContext(ActiveStateTransitionContext(this@MarmotEngine)) {
                            val committed = database.useWriterConnection { transactor ->
                                check(!transactor.inTransaction()) {
                                    "Post-tx settlement barrier unexpectedly entered an active transaction"
                                }
                                consumeTxCommitProbe(transactor, token)
                            }
                            if (!committed) {
                                reconcilePendingGateWithStoreLocked(inOuterTx = false)
                                val rolledBackGroups = batch.resolutions.map { it.groupId }.distinct()
                                rolledBackGroups.forEach { groupId ->
                                    reconcileGroupFromDurableStoreLocked(groupId)
                                    pendingConvergenceResetGroups.add(groupId.lowercase())
                                }
                                flushDeferredConvergenceResetIfSafeLocked(inOuterTx = false)
                            } else if (active) {
                                withContext(NonCancellable) {
                                    if (active) {
                                        val liveResolutions = batch.resolutions.filter {
                                            it.groupId.lowercase() !in pendingConvergenceResetGroups
                                        }
                                        if (liveResolutions.isNotEmpty()) {
                                            handleSettledResolutions(liveResolutions, rewoundClock = batch.rewoundClock)
                                        }
                                        flushDeferredConvergenceResetIfSafeLocked(inOuterTx = false)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        if (active && scope.isActive && inbound.openConvergencePasses().isNotEmpty()) {
                            settleLater()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.e("Post-tx settlement barrier failed: ${t.message}", t)
                throw t
            }
        }
        if (launched != null) {
            postTxLock.withLock {
                if (!launched.isCompleted) {
                    activePostTxBarriers += launched
                }
            }
            launched.invokeOnCompletion {
                postTxLock.withLock { activePostTxBarriers.remove(launched) }
            }
        }
    }

    suspend fun awaitSettled(routingId: HexKey) {
        suspend fun checkReady(): Boolean = withStateTransitionLock {
            if (pendingConvergenceResetGroups.isNotEmpty()) {
                val inOuterTx = database.useWriterConnection { it.inTransaction() }
                if (!flushDeferredConvergenceResetIfSafeLocked(inOuterTx = inOuterTx)) {
                    return@withStateTransitionLock false
                }
            }
            inbound.convergenceStatus(routingId).allowsOutboundWork
        }
        repeat(MAX_SETTLE_WAIT_TICKS) {
            if (checkReady()) return
            delay(SETTLE_TICK_MS)
            runCatching {
                withStateTransitionAndSettlement { onSettled ->
                    beforeSettleDueConvergenceForTest?.invoke()
                    val resolutions = inbound.settleDueConvergence()
                        .filter { it.groupId.lowercase() !in pendingConvergenceResetGroups }
                    if (resolutions.isNotEmpty()) {
                        onSettled(resolutions)
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                if (it is DatabaseStateRollbackException) throw it
                logger.e("Convergence tick failed", it)
            }
        }
        if (!checkReady()) {
            throw MarmotConvergencePendingException(
                "The room is still settling two members' conflicting changes; try again in a moment"
            )
        }
    }

    /**
     * Tick convergence, and keep ticking while any pass is open.
     *
     * Inbound traffic is only an opportunistic tick: a group that goes quiet
     * mid-pass has nothing else to drive it to its cutoff, so this loop runs at the
     * quiescence window under [withStateTransitionLock] until the processor reports no open pass.
     */
    fun settleLater(): Job = lifecycleLock.withLock {
        if (!active || !scope.isActive) return@withLock Job().apply { complete() }
        val existing = convergenceSettlerJob
        if (existing?.isActive == true) {
            convergenceSettlerRearm = true
            return@withLock existing
        }
        launchConvergenceSettlerLocked()
    }

    private fun launchConvergenceSettlerLocked(): Job {
        convergenceSettlerRearm = false
        val job = scope.launch {
            var abortedOnRollback = false
            try {
                while (active) {
                    lifecycleLock.withLock {
                        convergenceSettlerRearm = false
                    }
                    delay(convergenceSettleTickMsForTest.coerceAtLeast(1L))
                    if (!active) return@launch
                    try {
                        withStateTransitionLock { settleDueConvergenceLocked() }
                    } catch (e: CancellationException) {
                        if (!coroutineContext.isActive || !active) {
                            throw e
                        }
                        logger.w("Convergence tick hit dependency cancellation; retrying: ${e.message}", e)
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        abortedOnRollback = true
                        logger.e("Convergence settler aborted on rollback detection", e)
                        return@launch
                    } catch (t: Throwable) {
                        logger.e("Convergence tick failed", t)
                    }
                    if (inbound.openConvergencePasses().isEmpty()) {
                        val shouldExit = lifecycleLock.withLock {
                            if (convergenceSettlerRearm && active) {
                                convergenceSettlerRearm = false
                                false
                            } else {
                                convergenceSettlerJob = null
                                true
                            }
                        }
                        if (shouldExit) return@launch
                    }
                }
            } finally {
                val hasOpenPasses = if (!abortedOnRollback && active && scope.isActive) {
                    withContext(NonCancellable) { inbound.openConvergencePasses().isNotEmpty() }
                } else {
                    false
                }
                lifecycleLock.withLock {
                    if (convergenceSettlerJob === coroutineContext[Job]) {
                        convergenceSettlerJob = null
                        if (!abortedOnRollback && active && scope.isActive &&
                            (convergenceSettlerRearm || hasOpenPasses)
                        ) {
                            launchConvergenceSettlerLocked()
                        } else {
                            convergenceSettlerRearm = false
                        }
                    }
                }
            }
        }
        convergenceSettlerJob = job
        return job
    }

    internal fun schedulePendingDeviceGroupContinuationDrain() {
        lifecycleLock.withLock {
            if (!active || !scope.isActive) return@withLock
            if (pendingDeviceGroupContinuationJob?.isActive == true) {
                pendingDeviceGroupContinuationRearm = true
                return@withLock
            }
            val router = deviceGroupRouter ?: return@withLock
            launchPendingDeviceGroupContinuationDrainLocked(router)
        }
    }

    private fun launchPendingDeviceGroupContinuationDrainLocked(router: DeviceGroupRouter) {
        pendingDeviceGroupContinuationRearm = false
        pendingDeviceGroupContinuationJob = scope.launch {
            var abortedOnRollback = false
            try {
                while (active) {
                    delay(deviceGroupContinuationRetryMsForTest.coerceAtLeast(1L))
                    lifecycleLock.withLock {
                        pendingDeviceGroupContinuationRearm = false
                    }
                    val remaining = try {
                        router.drainPendingContinuations()
                    } catch (e: CancellationException) {
                        if (!coroutineContext.isActive || !active) {
                            throw e
                        }
                        logger.w("Device-group continuation drain hit dependency cancellation; retrying: ${e.message}", e)
                        true
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        abortedOnRollback = true
                        logger.e("Device-group continuation drain aborted on rollback detection", e)
                        return@launch
                    } catch (t: Throwable) {
                        logger.w("Device-group continuation drain failed; retrying: ${t.message}", t)
                        true
                    }
                    if (!remaining) {
                        beforeDrainExitCheckForTest?.invoke()
                        val shouldExit = lifecycleLock.withLock {
                            if (pendingDeviceGroupContinuationRearm && active) {
                                pendingDeviceGroupContinuationRearm = false
                                false
                            } else {
                                pendingDeviceGroupContinuationJob = null
                                true
                            }
                        }
                        if (shouldExit) return@launch
                    }
                }
            } finally {
                lifecycleLock.withLock {
                    if (pendingDeviceGroupContinuationJob === coroutineContext[Job]) {
                        pendingDeviceGroupContinuationJob = null
                        if (abortedOnRollback || !active || !scope.isActive) {
                            pendingDeviceGroupContinuationRearm = false
                        } else if (pendingDeviceGroupContinuationRearm) {
                            deviceGroupRouter?.let { launchPendingDeviceGroupContinuationDrainLocked(it) }
                        }
                    }
                }
            }
        }
    }

    companion object {
        internal const val PENDING_WAL_SCRUB_OWNER = "__giza_wal_scrub__"
        internal const val PENDING_WAL_SCRUB_NAME = "pending_isolated_leave_wal_scrub"

        /** The convergence policy's quiescence window: a pass may settle after one quiet second. */
        const val SETTLE_TICK_MS = 1_000L

        /** Initial backoff delay for engine-owned history recovery retries. */
        const val HISTORY_RECOVERY_BASE_DELAY_MS = 2_000L

        /** Maximum backoff delay for engine-owned history recovery retries. */
        const val HISTORY_RECOVERY_MAX_DELAY_MS = 60_000L

        /** Initial delay for engine-owned multi-device room sync retries. */
        internal const val DEVICE_GROUP_ROOM_SYNC_BASE_DELAY_MS = 2_000L

        /** Maximum backoff delay for engine-owned multi-device room sync retries. */
        internal const val DEVICE_GROUP_ROOM_SYNC_MAX_DELAY_MS = 60_000L

        internal const val LEAF_CAPABILITY_REFRESH_BASE_DELAY_MS = 3_000L
        internal const val LEAF_CAPABILITY_REFRESH_MAX_DELAY_MS = 60_000L
        internal const val MAX_LEAF_REFRESHES_PER_PASS = 2
        internal const val MAX_LEAF_CAPABILITY_REFRESH_IDLE_PASSES = 6

        private const val DEVICE_GROUP_CONTINUATION_RETRY_MS = 15_000L

        private const val DISBAND_RECOVERY_RETRY_INITIAL_MS = 2_000L
        private const val MAX_DISBAND_RECOVERY_RETRY_DELAY_MS = 30_000L
        private const val MAX_DISBAND_RECOVERY_RETRIES = 5

        /** How many ticks [awaitSettled] gives a pass before handing the wait back to the queue. */
        const val MAX_SETTLE_WAIT_TICKS = 3

        private const val MAX_TRACKED_REWOUND_RESOLUTIONS = 16

        /**
         * [result] as filed under [chatRoomId]. The processor names a group by its
         * routing address; every row the app writes is keyed by the room, so the
         * result is re-addressed once, here, rather than at each consumer.
         */
        fun GroupEventResult.inRoom(chatRoomId: HexKey): GroupEventResult = when (this) {
            is GroupEventResult.ApplicationMessage -> copy(groupId = chatRoomId)
            is GroupEventResult.CommitProcessed -> copy(groupId = chatRoomId)
            is GroupEventResult.CommitPending -> copy(groupId = chatRoomId)
            is GroupEventResult.Duplicate -> copy(groupId = chatRoomId)
            is GroupEventResult.UndecryptableOuterLayer -> copy(groupId = chatRoomId)
            is GroupEventResult.ProposalStaged -> copy(groupId = chatRoomId)
            is GroupEventResult.AppMessageOnCandidateBranch -> copy(groupId = chatRoomId)
            is GroupEventResult.RefusedByLifecycle -> copy(groupId = chatRoomId)
            is GroupEventResult.Error -> copy(groupId = chatRoomId)
        }
    }
}
