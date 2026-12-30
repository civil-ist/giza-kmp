package mobi.giza.compose.managers

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.features.accountSync.HistoryDelivery
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutbox
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutboxStore
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrustStore
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWorkStore
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupConfig
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageStore
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageBundleStore
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.crypto.EncryptedMarmotDeviceGroupBlobDao
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.extensions.toHex

/** Thrown when bounded durable history queues reach capacity so callers apply backpressure instead of evicting. */
class PendingHistoryCapacityException(message: String) : IllegalStateException(message)

data class PendingLinkWelcome(
    val eventId: String,
    val nostrGroupId: String,
    val minEpoch: Long,
    val relays: List<String>,
    val expiresAt: Long,
    val eventJson: String,
)

data class PendingInboundLinkWelcome(
    val eventId: String,
    val keyPackageRef: String,
    val expiresAt: Long,
    val eventJson: String,
)

data class PendingHistoryDelivery(
    val eventId: String,
    val chatNostrGroupId: String,
    val relays: List<String>,
    val expiresAt: Long,
    val eventJson: String,
)

data class PendingHistoryCapacity(
    val count: Int,
    val totalBytes: Long,
)

data class HistoryGroupMeta(
    val epochs: Map<String, Long> = emptyMap(),
    val expiries: Map<String, Long> = emptyMap(),
    val exportTruncated: Boolean = false,
    val metaEvicted: Boolean = false,
) {
    val incomplete: Boolean get() = exportTruncated || metaEvicted
}

data class PendingSiblingWelcome(
    val key: String,
    val groupId: String,
    val senderSlot: HexKey,
    val innerEventJson: String,
    val senderLeafIndex: Int,
    val epoch: Long,
    val createdAt: Long,
)

internal data class PersistedPendingPairingApproval(
    val sessionId: HexKey,
    val keyPackageEventId: HexKey,
    val keyPackageRef: HexKey,
    val deviceGroupId: HexKey,
    val welcomeSenderKey: HexKey,
    val existingDeviceSlot: HexKey,
    val keyPackageBytes: ByteArray,
    val newDeviceSlot: HexKey,
    val approvedLabel: String,
    val expiresAt: Long,
    val pendingWelcomeEventId: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersistedPendingPairingApproval) return false
        return sessionId == other.sessionId &&
            keyPackageEventId == other.keyPackageEventId &&
            keyPackageRef == other.keyPackageRef &&
            deviceGroupId == other.deviceGroupId &&
            welcomeSenderKey == other.welcomeSenderKey &&
            existingDeviceSlot == other.existingDeviceSlot &&
            keyPackageBytes.contentEquals(other.keyPackageBytes) &&
            newDeviceSlot == other.newDeviceSlot &&
            approvedLabel == other.approvedLabel &&
            expiresAt == other.expiresAt &&
            pendingWelcomeEventId == other.pendingWelcomeEventId
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + keyPackageEventId.hashCode()
        result = 31 * result + keyPackageRef.hashCode()
        result = 31 * result + deviceGroupId.hashCode()
        result = 31 * result + welcomeSenderKey.hashCode()
        result = 31 * result + existingDeviceSlot.hashCode()
        result = 31 * result + keyPackageBytes.contentHashCode()
        result = 31 * result + newDeviceSlot.hashCode()
        result = 31 * result + approvedLabel.hashCode()
        result = 31 * result + expiresAt.hashCode()
        result = 31 * result + (pendingWelcomeEventId?.hashCode() ?: 0)
        return result
    }
}

internal class PendingPairingCapacityExceededException(message: String) : IllegalStateException(message)

internal data class PersistedPendingPairingOutbound(
    val sessionId: HexKey,
    val phaseName: String,
    val messageKind: Int,
    val messageContent: String,
    val wrapEventJson: String?,
    val expiresAt: Long,
)

internal data class PendingDeviceGroupAppEvent(
    val key: String,
    val groupId: HexKey,
    val senderSlot: HexKey,
    val innerEventJson: String,
    val senderLeafIndex: Int,
    val epoch: Long,
    val createdAt: Long,
)

internal data class PersistedOutboundAppEvent(
    val logicalKey: String,
    val eventJson: String,
    val ackKind: Int = DeviceGroupStores.OUTBOUND_APP_ACK_NONE,
    val ackSlot: HexKey = "",
    val ackTimestamp: Long = 0L,
)

internal data class PendingSignedStateWork(
    val kind: Int,
    val chatRoomId: HexKey,
    val targetSlot: HexKey,
    val createdAt: Long,
) {
    val key: String
        get() = "$kind:${chatRoomId.lowercase()}:${targetSlot.lowercase()}"
}

internal data class PendingSiblingAdd(
    val obligationId: HexKey,
    val carrierId: HexKey,
    val routingId: HexKey,
    val mlsGroupIdHex: HexKey,
    val slot: HexKey,
    val keyPackageRef: HexKey,
    val keyPackageNotAfter: Long,
    val welcomeBytes: ByteArray,
    val relayUrls: List<String>,
    val createdAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingSiblingAdd) return false
        return obligationId == other.obligationId &&
            carrierId == other.carrierId &&
            routingId == other.routingId &&
            mlsGroupIdHex == other.mlsGroupIdHex &&
            slot == other.slot &&
            keyPackageRef == other.keyPackageRef &&
            keyPackageNotAfter == other.keyPackageNotAfter &&
            welcomeBytes.contentEquals(other.welcomeBytes) &&
            relayUrls == other.relayUrls &&
            createdAt == other.createdAt
    }

    override fun hashCode(): Int {
        var result = obligationId.hashCode()
        result = 31 * result + carrierId.hashCode()
        result = 31 * result + routingId.hashCode()
        result = 31 * result + mlsGroupIdHex.hashCode()
        result = 31 * result + slot.hashCode()
        result = 31 * result + keyPackageRef.hashCode()
        result = 31 * result + keyPackageNotAfter.hashCode()
        result = 31 * result + welcomeBytes.contentHashCode()
        result = 31 * result + relayUrls.hashCode()
        result = 31 * result + createdAt.hashCode()
        return result
    }
}

internal class QuarantinedMisfiledSnapshot(
    val routingId: HexKey,
    val digest: HexKey,
    val epoch: Long,
    val state: ByteArray,
    val senderRatchet: ByteArray?,
    val convergenceWindow: ByteArray?,
    val retainedEpochs: List<ByteArray>,
)

internal class QuarantinedMisfiledRoom(
    val routingId: HexKey,
    val snapshots: List<QuarantinedMisfiledSnapshot>,
) {
    val latest: QuarantinedMisfiledSnapshot
        get() = snapshots.first()

    val state: ByteArray
        get() = latest.state

    val senderRatchet: ByteArray?
        get() = latest.senderRatchet ?: snapshots.firstNotNullOfOrNull { it.senderRatchet }

    val convergenceWindow: ByteArray?
        get() = latest.convergenceWindow ?: snapshots.firstNotNullOfOrNull { it.convergenceWindow }

    val retainedEpochs: List<ByteArray>
        get() = snapshots.flatMap { it.retainedEpochs }
}

/** Encrypted, room-independent stores for one account's hidden device group. */
class DeviceGroupStores(
    private val database: GizaDatabase,
    ownerPublicKey: String,
    private val active: () -> Boolean = { true },
) {
    private val logger = Logger.withTag("DeviceGroupStores")
    private val owner = ownerPublicKey.lowercase()
    val ownerPublicKey: String get() = owner
    private val pendingWelcomeMutex = Mutex()
    private val pendingInboundWelcomeMutex = Mutex()
    private val pendingPairingContinuationsMutex = Mutex()
    private val outboxSaveMutex = Mutex()
    private val pendingSiblingWelcomeMutex = Mutex()
    private val pendingAppEventMutex = Mutex()
    private val pendingSiblingAddsMutex = Mutex()
    private val pendingOutboundAppEventsMutex = Mutex()
    private val pendingSignedStateWorkMutex = Mutex()
    private val inventoryRevisionsMutex = Mutex()
    private val frostCustodyMutex = Mutex()
    private val frostRemoteSigningMutex = Mutex()
    private val ceremonyLeadershipMutex = Mutex()
    private val workWriteMutex = Mutex()
    private val epochLeafSlotsMutex = Mutex()
    private val workStateLock = PlatformLock()
    @kotlin.concurrent.Volatile
    private var pendingFailedWorkSave: DeviceGroupWork? = null
    @kotlin.concurrent.Volatile
    private var pendingFailedWorkPreservesDeferredKpRequests: Boolean = false
    @kotlin.concurrent.Volatile
    private var lastFailedCapKept: List<DeviceGroupWork.KeptDelivery>? = null
    @kotlin.concurrent.Volatile
    private var lastWorkSaveFailure: Throwable? = null
    @kotlin.concurrent.Volatile
    private var workScrubbedUntilRelink: Boolean = false
    @kotlin.concurrent.Volatile
    private var unlinkScrubPhase: UnlinkScrubPhase? = null

    internal enum class UnlinkScrubPhase(val code: Int) {
        SCRUB_PENDING_LOCAL_RESET(1),
        RESET_COMPLETE_AWAITING_RELINK(2),
        ;

        companion object {
            fun fromCode(code: Int): UnlinkScrubPhase = when (code) {
                SCRUB_PENDING_LOCAL_RESET.code -> SCRUB_PENDING_LOCAL_RESET
                RESET_COMPLETE_AWAITING_RELINK.code -> RESET_COMPLETE_AWAITING_RELINK
                else -> throw IllegalArgumentException("Unsupported work scrub fence phase: $code")
            }
        }
    }
    private val consumedOwedInProcess = linkedSetOf<DeviceGroupWork.OwedHistory>()
    private val extraOwedInProcess = linkedSetOf<DeviceGroupWork.OwedHistory>()
    private val pendingEvictedKeptDeliveries = linkedMapOf<String, DeviceGroupWork.KeptDelivery>()
    private val scrubbedPreUnlinkOwed = linkedSetOf<DeviceGroupWork.OwedHistory>()
    private val scrubbedPreUnlinkKeptHashes = linkedSetOf<String>()
    private val scrubbedPreUnlinkAttachmentKeys = linkedSetOf<Pair<String, String>>()
    internal var maxHistoryMetaEntriesForTest: Int = MAX_HISTORY_META_ENTRIES
    internal var resolveOutboxRelaysForGroup: (suspend (String) -> List<String>)? = null
    internal var beforeTrustSaveHookForTest: (() -> Unit)? = null
    internal var beforeHistoryMetaWriteHookForTest: (suspend () -> Unit)? = null
    internal var beforeWorkSaveHookForTest: (() -> Unit)? = null
    internal var beforeCommitKeyPackageIssuanceHookForTest: (() -> Unit)? = null
    internal var beforeInboundWelcomeSaveHookForTest: (() -> Unit)? = null
    internal var beforePendingLinkWelcomeSaveHookForTest: (() -> Unit)? = null
    internal var beforePendingPairingContinuationSaveForTest: (() -> Unit)? = null
    internal var beforeAtomicDeliveryCommitHookForTest: (() -> Unit)? = null
    internal var beforeCompleteRelinkHookForTest: (() -> Unit)? = null
    internal var beforeOutboxSaveHookForTest: (() -> Unit)? = null
    internal var beforePendingSiblingWelcomeSaveForTest: ((PendingSiblingWelcome) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforePendingAppEventSaveForTest: (suspend (PendingDeviceGroupAppEvent) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforePendingSignedStateWorkSaveForTest: (suspend (PendingSignedStateWork) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforePendingOutboundAppEventsSaveForTest: (suspend () -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforeLoadEpochLeafSlotsForTest: (() -> Unit)? = null

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

    private suspend fun <T> withRoomWriterSerialization(block: suspend () -> T): T =
        database.useWriterConnection { transactor ->
            if (transactor.inTransaction()) {
                block()
            } else {
                transactor.immediateTransaction { block() }
            }
        }

    fun clearWorkSaveFailure() {
        lastWorkSaveFailure = null
    }

    fun consumeWorkSaveFailure(): Throwable? = lastWorkSaveFailure.also { lastWorkSaveFailure = null }

    private suspend fun loadBlob(name: String): ByteArray? = database.marmotDeviceGroupBlobDao().get(owner, name)?.bytes

    private suspend fun saveBlob(name: String, bytes: ByteArray) {
        checkActive()
        database.withMonotonicStateAdvance {
            database.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, name, bytes))
        }
    }

    val mls: EngineMlsGroupStateStore = object : EngineMlsGroupStateStore {
        override suspend fun save(nostrGroupId: String, state: ByteArray) {
            save(nostrGroupId, state, advanceRollbackEpoch = true)
        }

        override suspend fun save(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean) {
            checkActive()
            val groupId = nostrGroupId.lowercase()
            if (advanceRollbackEpoch) {
                database.withMonotonicStateAdvance {
                    val dao = database.marmotDeviceGroupStateDao()
                    dao.insertIfAbsent(MarmotDeviceGroupState(owner, groupId))
                    dao.updateState(owner, groupId, state)
                }
            } else {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, groupId))
                dao.updateState(owner, groupId, state)
            }
        }

        override suspend fun load(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId.lowercase())?.state

        override suspend fun delete(nostrGroupId: String) {
            checkActive()
            val groupId = nostrGroupId.lowercase()
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, retainedEpochsBlobName(groupId))
                database.marmotDeviceGroupRetainedEpochDao().deleteIgnoringCase(owner, groupId)
                database.marmotDeviceGroupStateDao().deleteIgnoringCase(owner, groupId)
            }
        }

        override suspend fun listGroups(): List<String> = database.marmotDeviceGroupStateDao().listGroups(owner)

        override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
            checkActive()
            val groupId = nostrGroupId.lowercase()
            val blobName = retainedEpochsBlobName(groupId)
            val encoded = if (retainedSecrets.isEmpty()) null else encodeRetainedEpochs(retainedSecrets)
            database.withMonotonicStateAdvance(
                requireVerifiedScrubBeforeFinalize = true,
                allowDeferredScrubInOuterTx = true,
            ) {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (encoded == null) {
                    blobDao.deleteIgnoringOwnerCase(owner, blobName)
                } else {
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, blobName, encoded))
                }
                database.marmotDeviceGroupRetainedEpochDao().deleteIgnoringCase(owner, groupId)
            }
        }

        override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> {
            val groupId = nostrGroupId.lowercase()
            loadBlob(retainedEpochsBlobName(groupId))?.let { return decodeRetainedEpochs(it) }
            return database.marmotDeviceGroupRetainedEpochDao().get(owner, groupId).map { it.record }
        }

        override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean {
            checkActive()
            if (OwnSenderRatchet.decodeTlsOrNull(state) == null) return false
            val groupId = nostrGroupId.lowercase()
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, groupId))
                dao.updateSenderRatchet(owner, groupId, state)
            }
            return true
        }

        override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId.lowercase())?.senderRatchet

        override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean {
            checkActive()
            if (runCatching { validateConvergenceWindow(window) }.isFailure) return false
            val groupId = nostrGroupId.lowercase()
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, groupId))
                dao.updateConvergenceWindow(owner, groupId, window)
            }
            return true
        }

        override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId.lowercase())?.convergenceWindow
    }

    /**
     * Atomically advances an absent, stale-compatible, or partially-merged `senderRatchet` sidecar
     * to [ratchetBytes] only when the durable `state` row still exists, equals [expectedStateBytes],
     * and its `senderRatchet` column still equals [expectedPreviousSidecarBytes].
     */
    internal suspend fun healSenderRatchetIfStateAndSidecarMatch(
        nostrGroupId: HexKey,
        expectedStateBytes: ByteArray,
        expectedPreviousSidecarBytes: ByteArray?,
        ratchetBytes: ByteArray,
    ): Boolean {
        checkActive()
        if (OwnSenderRatchet.decodeTlsOrNull(ratchetBytes) == null) return false
        val groupId = nostrGroupId.lowercase()
        return database.withMonotonicStateAdvance {
            val dao = database.marmotDeviceGroupStateDao()
            val existing = dao.get(owner, groupId) ?: return@withMonotonicStateAdvance false
            val existingState = existing.state ?: return@withMonotonicStateAdvance false
            if (!existingState.contentEquals(expectedStateBytes)) {
                return@withMonotonicStateAdvance false
            }
            val currentSidecar = existing.senderRatchet
            val previousMatches = if (expectedPreviousSidecarBytes == null) {
                currentSidecar == null
            } else {
                currentSidecar != null && currentSidecar.contentEquals(expectedPreviousSidecarBytes)
            }
            if (!previousMatches) {
                return@withMonotonicStateAdvance false
            }
            dao.updateSenderRatchet(owner, groupId, ratchetBytes)
            true
        }
    }

    val trust = object : DeviceGroupTrustStore {
        override suspend fun load(): DeviceGroupTrust? = loadBlob(TRUST)?.let { DeviceGroupTrust.decode(it) }

        override suspend fun save(trust: DeviceGroupTrust) {
            beforeTrustSaveHookForTest?.invoke()
            saveBlob(TRUST, trust.encode())
        }
    }

    val privateKeyPackages = object : PrivateKeyPackageStore {
        override suspend fun load(): PrivateKeyPackages? = loadBlob(PRIVATE_KEY_PACKAGES)?.let { PrivateKeyPackages.decode(it) }

        override suspend fun save(keyPackages: PrivateKeyPackages) = saveBlob(PRIVATE_KEY_PACKAGES, keyPackages.encode())
    }

    val outbox = object : DeviceGroupOutboxStore {
        override suspend fun load(): DeviceGroupOutbox? = loadBlob(OUTBOX)?.let { DeviceGroupOutbox.decode(it) }

        override suspend fun save(outbox: DeviceGroupOutbox) {
            outboxSaveMutex.withLock {
                checkActive()
                beforeOutboxSaveHookForTest?.invoke()
                val encodedOutbox = outbox.encode()
                val existingRelays = loadOutboxRelays()
                val nextRelays = LinkedHashMap<String, List<String>>()
                val resolvedByGroup = HashMap<String, List<String>>()
                for (entry in outbox.events) {
                    val eventId = entry.signedEvent.id.lowercase()
                    val preserved = existingRelays[eventId].orEmpty()
                    if (preserved.isNotEmpty()) {
                        nextRelays[eventId] = preserved
                    } else {
                        val normalizedGroup = entry.nostrGroupId.lowercase()
                        val resolved = resolvedByGroup.getOrPut(normalizedGroup) {
                            resolveOutboxRelaysForGroup
                                ?.invoke(entry.nostrGroupId)
                                .orEmpty()
                                .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it)?.url }
                                .distinct()
                        }
                        if (resolved.isNotEmpty()) {
                            nextRelays[eventId] = resolved
                        }
                    }
                }
                database.withMonotonicStateAdvance {
                    val blobDao = database.marmotDeviceGroupBlobDao()
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, OUTBOX, encodedOutbox))
                    if (nextRelays.isEmpty()) {
                        blobDao.deleteIgnoringOwnerCase(owner, OUTBOX_RELAYS)
                    } else {
                        blobDao.upsert(MarmotDeviceGroupBlob(owner, OUTBOX_RELAYS, encodeOutboxRelays(nextRelays)))
                    }
                }
            }
        }
    }

    suspend fun loadOutboxRelays(): Map<String, List<String>> =
        loadBlob(OUTBOX_RELAYS)?.let(::decodeOutboxRelays).orEmpty()

    val keyPackageRotation = object : KeyPackageBundleStore {
        override suspend fun save(snapshot: ByteArray) = saveBlob(KEY_PACKAGE_ROTATION, snapshot)

        override suspend fun load(): ByteArray? = loadBlob(KEY_PACKAGE_ROTATION)

        override suspend fun delete() {
            checkActive()
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, KEY_PACKAGE_ROTATION)
            }
        }
    }

    private fun mergeDeferredKeyPackageRequests(
        existing: List<DeviceGroupWork.PendingKeyPackageRequest>,
        incoming: List<DeviceGroupWork.PendingKeyPackageRequest>,
    ): List<DeviceGroupWork.PendingKeyPackageRequest> {
        if (existing.isEmpty()) return incoming
        if (incoming.isEmpty()) return existing
        val merged = LinkedHashMap<Pair<String, String>, DeviceGroupWork.PendingKeyPackageRequest>(
            existing.size + incoming.size,
        )
        for (req in existing) {
            merged[req.requestEventId to req.senderSlot.lowercase()] = req
        }
        for (req in incoming) {
            val key = req.requestEventId to req.senderSlot.lowercase()
            if (key !in merged) {
                merged[key] = req
            }
        }
        return merged.values.toList()
    }

    private suspend fun saveWorkInternal(
        work: DeviceGroupWork,
        preserveDurableDeferredKpRequests: Boolean,
    ) {
        workWriteMutex.withLock {
            var snapshotToRecord = work
            try {
                checkActive()
                beforeWorkSaveHookForTest?.invoke()
                val effectiveWork = if (preserveDurableDeferredKpRequests) {
                    val existingPending = loadBlob(WORK)
                        ?.let { DeviceGroupWork.decode(it) }
                        ?.pendingKeyPackageRequests
                        .orEmpty()
                    val mergedPending = mergeDeferredKeyPackageRequests(existingPending, work.pendingKeyPackageRequests)
                    if (mergedPending != work.pendingKeyPackageRequests) {
                        work.withDeferredOutbox(
                            pendingKeyPackageRequests = mergedPending,
                            rewindBroadcastPending = work.rewindBroadcastPending,
                            broadcastRequestPending = work.broadcastRequestPending,
                        )
                    } else {
                        work
                    }
                } else {
                    work
                }
                snapshotToRecord = effectiveWork
                database.withMonotonicStateAdvance {
                    persistWorkWithOverflowLocked(effectiveWork)
                }
                workStateLock.withLock {
                    pendingEvictedKeptDeliveries.clear()
                }
                pendingFailedWorkSave = null
                pendingFailedWorkPreservesDeferredKpRequests = false
                lastFailedCapKept = null
                lastWorkSaveFailure = null
            } catch (t: Throwable) {
                val previousPending = pendingFailedWorkSave
                if (snapshotToRecord.kept.size >= MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
                    val incomingHashes = snapshotToRecord.kept.mapTo(HashSet()) { it.hash.toHexKey() }
                    workStateLock.withLock {
                        listOfNotNull(
                            previousPending?.kept?.takeIf { it.size >= MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES },
                            lastFailedCapKept,
                        ).forEach { priorKept ->
                            priorKept.forEach { entry ->
                                val hashHex = entry.hash.toHexKey()
                                if (hashHex !in incomingHashes && hashHex !in scrubbedPreUnlinkKeptHashes) {
                                    pendingEvictedKeptDeliveries[hashHex] = entry
                                }
                            }
                        }
                    }
                    lastFailedCapKept = snapshotToRecord.kept
                }
                pendingFailedWorkSave = snapshotToRecord
                pendingFailedWorkPreservesDeferredKpRequests = preserveDurableDeferredKpRequests
                lastWorkSaveFailure = t
                throw t
            }
        }
    }

    val work = object : DeviceGroupWorkStore {
        override suspend fun load(): DeviceGroupWork? {
            if (isWorkScrubbed()) return null
            return loadBlob(WORK)?.let { DeviceGroupWork.decode(it) }
        }

        override suspend fun save(work: DeviceGroupWork) {
            saveWorkInternal(work, preserveDurableDeferredKpRequests = false)
        }
    }

    /**
     * Adapter passed to `MarmotDeviceGroupConfig` so `MarmotDeviceGroupManager` never caches
     * durable `pendingKeyPackageRequests` in RAM during `start()`/`refresh()`/`applyStaged()`
     * (which would trigger unbounded NIP-46 `kind:450` signing under locks), while preserving
     * any persisted `pendingKeyPackageRequests` across `marmotWork.save()` and retry flushes.
     */
    internal val marmotWork = object : DeviceGroupWorkStore {
        override suspend fun load(): DeviceGroupWork? {
            if (isWorkScrubbed()) return null
            val loaded = loadBlob(WORK)?.let { DeviceGroupWork.decode(it) } ?: return null
            if (loaded.pendingKeyPackageRequests.isEmpty()) return loaded
            return loaded.withDeferredOutbox(
                pendingKeyPackageRequests = emptyList(),
                rewindBroadcastPending = loaded.rewindBroadcastPending,
                broadcastRequestPending = loaded.broadcastRequestPending,
            )
        }

        override suspend fun save(work: DeviceGroupWork) {
            saveWorkInternal(work, preserveDurableDeferredKpRequests = true)
        }
    }

    /**
     * Atomically commits private KeyPackage issuance state (`PrivateKeyPackages`, queued
     * `kind:460` outbound app events, optional removal of a `PendingDeviceGroupAppEvent`, and
     * optional update of durable `DeviceGroupWork.pendingKeyPackageRequests`) inside a single
     * monotonic database transaction so `answeredRequests` is never durable without its
     * corresponding `kind:460` hand-offs.
     */
    internal suspend fun commitKeyPackageIssuance(
        updatedPrivateKeyPackages: PrivateKeyPackages?,
        updatedOutboundAppEvents: List<PersistedOutboundAppEvent>?,
        removePendingAppEventKey: String? = null,
        deferredKpRequestsTransform: ((List<DeviceGroupWork.PendingKeyPackageRequest>) -> List<DeviceGroupWork.PendingKeyPackageRequest>)? = null,
    ) {
        workWriteMutex.withLock {
            checkActive()
            beforeCommitKeyPackageIssuanceHookForTest?.invoke()
            database.withMonotonicStateAdvance {
                pendingOutboundAppEventsMutex.withLock {
                    pendingAppEventMutex.withLock {
                        checkActive()
                        val blobDao = database.marmotDeviceGroupBlobDao()
                        if (updatedPrivateKeyPackages != null) {
                            blobDao.upsert(
                                MarmotDeviceGroupBlob(
                                    owner,
                                    PRIVATE_KEY_PACKAGES,
                                    updatedPrivateKeyPackages.encode(),
                                ),
                            )
                        }
                        if (updatedOutboundAppEvents != null) {
                            if (updatedOutboundAppEvents.isEmpty()) {
                                blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
                            } else {
                                blobDao.upsert(
                                    MarmotDeviceGroupBlob(
                                        owner,
                                        PENDING_OUTBOUND_APP_EVENTS,
                                        encodePendingOutboundAppEvents(updatedOutboundAppEvents),
                                    ),
                                )
                            }
                        }
                        if (removePendingAppEventKey != null) {
                            val current = loadPendingAppEvents()
                            val remaining = current.filterNot { it.key == removePendingAppEventKey }
                            if (remaining.size != current.size) {
                                if (remaining.isEmpty()) {
                                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_APP_EVENTS)
                                } else {
                                    blobDao.upsert(
                                        MarmotDeviceGroupBlob(
                                            owner,
                                            PENDING_APP_EVENTS,
                                            encodePendingAppEvents(remaining),
                                        ),
                                    )
                                }
                            }
                        }
                        if (deferredKpRequestsTransform != null && !isWorkScrubbed()) {
                            val currentWork = loadBlob(WORK)?.let { DeviceGroupWork.decode(it) } ?: DeviceGroupWork()
                            val nextPending = deferredKpRequestsTransform(currentWork.pendingKeyPackageRequests)
                            if (nextPending != currentWork.pendingKeyPackageRequests) {
                                persistWorkWithOverflowLocked(
                                    currentWork.withDeferredOutbox(
                                        pendingKeyPackageRequests = nextPending,
                                        rewindBroadcastPending = currentWork.rewindBroadcastPending,
                                        broadcastRequestPending = currentWork.broadcastRequestPending,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun isWorkScrubbed(): Boolean {
        if (workScrubbedUntilRelink) return true
        val fenceBlob = database.marmotDeviceGroupBlobDao().get(owner, WORK_SCRUB_FENCE) ?: return false
        val decodedPhase = decodeWorkScrubFence(fenceBlob.bytes)
        unlinkScrubPhase = decodedPhase
        workScrubbedUntilRelink = true
        return true
    }

    internal suspend fun currentUnlinkScrubPhase(): UnlinkScrubPhase? {
        val fenceBlob = database.marmotDeviceGroupBlobDao().get(owner, WORK_SCRUB_FENCE)
        if (fenceBlob != null) {
            val decoded = decodeWorkScrubFence(fenceBlob.bytes)
            unlinkScrubPhase = decoded
            workScrubbedUntilRelink = true
            return decoded
        }
        return if (workScrubbedUntilRelink) {
            unlinkScrubPhase ?: UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET
        } else {
            null
        }
    }

    internal suspend fun hasPendingRelinkCompletion(trust: DeviceGroupTrust?): Boolean {
        if (trust == null || !trust.trustsDeviceGroup || trust.unlinked) return false
        return currentUnlinkScrubPhase() == UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK
    }

    fun hasPendingWorkSaveFailure(): Boolean = pendingFailedWorkSave != null

    suspend fun isWorkScrubbedUntilRelink(): Boolean = isWorkScrubbed()

    internal data class OwedCommitDurableOutcome(
        val readable: Boolean,
        val ratchetBytes: ByteArray?,
        val hasPendingDelivery: Boolean,
    )

    internal suspend fun inspectOwedCommitDurableOutcome(
        deviceGroupId: String,
        firstDeliveryEventId: String,
    ): OwedCommitDurableOutcome = try {
        val stateRow = database.marmotDeviceGroupStateDao().get(owner, deviceGroupId.lowercase())
        val pendingShard = database.marmotDeviceGroupBlobDao().get(
            owner,
            pendingHistoryDeliveryBlobName(firstDeliveryEventId.lowercase()),
        )
        OwedCommitDurableOutcome(
            readable = true,
            ratchetBytes = stateRow?.senderRatchet,
            hasPendingDelivery = pendingShard != null,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        OwedCommitDurableOutcome(
            readable = false,
            ratchetBytes = null,
            hasPendingDelivery = true,
        )
    }

    internal suspend fun recordOwedConsumedInProcess(owed: DeviceGroupWork.OwedHistory) {
        if (isWorkScrubbed()) return
        withContext(NonCancellable) {
            workStateLock.withLock {
                if (!workScrubbedUntilRelink) {
                    consumedOwedInProcess += owed
                    extraOwedInProcess.removeAll {
                        it == owed ||
                            (it.slot.equals(owed.slot, ignoreCase = true) && it.chat.equals(owed.chat, ignoreCase = true))
                    }
                }
            }
        }
    }

    internal suspend fun recordOwedHistory(owed: DeviceGroupWork.OwedHistory) {
        workWriteMutex.withLock {
            checkActive()
            val normalized = owed.copy(
                slot = owed.slot.lowercase(),
                chat = owed.chat.lowercase(),
            )
            suspend fun updateInProcessOwed() {
                withContext(NonCancellable) {
                    workStateLock.withLock {
                        consumedOwedInProcess.removeAll {
                            it.slot.equals(normalized.slot, ignoreCase = true) &&
                                it.chat.equals(normalized.chat, ignoreCase = true)
                        }
                        extraOwedInProcess.removeAll {
                            it.slot.equals(normalized.slot, ignoreCase = true) &&
                                it.chat.equals(normalized.chat, ignoreCase = true)
                        }
                        extraOwedInProcess += normalized
                    }
                }
            }
            try {
                database.withMonotonicStateAdvance {
                    checkActive()
                    if (isWorkScrubbed()) {
                        throw IllegalStateException("Device-group work scrubbed until relink")
                    }
                    val current = loadBlob(WORK)?.let { DeviceGroupWork.decode(it) } ?: DeviceGroupWork()
                    val updatedOwed = current.owed.filterNot {
                        it.slot.equals(normalized.slot, ignoreCase = true) &&
                            it.chat.equals(normalized.chat, ignoreCase = true)
                    } + normalized
                    persistWorkWithOverflowLocked(
                        current.copy(owed = updatedOwed),
                        includeOwed = normalized,
                    )
                }
            } catch (t: Throwable) {
                val committed = withContext(NonCancellable) {
                    runCatching {
                        loadBlob(WORK)?.let { DeviceGroupWork.decode(it) }?.owed?.any {
                            it.slot.equals(normalized.slot, ignoreCase = true) &&
                                it.chat.equals(normalized.chat, ignoreCase = true) &&
                                it.owedAt >= normalized.owedAt
                        } == true
                    }.getOrDefault(false)
                }
                if (committed) {
                    updateInProcessOwed()
                }
                throw t
            }
            updateInProcessOwed()
        }
    }

    fun isOwedConsumedInProcess(owed: DeviceGroupWork.OwedHistory): Boolean =
        workStateLock.withLock { owed in consumedOwedInProcess }

    fun consumedOwedCount(): Int =
        workStateLock.withLock { consumedOwedInProcess.size }

    suspend fun loadOverflowAttachmentKey(nostrGroupId: String, ciphertextSha256: String): ByteArray? {
        if (isWorkScrubbed()) return null
        val blobName = overflowAttachmentKeyBlobName(nostrGroupId, ciphertextSha256)
        return loadBlob(blobName)?.let(::decodeOverflowAttachmentKey)?.fileKey?.hexToByteArray()
    }

    suspend fun flushPendingWorkSaveIfNeeded() {
        workWriteMutex.withLock {
            checkActive()
            val failedWork = pendingFailedWorkSave ?: return@withLock
            beforeWorkSaveHookForTest?.invoke()
            val workToPersist = if (pendingFailedWorkPreservesDeferredKpRequests) {
                val existingPending = loadBlob(WORK)
                    ?.let { DeviceGroupWork.decode(it) }
                    ?.pendingKeyPackageRequests
                    .orEmpty()
                val mergedPending = mergeDeferredKeyPackageRequests(existingPending, failedWork.pendingKeyPackageRequests)
                if (mergedPending != failedWork.pendingKeyPackageRequests) {
                    failedWork.withDeferredOutbox(
                        pendingKeyPackageRequests = mergedPending,
                        rewindBroadcastPending = failedWork.rewindBroadcastPending,
                        broadcastRequestPending = failedWork.broadcastRequestPending,
                    )
                } else {
                    failedWork
                }
            } else {
                failedWork
            }
            database.withMonotonicStateAdvance {
                persistWorkWithOverflowLocked(workToPersist)
            }
            workStateLock.withLock {
                pendingEvictedKeptDeliveries.clear()
            }
            pendingFailedWorkSave = null
            pendingFailedWorkPreservesDeferredKpRequests = false
            lastFailedCapKept = null
            lastWorkSaveFailure = null
        }
    }

    suspend fun recordOverflowAttachmentKeys(newKeys: List<DeviceGroupWork.AttachmentKey>) {
        if (newKeys.isEmpty() || isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            if (isWorkScrubbed()) return@withMonotonicStateAdvance
            val blobDao = database.marmotDeviceGroupBlobDao()
            newKeys.forEach { key ->
                val normalized = DeviceGroupWork.AttachmentKey(
                    chat = key.chat.lowercase(),
                    ciphertextSha256 = key.ciphertextSha256.lowercase(),
                    fileKey = key.fileKey.lowercase(),
                )
                blobDao.upsert(
                    MarmotDeviceGroupBlob(
                        ownerPublicKey = owner,
                        name = overflowAttachmentKeyBlobName(normalized.chat, normalized.ciphertextSha256),
                        bytes = encodeOverflowAttachmentKey(normalized),
                    ),
                )
            }
        }
        withContext(NonCancellable) {
            workStateLock.withLock {
                newKeys.forEach { key ->
                    scrubbedPreUnlinkAttachmentKeys.remove(key.chat.lowercase() to key.ciphertextSha256.lowercase())
                }
            }
        }
    }

    fun estimatePendingHistoryDeliveriesBytes(deliveries: List<PendingHistoryDelivery>): Long =
        deliveries.sumOf { entry ->
            val normalized = entry.copy(
                eventId = entry.eventId.lowercase(),
                chatNostrGroupId = entry.chatNostrGroupId.lowercase(),
            )
            encodeSinglePendingHistoryDelivery(normalized).size.toLong()
        }

    /**
     * Atomically commits one owed-history row's built deliveries (0..8 sharded blobs) AND removes
     * ONLY that [owed] entry from `WORK` in a single `withMonotonicStateAdvance`
     * SQLite transaction.
     *
     * On any failure, capacity breach, scrub fence, or concurrent MLS state/ratchet advance,
     * SQLite rolls back all writes so [owed] remains durable and durable ratchets are never clobbered.
     */
    suspend fun commitOwedHistoryDeliveriesAtomically(
        owed: DeviceGroupWork.OwedHistory,
        deliveries: List<PendingHistoryDelivery>,
        truncated: Boolean? = null,
        deviceGroupId: String? = null,
        senderRatchetBytes: ByteArray? = null,
        expectedStateBytes: ByteArray? = null,
        expectedSenderRatchetBytes: ByteArray? = null,
        requireBaselineRatchet: Boolean = false,
        expectedRatchetEpoch: Long? = null,
        expectedApplicationGeneration: Int? = null,
        expectedHandshakeGeneration: Int? = null,
    ) = workWriteMutex.withLock {
        checkActive()
        val stagedRatchet = senderRatchetBytes?.let { bytes ->
            requireNotNull(OwnSenderRatchet.decodeTlsOrNull(bytes)) {
                "Invalid device-group sender ratchet snapshot"
            }
        }
        if (deviceGroupId != null) {
            requireNotNull(stagedRatchet) {
                "Device-group CAS commit requires staged sender ratchet snapshot"
            }
        }
        database.withMonotonicStateAdvance {
            if (isWorkScrubbed()) {
                throw IllegalStateException("Device-group work scrubbed until relink")
            }
            if (deviceGroupId != null && senderRatchetBytes != null && stagedRatchet != null) {
                val normalizedDeviceGroupId = deviceGroupId.lowercase()
                val stateDao = database.marmotDeviceGroupStateDao()
                val existingState = stateDao.get(owner, normalizedDeviceGroupId)
                    ?: throw IllegalStateException("Missing device-group state row for CAS commit ($normalizedDeviceGroupId)")
                val existingStateBytes = existingState.state
                    ?: throw IllegalStateException("Missing device-group MLS state bytes for CAS commit ($normalizedDeviceGroupId)")
                val decodedExistingState = MlsGroupState.decodeTls(existingStateBytes)
                val existingStateEpoch = decodedExistingState.groupContext.epoch
                if (expectedStateBytes != null && !existingStateBytes.contentEquals(expectedStateBytes)) {
                    throw IllegalStateException(
                        "Device-group MLS state diverged before commit ($normalizedDeviceGroupId)",
                    )
                }
                if (expectedRatchetEpoch != null && existingStateEpoch != expectedRatchetEpoch) {
                    throw IllegalStateException(
                        "Device-group state epoch changed before commit ($expectedRatchetEpoch -> $existingStateEpoch)",
                    )
                }
                if (stagedRatchet.epoch != existingStateEpoch) {
                    throw IllegalStateException(
                        "Staged sender ratchet epoch ${stagedRatchet.epoch} != durable state epoch $existingStateEpoch",
                    )
                }
                val existingRatchetBytes = existingState.senderRatchet
                if (expectedSenderRatchetBytes != null) {
                    if (existingRatchetBytes == null || !existingRatchetBytes.contentEquals(expectedSenderRatchetBytes)) {
                        throw IllegalStateException("Durable sender ratchet changed before CAS commit")
                    }
                } else if (requireBaselineRatchet && existingRatchetBytes != null) {
                    throw IllegalStateException("Durable sender ratchet initialized concurrently before CAS commit")
                }
                val existingRatchet = existingRatchetBytes?.let { bytes ->
                    OwnSenderRatchet.decodeTlsOrNull(bytes)
                        ?: throw IllegalStateException("Corrupt durable sender ratchet during CAS commit")
                }
                if (existingRatchet != null) {
                    if (expectedRatchetEpoch != null && existingRatchet.epoch != expectedRatchetEpoch) {
                        throw IllegalStateException(
                            "Device-group sender ratchet epoch mismatch ($expectedRatchetEpoch != ${existingRatchet.epoch})",
                        )
                    }
                    if (existingRatchet.epoch > stagedRatchet.epoch) {
                        throw IllegalStateException(
                            "Stale staged sender ratchet epoch (${stagedRatchet.epoch} < ${existingRatchet.epoch})",
                        )
                    }
                    if (existingRatchet.epoch == stagedRatchet.epoch) {
                        if (expectedApplicationGeneration != null && existingRatchet.applicationGeneration != expectedApplicationGeneration) {
                            throw IllegalStateException(
                                "Concurrent sender ratchet advance detected (expected=$expectedApplicationGeneration actual=${existingRatchet.applicationGeneration})",
                            )
                        }
                        if (expectedHandshakeGeneration != null && existingRatchet.handshakeGeneration != expectedHandshakeGeneration) {
                            throw IllegalStateException(
                                "Concurrent handshake ratchet advance detected (expected=$expectedHandshakeGeneration actual=${existingRatchet.handshakeGeneration})",
                            )
                        }
                        require(stagedRatchet.applicationGeneration > existingRatchet.applicationGeneration) {
                            "Staged sender ratchet did not advance (${stagedRatchet.applicationGeneration} <= ${existingRatchet.applicationGeneration})"
                        }
                    }
                } else if (
                    (expectedApplicationGeneration != null && expectedApplicationGeneration != 0) ||
                    (expectedHandshakeGeneration != null && expectedHandshakeGeneration != 0)
                ) {
                    throw IllegalStateException("Missing durable sender ratchet for non-zero expected generation")
                }
                stateDao.updateSenderRatchet(owner, normalizedDeviceGroupId, senderRatchetBytes)
            }
            if (deliveries.isNotEmpty()) {
                persistPendingHistoryDeliveriesLocked(deliveries)
            }
            val blobDao = database.marmotDeviceGroupBlobDao()
            val currentWork = blobDao.get(owner, WORK)?.bytes?.let { DeviceGroupWork.decode(it) }
            if (currentWork != null) {
                val consumed = workStateLock.withLock { consumedOwedInProcess.toSet() }
                val updatedOwed = currentWork.owed.filterNot { it == owed || it in consumed }
                if (updatedOwed.size != currentWork.owed.size) {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            WORK,
                            currentWork.copy(owed = updatedOwed).encode(),
                        ),
                    )
                }
            }
            if (truncated != null) {
                setHistoryExportTruncatedInTx(owed.chat, truncated)
            }
            // Invoked inside the transaction after writes so test-injected errors exercise real SQLite rollback.
            beforeAtomicDeliveryCommitHookForTest?.invoke()
        }
        withContext(NonCancellable) {
            workStateLock.withLock {
                consumedOwedInProcess += owed
                extraOwedInProcess.removeAll {
                    it == owed ||
                        (it.slot.equals(owed.slot, ignoreCase = true) && it.chat.equals(owed.chat, ignoreCase = true))
                }
            }
        }
    }

    private suspend fun persistWorkWithOverflowLocked(
        work: DeviceGroupWork,
        includeOwed: DeviceGroupWork.OwedHistory? = null,
    ) {
        val blobDao = database.marmotDeviceGroupBlobDao()
        if (isWorkScrubbed()) {
            blobDao.deleteIgnoringOwnerCase(owner, WORK)
            return
        }
        val (consumedOwed, extraOwed, preUnlinkOwed, preUnlinkKept, preUnlinkAtt) = workStateLock.withLock {
            WorkPersistenceOverlay(
                consumedOwed = consumedOwedInProcess.toSet(),
                extraOwed = extraOwedInProcess.toSet(),
                preUnlinkOwed = scrubbedPreUnlinkOwed.toSet(),
                preUnlinkKeptHashes = scrubbedPreUnlinkKeptHashes.toSet(),
                preUnlinkAttachmentKeys = scrubbedPreUnlinkAttachmentKeys.toSet(),
            )
        }
        val effectiveConsumed = if (includeOwed == null) {
            consumedOwed
        } else {
            consumedOwed.filterNotTo(HashSet()) {
                it == includeOwed ||
                    (it.slot.equals(includeOwed.slot, ignoreCase = true) && it.chat.equals(includeOwed.chat, ignoreCase = true))
            }
        }
        val filteredOwed = work.owed
            .filterNot { it in effectiveConsumed || it in preUnlinkOwed }
            .toMutableList()
        for (item in extraOwed) {
            if (item in effectiveConsumed || item in preUnlinkOwed) continue
            val existingIdx = filteredOwed.indexOfFirst {
                it.slot.equals(item.slot, ignoreCase = true) &&
                    it.chat.equals(item.chat, ignoreCase = true)
            }
            if (existingIdx < 0) {
                filteredOwed += item
            } else if (item.owedAt > filteredOwed[existingIdx].owedAt) {
                filteredOwed[existingIdx] = item
            }
        }
        val filteredKept = work.kept.filterNot { it.hash.toHexKey() in preUnlinkKept }
        val filteredAtt = work.attachmentKeys.filterNot { key ->
            (key.chat.lowercase() to key.ciphertextSha256.lowercase()) in preUnlinkAtt
        }
        val effectiveWork = work.copy(
            owed = filteredOwed,
            kept = filteredKept,
            attachmentKeys = filteredAtt,
        )

        val existingWork = blobDao.get(owner, WORK)?.bytes?.let { DeviceGroupWork.decode(it) }
        val previousKept = existingWork?.kept.orEmpty()
        val retainedHashes = effectiveWork.kept.mapTo(HashSet()) { it.hash.toHexKey() }
        val failedCapKept = lastFailedCapKept
        val evictedByHash = LinkedHashMap<String, DeviceGroupWork.KeptDelivery>()
        workStateLock.withLock {
            pendingEvictedKeptDeliveries.forEach { (hashHex, entry) ->
                if (hashHex !in retainedHashes && hashHex !in preUnlinkKept) {
                    evictedByHash[hashHex] = entry
                }
            }
        }
        if (previousKept.size >= MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
            if (effectiveWork.kept.size >= MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
                previousKept.forEach { entry ->
                    val hashHex = entry.hash.toHexKey()
                    if (hashHex !in retainedHashes && hashHex !in preUnlinkKept) {
                        evictedByHash[hashHex] = entry
                    }
                }
            } else if (failedCapKept != null) {
                val failedHashes = failedCapKept.mapTo(HashSet()) { it.hash.toHexKey() }
                previousKept.forEach { entry ->
                    val hashHex = entry.hash.toHexKey()
                    if (hashHex !in failedHashes && hashHex !in retainedHashes && hashHex !in preUnlinkKept) {
                        evictedByHash[hashHex] = entry
                    }
                }
            }
        }
        if (failedCapKept != null && effectiveWork.kept.size >= MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
            failedCapKept.forEach { entry ->
                val hashHex = entry.hash.toHexKey()
                if (hashHex !in retainedHashes && hashHex !in preUnlinkKept) {
                    evictedByHash[hashHex] = entry
                }
            }
        }
        if (evictedByHash.isNotEmpty()) {
            val existingOverflow = blobDao.getByNameRange(
                owner,
                KEPT_HISTORY_OVERFLOW_PREFIX,
                KEPT_HISTORY_OVERFLOW_PREFIX_END,
            )
            val existingNames = existingOverflow.mapTo(HashSet()) { it.name }
            val newEntries = evictedByHash.values.mapNotNull { entry ->
                val name = keptHistoryOverflowBlobName(entry.hash.toHexKey())
                if (name in existingNames) null else (name to encodeKeptHistoryOverflowEntry(entry))
            }
            if (existingNames.size + newEntries.size > MAX_KEPT_HISTORY_OVERFLOW) {
                throw PendingHistoryCapacityException(
                    "Kept history overflow reached capacity ($MAX_KEPT_HISTORY_OVERFLOW)",
                )
            }
            newEntries.forEach { (name, bytes) ->
                blobDao.upsert(MarmotDeviceGroupBlob(owner, name, bytes))
            }
        }
        blobDao.upsert(MarmotDeviceGroupBlob(owner, WORK, effectiveWork.encode()))
    }

    private data class WorkPersistenceOverlay(
        val consumedOwed: Set<DeviceGroupWork.OwedHistory>,
        val extraOwed: Set<DeviceGroupWork.OwedHistory>,
        val preUnlinkOwed: Set<DeviceGroupWork.OwedHistory>,
        val preUnlinkKeptHashes: Set<String>,
        val preUnlinkAttachmentKeys: Set<Pair<String, String>>,
    )

    suspend fun loadKeptHistoryOverflow(): List<DeviceGroupWork.KeptDelivery> {
        if (isWorkScrubbed()) return emptyList()
        val blobs = database.marmotDeviceGroupBlobDao()
            .getByNameRange(owner, KEPT_HISTORY_OVERFLOW_PREFIX, KEPT_HISTORY_OVERFLOW_PREFIX_END)
        return blobs.map { decodeKeptHistoryOverflowEntry(it.bytes) }
    }

    suspend fun removeKeptHistoryOverflow(hashHex: String) {
        checkActive()
        val blobName = keptHistoryOverflowBlobName(hashHex)
        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
            database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, blobName)
        }
    }

    suspend fun loadPendingHistoryDeliveries(): List<PendingHistoryDelivery> {
        if (isWorkScrubbed()) return emptyList()
        val blobDao = database.marmotDeviceGroupBlobDao()
        val shards = blobDao.getByNameRange(owner, PENDING_HISTORY_DELIVERY_PREFIX, PENDING_HISTORY_DELIVERY_PREFIX_END)
            .map { decodeSinglePendingHistoryDelivery(it.bytes) }
        val legacy = loadBlob(PENDING_HISTORY_DELIVERIES)?.let(::decodePendingHistoryDeliveries).orEmpty()
        if (legacy.isEmpty()) return shards
        val seen = shards.mapTo(HashSet()) { it.eventId }
        return shards + legacy.filter { it.eventId !in seen }
    }

    suspend fun pendingHistoryCapacity(): PendingHistoryCapacity {
        if (isWorkScrubbed()) return PendingHistoryCapacity(0, 0L)
        val blobDao = database.marmotDeviceGroupBlobDao()
        val shards = blobDao.getByNameRange(owner, PENDING_HISTORY_DELIVERY_PREFIX, PENDING_HISTORY_DELIVERY_PREFIX_END)
        var count = shards.size
        var totalBytes = shards.sumOf { it.bytes.size.toLong() }
        val legacyBlob = loadBlob(PENDING_HISTORY_DELIVERIES)
        if (legacyBlob != null) {
            val legacyEntries = decodePendingHistoryDeliveries(legacyBlob)
            val shardNames = shards.mapTo(HashSet()) { it.name }
            for (entry in legacyEntries) {
                if (pendingHistoryDeliveryBlobName(entry.eventId) !in shardNames) {
                    count += 1
                    totalBytes += encodeSinglePendingHistoryDelivery(entry).size.toLong()
                }
            }
        }
        return PendingHistoryCapacity(count = count, totalBytes = totalBytes)
    }

    suspend fun canAcceptPendingHistoryDeliveries(
        additionalCount: Int,
        additionalEstimatedBytes: Long,
    ): Boolean {
        val current = pendingHistoryCapacity()
        return current.count + additionalCount <= MAX_PENDING_HISTORY_DELIVERIES &&
            current.totalBytes + additionalEstimatedBytes <= MAX_PENDING_HISTORY_TOTAL_BYTES
    }

    suspend fun savePendingHistoryDeliveries(deliveries: List<PendingHistoryDelivery>) {
        if (deliveries.isEmpty() || isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            persistPendingHistoryDeliveriesLocked(deliveries)
        }
    }

    private suspend fun persistPendingHistoryDeliveriesLocked(deliveries: List<PendingHistoryDelivery>) {
        if (isWorkScrubbed()) return
        val blobDao = database.marmotDeviceGroupBlobDao()
        val existingShards = blobDao.getByNameRange(
            owner,
            PENDING_HISTORY_DELIVERY_PREFIX,
            PENDING_HISTORY_DELIVERY_PREFIX_END,
        )
        val existingByName = existingShards.associateBy { it.name }
        val legacyBlob = blobDao.get(owner, PENDING_HISTORY_DELIVERIES)
        val legacyByName = legacyBlob?.let { blob ->
            decodePendingHistoryDeliveries(blob.bytes).associateBy { pendingHistoryDeliveryBlobName(it.eventId) }
        }.orEmpty()

        val encodedIncoming = deliveries.map { entry ->
            val normalized = entry.copy(
                eventId = entry.eventId.lowercase(),
                chatNostrGroupId = entry.chatNostrGroupId.lowercase(),
            )
            pendingHistoryDeliveryBlobName(normalized.eventId) to encodeSinglePendingHistoryDelivery(normalized)
        }
        val mergedSizes = LinkedHashMap<String, Long>()
        existingByName.forEach { (name, blob) -> mergedSizes[name] = blob.bytes.size.toLong() }
        legacyByName.forEach { (name, entry) ->
            if (name !in mergedSizes) {
                mergedSizes[name] = encodeSinglePendingHistoryDelivery(entry).size.toLong()
            }
        }
        encodedIncoming.forEach { (name, bytes) -> mergedSizes[name] = bytes.size.toLong() }

        if (mergedSizes.size > MAX_PENDING_HISTORY_DELIVERIES) {
            throw PendingHistoryCapacityException(
                "Pending history deliveries would exceed max count ($MAX_PENDING_HISTORY_DELIVERIES)",
            )
        }
        val totalBytes = mergedSizes.values.sum()
        if (totalBytes > MAX_PENDING_HISTORY_TOTAL_BYTES) {
            throw PendingHistoryCapacityException(
                "Pending history deliveries would exceed max bytes ($MAX_PENDING_HISTORY_TOTAL_BYTES)",
            )
        }
        encodedIncoming.forEach { (name, bytes) ->
            blobDao.upsert(MarmotDeviceGroupBlob(owner, name, bytes))
        }
    }

    suspend fun removePendingHistoryDelivery(eventId: String) {
        checkActive()
        val target = eventId.lowercase()
        val shardName = pendingHistoryDeliveryBlobName(target)
        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
            val blobDao = database.marmotDeviceGroupBlobDao()
            blobDao.deleteIgnoringOwnerCase(owner, shardName)
            val legacyBlob = blobDao.get(owner, PENDING_HISTORY_DELIVERIES)
            if (legacyBlob != null) {
                val remaining = decodePendingHistoryDeliveries(legacyBlob.bytes)
                    .filterNot { it.eventId.equals(target, ignoreCase = true) }
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_HISTORY_DELIVERIES)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_HISTORY_DELIVERIES,
                            encodePendingHistoryDeliveries(remaining),
                        ),
                    )
                }
            }
        }
    }

    suspend fun loadHistoryGroupMeta(nostrGroupId: String): HistoryGroupMeta {
        if (isWorkScrubbed()) return HistoryGroupMeta()
        return loadBlob(historyMetaBlobName(nostrGroupId))?.let(::decodeHistoryGroupMeta) ?: HistoryGroupMeta()
    }

    suspend fun loadIncompleteHistoryGroups(): Set<String> {
        if (isWorkScrubbed()) return emptySet()
        val blobs = database.marmotDeviceGroupBlobDao().getByNameRange(owner, HISTORY_META_PREFIX, HISTORY_META_PREFIX_END)
        val result = linkedSetOf<String>()
        for (blob in blobs) {
            val groupId = blob.name.removePrefix(HISTORY_META_PREFIX).lowercase()
            if (groupId.isEmpty()) continue
            if (decodeHistoryGroupMeta(blob.bytes).incomplete) {
                result += groupId
            }
        }
        return result
    }

    suspend fun recordHistoryEventMeta(
        nostrGroupId: String,
        eventId: String,
        epoch: Long? = null,
        expiresAt: Long? = null,
    ) {
        if (epoch == null && expiresAt == null) return
        if (isWorkScrubbed()) return
        checkActive()
        // Serialize strictly on Room's SQLite writer connection (no separate mutex) so live
        // Room `@Transaction` callers and background history sync can never ABBA-deadlock.
        withRoomWriterSerialization {
            recordHistoryEventMetaInTx(
                nostrGroupId = nostrGroupId,
                eventId = eventId,
                epoch = epoch,
                expiresAt = expiresAt,
            )
        }
    }

    internal suspend fun recordHistoryEventMetaInTx(
        nostrGroupId: String,
        eventId: String,
        epoch: Long? = null,
        expiresAt: Long? = null,
    ) {
        if (epoch == null && expiresAt == null) return
        if (isWorkScrubbed()) return
        checkActive()
        val normalizedGroupId = nostrGroupId.lowercase()
        val normalizedEventId = eventId.lowercase()
        val current = loadHistoryGroupMeta(normalizedGroupId)
        val maxEntries = maxHistoryMetaEntriesForTest.coerceIn(1, MAX_HISTORY_META_ENTRIES)
        var evicted = false
        val nextEpochs = if (epoch != null) {
            val updated = LinkedHashMap(current.epochs)
            updated.remove(normalizedEventId)
            updated[normalizedEventId] = epoch
            val trimmed = trimBoundedMap(updated, maxEntries)
            if (trimmed.second) evicted = true
            trimmed.first
        } else {
            current.epochs
        }
        val nextExpiries = if (expiresAt != null) {
            val updated = LinkedHashMap(current.expiries)
            updated.remove(normalizedEventId)
            updated[normalizedEventId] = expiresAt
            val trimmed = trimBoundedMap(updated, maxEntries)
            if (trimmed.second) evicted = true
            trimmed.first
        } else {
            current.expiries
        }
        val nextMetaEvicted = current.metaEvicted || evicted
        if (nextEpochs == current.epochs && nextExpiries == current.expiries && nextMetaEvicted == current.metaEvicted) {
            return
        }
        beforeHistoryMetaWriteHookForTest?.invoke()
        val encoded = encodeHistoryGroupMeta(
            current.copy(epochs = nextEpochs, expiries = nextExpiries, metaEvicted = nextMetaEvicted),
        )
        database.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(owner, historyMetaBlobName(normalizedGroupId), encoded),
        )
    }

    suspend fun markHistoryIncomplete(nostrGroupId: String, incomplete: Boolean) {
        if (isWorkScrubbed()) return
        checkActive()
        withRoomWriterSerialization {
            setHistoryExportTruncatedInTx(nostrGroupId, incomplete)
        }
    }

    private suspend fun setHistoryExportTruncatedInTx(nostrGroupId: String, incomplete: Boolean) {
        if (isWorkScrubbed()) return
        checkActive()
        val normalizedGroupId = nostrGroupId.lowercase()
        val current = loadHistoryGroupMeta(normalizedGroupId)
        if (current.exportTruncated == incomplete) return
        val encoded = encodeHistoryGroupMeta(current.copy(exportTruncated = incomplete))
        database.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(owner, historyMetaBlobName(normalizedGroupId), encoded),
        )
    }

    internal suspend fun recordHistoryRetractionInTx(
        nostrGroupId: String,
        targetEventId: String,
        authorPubKey: String,
    ) {
        if (isWorkScrubbed()) return
        checkActive()
        val normalizedGroupId = nostrGroupId.lowercase()
        val normalizedTargetId = targetEventId.lowercase()
        val normalizedAuthor = authorPubKey.lowercase()
        database.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = historyRetractionBlobName(normalizedGroupId, normalizedTargetId, normalizedAuthor),
                bytes = encodeHistoryRetraction(normalizedGroupId, normalizedTargetId, normalizedAuthor),
            ),
        )
    }

    suspend fun isHistoryRetracted(
        nostrGroupId: String,
        targetEventId: String,
        authorPubKey: String,
    ): Boolean {
        if (isWorkScrubbed()) return false
        val blobName = historyRetractionBlobName(nostrGroupId, targetEventId, authorPubKey)
        return loadBlob(blobName)?.let(::decodeHistoryRetraction) != null
    }

    suspend fun loadHistoryRetractedTargetsForAuthor(
        nostrGroupId: String,
        authorPubKey: String,
    ): Set<String> {
        if (isWorkScrubbed()) return emptySet()
        val normalizedGroupId = nostrGroupId.lowercase()
        val normalizedAuthor = authorPubKey.lowercase()
        val blobs = database.marmotDeviceGroupBlobDao().getByNameRange(
            owner,
            "$HISTORY_RETRACTION_PREFIX$normalizedGroupId:",
            "$HISTORY_RETRACTION_PREFIX$normalizedGroupId;",
        )
        if (blobs.isEmpty()) return emptySet()
        val result = HashSet<String>()
        for (blob in blobs) {
            val (_, targetId, author) = decodeHistoryRetraction(blob.bytes)
            if (author == normalizedAuthor) {
                result += targetId
            }
        }
        return result
    }

    suspend fun removeHistoryEventMeta(nostrGroupId: String, eventIds: Set<String>) {
        if (eventIds.isEmpty()) return
        checkActive()
        database.withMonotonicStateAdvance(
            requireVerifiedScrubBeforeFinalize = true,
            allowDeferredScrubInOuterTx = true,
        ) {
            removeHistoryEventMetaInTx(nostrGroupId, eventIds)
        }
    }

    internal suspend fun removeHistoryEventMetaInTx(nostrGroupId: String, eventIds: Set<String>) {
        if (eventIds.isEmpty()) return
        checkActive()
        val normalizedGroupId = nostrGroupId.lowercase()
        val normalizedIds = eventIds.mapTo(HashSet()) { it.lowercase() }
        val current = loadHistoryGroupMeta(normalizedGroupId)
        val nextEpochs = current.epochs.filterKeys { it !in normalizedIds }
        val nextExpiries = current.expiries.filterKeys { it !in normalizedIds }
        if (nextEpochs.size == current.epochs.size && nextExpiries.size == current.expiries.size) {
            return
        }
        beforeHistoryMetaWriteHookForTest?.invoke()
        val blobName = historyMetaBlobName(normalizedGroupId)
        if (nextEpochs.isEmpty() && nextExpiries.isEmpty() && !current.incomplete) {
            database.marmotDeviceGroupBlobDao().delete(owner, blobName)
        } else {
            val encoded = encodeHistoryGroupMeta(current.copy(epochs = nextEpochs, expiries = nextExpiries))
            database.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, blobName, encoded))
        }
    }

    suspend fun deleteHistoryGroupMeta(nostrGroupId: String) {
        checkActive()
        val normalizedGroupId = nostrGroupId.lowercase()
        database.withMonotonicStateAdvance(
            requireVerifiedScrubBeforeFinalize = true,
            allowDeferredScrubInOuterTx = true,
        ) {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            blobDao.delete(owner, historyMetaBlobName(normalizedGroupId))
            blobDao.getByNameRange(
                owner,
                "$HISTORY_RETRACTION_PREFIX$normalizedGroupId:",
                "$HISTORY_RETRACTION_PREFIX$normalizedGroupId;",
            ).forEach { blob ->
                blobDao.deleteIgnoringOwnerCase(owner, blob.name)
            }
        }
    }

    private suspend fun sweepWorkAndHistoryBlobsInTx(
        onDiskWork: ((DeviceGroupWork?) -> Unit)? = null,
    ) {
        val blobDao = database.marmotDeviceGroupBlobDao()
        onDiskWork?.invoke(
            blobDao.get(owner, WORK)?.bytes?.let {
                runCatching { DeviceGroupWork.decode(it) }.getOrNull()
            },
        )
        val historyBlobs = blobDao.getByNameRange(owner, HISTORY_META_PREFIX, HISTORY_META_PREFIX_END)
        val retractionBlobs = blobDao.getByNameRange(
            owner,
            HISTORY_RETRACTION_PREFIX,
            HISTORY_RETRACTION_PREFIX_END,
        )
        val pendingShards = blobDao.getByNameRange(
            owner,
            PENDING_HISTORY_DELIVERY_PREFIX,
            PENDING_HISTORY_DELIVERY_PREFIX_END,
        )
        val overflowBlobs = blobDao.getByNameRange(
            owner,
            KEPT_HISTORY_OVERFLOW_PREFIX,
            KEPT_HISTORY_OVERFLOW_PREFIX_END,
        )
        val overflowAttKeyBlobs = blobDao.getByNameRange(
            owner,
            OVERFLOW_ATTACHMENT_KEY_PREFIX,
            OVERFLOW_ATTACHMENT_KEY_PREFIX_END,
        )
        val pendingPairingApprovalBlobs = listRawBlobsByNameRange(
            PENDING_PAIRING_APPROVAL_PREFIX,
            PENDING_PAIRING_APPROVAL_PREFIX_END,
        )
        val pendingPairingOutboundBlobs = listRawBlobsByNameRange(
            PENDING_PAIRING_OUTBOUND_PREFIX,
            PENDING_PAIRING_OUTBOUND_PREFIX_END,
        )
        blobDao.deleteIgnoringOwnerCase(owner, WORK)
        blobDao.deleteIgnoringOwnerCase(owner, PENDING_HISTORY_DELIVERIES)
        blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIBLING_ADDS)
        blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
        blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIGNED_STATE_WORK)
        blobDao.deleteIgnoringOwnerCase(owner, INVENTORY_REVISIONS)
        blobDao.deleteIgnoringOwnerCase(owner, FROST_CUSTODY)
        blobDao.deleteIgnoringOwnerCase(owner, FROST_REMOTE_SIGNING)
        blobDao.deleteIgnoringOwnerCase(owner, CEREMONY_LEADERSHIP)
        pendingPairingApprovalBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        pendingPairingOutboundBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        pendingShards.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        overflowBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        overflowAttKeyBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        historyBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        retractionBlobs.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
        failRunningCeremoniesOnUnlinkInTx()
    }

    /**
     * Marks any in-flight ChillDKG, ShareRefresh, and ShareRepair sessions for [owner] as `FAILED`
     * atomically inside the unlink scrub transaction so an unlinked device restarting as
     * `SingleDevice` before `FAILURE` delivery can never resume and emit conflicting contributions
     * against a surviving sibling's replacement ceremony.
     */
    private suspend fun failRunningCeremoniesOnUnlinkInTx() {
        val now = kotlin.time.Clock.System.now()
        val unlinkReason = "Device unlinked from device group"
        val runningDkg = (
            database.dkgSessionDao().getRunningSessionsFor(owner) +
                database.dkgSessionDao().getUnapprovedRunningSessionsFor(owner)
            ).distinctBy { it.id }
        runningDkg.forEach { session ->
            database.dkgSessionDao().upsert(
                session.copy(
                    stage = mobi.giza.compose.database.model.types.DkgRitualStage.FAILED,
                    failureReason = unlinkReason,
                    updatedAt = now,
                ),
            )
        }
        database.shareRefreshDao().getRunningSessionsFor(owner).forEach { session ->
            database.shareRefreshDao().upsert(
                session.copy(
                    stage = mobi.giza.compose.database.model.types.ShareRefreshStage.FAILED,
                    failureReason = unlinkReason,
                    updatedAt = now,
                ),
            )
        }
        database.shareRepairDao().getRunningSessionsFor(owner).forEach { session ->
            database.shareRepairDao().upsert(
                session.copy(
                    stage = mobi.giza.compose.database.model.types.ShareRepairStage.FAILED,
                    failureReason = unlinkReason,
                    updatedAt = now,
                ),
            )
        }
    }

    suspend fun clearWorkAndHistory() {
        checkActive()
        workScrubbedUntilRelink = true
        unlinkScrubPhase = UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET
        // Persist durable 2-phase fence BEFORE any deletion so a crash before resetLocalCopy()
        // stays locked in SCRUB_PENDING_LOCAL_RESET and completes reset before restart restore.
        try {
            database.withMonotonicStateAdvance {
                checkActive()
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(
                        owner,
                        WORK_SCRUB_FENCE,
                        encodeWorkScrubFence(UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET),
                    ),
                )
            }
        } catch (t: Throwable) {
            if (loadBlob(WORK_SCRUB_FENCE) == null) {
                workScrubbedUntilRelink = false
                unlinkScrubPhase = null
            }
            throw t
        }
        var diskWorkBeforeScrub: DeviceGroupWork? = null
        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
            checkActive()
            sweepWorkAndHistoryBlobsInTx { workBefore -> diskWorkBeforeScrub = workBefore }
        }
        withContext(NonCancellable) {
            workStateLock.withLock {
                listOfNotNull(diskWorkBeforeScrub, pendingFailedWorkSave).forEach { w ->
                    scrubbedPreUnlinkOwed += w.owed
                    w.kept.forEach { k -> scrubbedPreUnlinkKeptHashes += k.hash.toHexKey() }
                    w.attachmentKeys.forEach { k ->
                        scrubbedPreUnlinkAttachmentKeys += (k.chat.lowercase() to k.ciphertextSha256.lowercase())
                    }
                }
                lastFailedCapKept.orEmpty().forEach { k ->
                    scrubbedPreUnlinkKeptHashes += k.hash.toHexKey()
                }
                scrubbedPreUnlinkOwed += consumedOwedInProcess
                scrubbedPreUnlinkOwed += extraOwedInProcess
                consumedOwedInProcess.clear()
                extraOwedInProcess.clear()
                pendingEvictedKeptDeliveries.clear()
            }
            workScrubbedUntilRelink = true
            pendingFailedWorkSave = null
            lastFailedCapKept = null
            lastWorkSaveFailure = null
        }
    }

    internal suspend fun sweepWorkAndHistoryAfterReset() {
        checkActive()
        workScrubbedUntilRelink = true
        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            if (blobDao.get(owner, WORK_SCRUB_FENCE) == null) {
                val targetPhase = unlinkScrubPhase ?: UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET
                blobDao.upsert(MarmotDeviceGroupBlob(owner, WORK_SCRUB_FENCE, encodeWorkScrubFence(targetPhase)))
            }
            sweepWorkAndHistoryBlobsInTx()
        }
    }

    internal suspend fun markLocalResetCompleteInScrubFence() {
        checkActive()
        workScrubbedUntilRelink = true
        database.withMonotonicStateAdvance {
            checkActive()
            database.marmotDeviceGroupBlobDao().upsert(
                MarmotDeviceGroupBlob(
                    owner,
                    WORK_SCRUB_FENCE,
                    encodeWorkScrubFence(UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK),
                ),
            )
        }
        unlinkScrubPhase = UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK
    }

    /**
     * Authoritative post-relink barrier: verifies `resetLocalCopy` already completed
     * ([UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK]), performs a final verified scrub of any
     * pre-relink work or history blobs, deletes the durable unlink fence, and atomically clears all
     * generation-scoped in-memory scrub overlays.
     */
    internal suspend fun completeRelinkTransition() {
        checkActive()
        val phase = currentUnlinkScrubPhase() ?: return
        check(phase == UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK) {
            "Refusing relink transition while local unlink reset is still pending ($phase)"
        }
        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
            checkActive()
            beforeCompleteRelinkHookForTest?.invoke()
            sweepWorkAndHistoryBlobsInTx()
            database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, WORK_SCRUB_FENCE)
        }
        withContext(NonCancellable) {
            workStateLock.withLock {
                consumedOwedInProcess.clear()
                extraOwedInProcess.clear()
                pendingEvictedKeptDeliveries.clear()
                scrubbedPreUnlinkOwed.clear()
                scrubbedPreUnlinkKeptHashes.clear()
                scrubbedPreUnlinkAttachmentKeys.clear()
            }
            workScrubbedUntilRelink = false
            unlinkScrubPhase = null
            pendingFailedWorkSave = null
            lastFailedCapKept = null
            lastWorkSaveFailure = null
        }
    }

    suspend fun loadPendingLinkWelcomes(): List<PendingLinkWelcome> =
        loadBlob(PENDING_LINK_WELCOMES)?.let(::decodePendingLinkWelcomes).orEmpty()

    suspend fun savePendingLinkWelcome(welcome: PendingLinkWelcome) {
        checkActive()
        val normalized = welcome.copy(nostrGroupId = welcome.nostrGroupId.lowercase())
        pendingWelcomeMutex.withLock {
            checkActive()
            beforePendingLinkWelcomeSaveHookForTest?.invoke()
            val updated = loadPendingLinkWelcomes().filterNot { it.eventId == normalized.eventId } + normalized
            saveBlob(PENDING_LINK_WELCOMES, encodePendingLinkWelcomes(updated))
        }
    }

    suspend fun removePendingLinkWelcome(eventId: String) {
        checkActive()
        pendingWelcomeMutex.withLock {
            checkActive()
            val current = loadPendingLinkWelcomes()
            val remaining = current.filterNot { it.eventId == eventId }
            if (remaining.size == current.size) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_LINK_WELCOMES)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(owner, PENDING_LINK_WELCOMES, encodePendingLinkWelcomes(remaining)),
                    )
                }
            }
        }
    }

    suspend fun loadPendingInboundLinkWelcomes(): List<PendingInboundLinkWelcome> =
        loadBlob(PENDING_INBOUND_LINK_WELCOMES)?.let(::decodePendingInboundLinkWelcomes).orEmpty()

    suspend fun savePendingInboundLinkWelcome(welcome: PendingInboundLinkWelcome) {
        checkActive()
        val normalized = welcome.copy(
            eventId = welcome.eventId.lowercase(),
            keyPackageRef = welcome.keyPackageRef.lowercase(),
        )
        pendingInboundWelcomeMutex.withLock {
            checkActive()
            val updated = (
                loadPendingInboundLinkWelcomes()
                    .filter { it.keyPackageRef == normalized.keyPackageRef && it.eventId != normalized.eventId } +
                    normalized
                ).takeLast(MAX_PENDING_INBOUND_LINK_WELCOMES)
            beforeInboundWelcomeSaveHookForTest?.invoke()
            saveBlob(PENDING_INBOUND_LINK_WELCOMES, encodePendingInboundLinkWelcomes(updated))
        }
    }

    suspend fun removePendingInboundLinkWelcome(eventId: String) {
        checkActive()
        val target = eventId.lowercase()
        pendingInboundWelcomeMutex.withLock {
            checkActive()
            val current = loadPendingInboundLinkWelcomes()
            val remaining = current.filterNot { it.eventId == target }
            if (remaining.size == current.size) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_INBOUND_LINK_WELCOMES)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(owner, PENDING_INBOUND_LINK_WELCOMES, encodePendingInboundLinkWelcomes(remaining)),
                    )
                }
            }
        }
    }

    suspend fun clearPendingInboundLinkWelcomes() {
        checkActive()
        pendingInboundWelcomeMutex.withLock {
            checkActive()
            if (loadBlob(PENDING_INBOUND_LINK_WELCOMES) == null) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_INBOUND_LINK_WELCOMES)
            }
        }
    }

    private suspend fun listRawBlobsByNameRange(
        prefix: String,
        prefixEnd: String,
    ): List<MarmotDeviceGroupBlob> =
        database.rawMarmotDeviceGroupBlobDao().getByNameRange(owner, prefix, prefixEnd)

    private suspend fun getBlobsByNameRangeIndividually(
        prefix: String,
        prefixEnd: String,
    ): List<Pair<MarmotDeviceGroupBlob, Result<MarmotDeviceGroupBlob>>> {
        val dao = database.marmotDeviceGroupBlobDao()
        return if (dao is EncryptedMarmotDeviceGroupBlobDao) {
            dao.getByNameRangeIndividually(owner, prefix, prefixEnd)
        } else {
            dao.getByNameRange(owner, prefix, prefixEnd).map { it to Result.success(it) }
        }
    }

    internal suspend fun loadPendingPairingApprovals(): List<PersistedPendingPairingApproval> {
        val shards = getBlobsByNameRangeIndividually(
            PENDING_PAIRING_APPROVAL_PREFIX,
            PENDING_PAIRING_APPROVAL_PREFIX_END,
        )
        val bySession = linkedMapOf<String, PersistedPendingPairingApproval>()
        for ((raw, decryptedResult) in shards) {
            val suffix = raw.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX)
            val normalizedSession = suffix.lowercase()
            val decoded = try {
                val blob = decryptedResult.getOrThrow()
                require(normalizedSession.isNotEmpty()) { "Missing sessionId in pending pairing approval shard" }
                decodeSinglePendingPairingApproval(blob.bytes).also { entry ->
                    require(entry.sessionId == normalizedSession) {
                        "Pending pairing approval shard sessionId mismatch: blob=$normalizedSession decoded=${entry.sessionId}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Skipping malformed pending pairing approval shard ${raw.name}: ${t.message}")
                continue
            }
            if (normalizedSession !in bySession) {
                bySession[normalizedSession] = decoded
            }
        }
        return bySession.values.toList()
    }

    internal suspend fun savePendingPairingApproval(approval: PersistedPendingPairingApproval) {
        checkActive()
        val normalized = approval.copy(
            sessionId = approval.sessionId.lowercase(),
            keyPackageEventId = approval.keyPackageEventId.lowercase(),
            keyPackageRef = approval.keyPackageRef.lowercase(),
            deviceGroupId = approval.deviceGroupId.lowercase(),
            welcomeSenderKey = approval.welcomeSenderKey.lowercase(),
            existingDeviceSlot = approval.existingDeviceSlot.lowercase(),
            newDeviceSlot = approval.newDeviceSlot.lowercase(),
            pendingWelcomeEventId = approval.pendingWelcomeEventId?.takeIf { it.isNotBlank() }?.lowercase(),
        )
        val encoded = encodeSinglePendingPairingApproval(normalized)
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            beforePendingPairingContinuationSaveForTest?.invoke()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val existingShards = getBlobsByNameRangeIndividually(
                PENDING_PAIRING_APPROVAL_PREFIX,
                PENDING_PAIRING_APPROVAL_PREFIX_END,
            )
            val otherValidSessions = hashSetOf<String>()
            for ((raw, decryptedResult) in existingShards) {
                val suffix = raw.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX).lowercase()
                if (suffix.isEmpty() || suffix == normalized.sessionId) continue
                val valid = try {
                    val blob = decryptedResult.getOrThrow()
                    decodeSinglePendingPairingApproval(blob.bytes).sessionId == suffix
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (valid) otherValidSessions += suffix
            }
            if (otherValidSessions.size >= MAX_PENDING_PAIRING_APPROVALS) {
                throw PendingPairingCapacityExceededException(
                    "Pending pairing approvals queue at capacity ($MAX_PENDING_PAIRING_APPROVALS)",
                )
            }
            val canonicalName = pendingPairingApprovalBlobName(normalized.sessionId)
            database.withMonotonicStateAdvance {
                checkActive()
                existingShards
                    .map { it.first }
                    .filter {
                        it.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX).lowercase() == normalized.sessionId &&
                            it.name != canonicalName
                    }
                    .forEach { blobDao.deleteIgnoringOwnerCase(owner, it.name) }
                blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, encoded))
            }
        }
    }

    internal suspend fun removePendingPairingApproval(sessionId: HexKey) {
        checkActive()
        val target = sessionId.lowercase()
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val matching = listRawBlobsByNameRange(
                PENDING_PAIRING_APPROVAL_PREFIX,
                PENDING_PAIRING_APPROVAL_PREFIX_END,
            ).filter { it.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX).lowercase() == target }
            if (matching.isEmpty()) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                checkActive()
                matching.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
            }
        }
    }

    internal suspend fun clearPendingPairingApprovals() {
        checkActive()
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val shards = listRawBlobsByNameRange(
                PENDING_PAIRING_APPROVAL_PREFIX,
                PENDING_PAIRING_APPROVAL_PREFIX_END,
            )
            if (shards.isEmpty()) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                checkActive()
                shards.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
            }
        }
    }

    internal suspend fun loadPendingPairingOutbound(): List<PersistedPendingPairingOutbound> {
        val shards = getBlobsByNameRangeIndividually(
            PENDING_PAIRING_OUTBOUND_PREFIX,
            PENDING_PAIRING_OUTBOUND_PREFIX_END,
        )
        val byKey = linkedMapOf<Pair<String, String>, PersistedPendingPairingOutbound>()
        for ((raw, decryptedResult) in shards) {
            val decoded = try {
                val blob = decryptedResult.getOrThrow()
                val (normalizedSession, phaseName) = parsePendingPairingOutboundSuffix(raw.name)
                decodeSinglePendingPairingOutbound(blob.bytes).also { entry ->
                    require(entry.sessionId == normalizedSession && entry.phaseName == phaseName) {
                        "Pending pairing outbound shard mismatch: blob=$normalizedSession:$phaseName decoded=${entry.sessionId}:${entry.phaseName}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Skipping malformed pending pairing outbound shard ${raw.name}: ${t.message}")
                continue
            }
            val key = decoded.sessionId to decoded.phaseName
            if (key !in byKey) {
                byKey[key] = decoded
            }
        }
        return byKey.values.toList()
    }

    internal suspend fun savePendingPairingOutbound(entry: PersistedPendingPairingOutbound) {
        checkActive()
        val normalized = entry.copy(sessionId = entry.sessionId.lowercase())
        val encoded = encodeSinglePendingPairingOutbound(normalized)
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            beforePendingPairingContinuationSaveForTest?.invoke()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val existingShards = getBlobsByNameRangeIndividually(
                PENDING_PAIRING_OUTBOUND_PREFIX,
                PENDING_PAIRING_OUTBOUND_PREFIX_END,
            )
            val targetKey = normalized.sessionId to normalized.phaseName
            val otherValidKeys = hashSetOf<Pair<String, String>>()
            for ((raw, decryptedResult) in existingShards) {
                val parsed = try {
                    val key = parsePendingPairingOutboundSuffix(raw.name)
                    if (key == targetKey) continue
                    val blob = decryptedResult.getOrThrow()
                    val decoded = decodeSinglePendingPairingOutbound(blob.bytes)
                    if (decoded.sessionId == key.first && decoded.phaseName == key.second) key else null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (parsed != null) otherValidKeys += parsed
            }
            if (otherValidKeys.size >= MAX_PENDING_PAIRING_OUTBOUND) {
                throw PendingPairingCapacityExceededException(
                    "Pending pairing outbound queue at capacity ($MAX_PENDING_PAIRING_OUTBOUND)",
                )
            }
            val canonicalName = pendingPairingOutboundBlobName(normalized.sessionId, normalized.phaseName)
            database.withMonotonicStateAdvance {
                checkActive()
                existingShards
                    .map { it.first }
                    .filter { blob ->
                        runCatching { parsePendingPairingOutboundSuffix(blob.name) }.getOrNull() == targetKey &&
                            blob.name != canonicalName
                    }
                    .forEach { blobDao.deleteIgnoringOwnerCase(owner, it.name) }
                blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, encoded))
            }
        }
    }

    internal suspend fun removePendingPairingOutbound(sessionId: HexKey, phaseName: String) {
        checkActive()
        val targetKey = sessionId.lowercase() to phaseName
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val matching = listRawBlobsByNameRange(
                PENDING_PAIRING_OUTBOUND_PREFIX,
                PENDING_PAIRING_OUTBOUND_PREFIX_END,
            ).filter { blob ->
                runCatching { parsePendingPairingOutboundSuffix(blob.name) }.getOrNull() == targetKey
            }
            if (matching.isEmpty()) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                checkActive()
                matching.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
            }
        }
    }

    internal suspend fun removePendingPairingOutboundForSession(sessionId: HexKey) {
        checkActive()
        val target = sessionId.lowercase()
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val matching = listRawBlobsByNameRange(
                PENDING_PAIRING_OUTBOUND_PREFIX,
                PENDING_PAIRING_OUTBOUND_PREFIX_END,
            ).filter { blob ->
                runCatching { parsePendingPairingOutboundSuffix(blob.name) }.getOrNull()?.first == target
            }
            if (matching.isEmpty()) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                checkActive()
                matching.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
            }
        }
    }

    internal suspend fun clearPendingPairingOutbound() {
        checkActive()
        pendingPairingContinuationsMutex.withLock {
            checkActive()
            val blobDao = database.marmotDeviceGroupBlobDao()
            val shards = listRawBlobsByNameRange(
                PENDING_PAIRING_OUTBOUND_PREFIX,
                PENDING_PAIRING_OUTBOUND_PREFIX_END,
            )
            if (shards.isEmpty()) return
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                checkActive()
                shards.forEach { blob -> blobDao.deleteIgnoringOwnerCase(owner, blob.name) }
            }
        }
    }

    suspend fun loadPendingSiblingWelcomes(): List<PendingSiblingWelcome> =
        loadBlob(PENDING_SIBLING_WELCOMES)?.let(::decodePendingSiblingWelcomes).orEmpty()

    suspend fun hasPendingSiblingWelcomeCapacityFor(estimatedPayloadBytes: Int): Boolean {
        val raw = loadBlob(PENDING_SIBLING_WELCOMES)
        val needed = estimatedPayloadBytes.coerceAtLeast(0) + PENDING_SIBLING_WELCOME_OVERHEAD_BYTES
        if (raw == null) return needed <= MAX_SNAPSHOT_BYTES
        val current = decodePendingSiblingWelcomes(raw)
        if (current.size >= MAX_SNAPSHOT_ITEMS) return false
        return raw.size + needed <= MAX_SNAPSHOT_BYTES
    }

    suspend fun savePendingSiblingWelcome(entry: PendingSiblingWelcome) {
        checkActive()
        val normalized = entry.copy(
            groupId = entry.groupId.lowercase(),
            senderSlot = entry.senderSlot.lowercase(),
        )
        database.withMonotonicStateAdvance {
            pendingSiblingWelcomeMutex.withLock {
                checkActive()
                beforePendingSiblingWelcomeSaveForTest?.invoke(normalized)
                val updated = loadPendingSiblingWelcomes().filterNot { it.key == normalized.key } + normalized
                require(updated.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many pending sibling Welcomes: ${updated.size}"
                }
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(owner, PENDING_SIBLING_WELCOMES, encodePendingSiblingWelcomes(updated)),
                )
            }
        }
    }

    suspend fun removePendingSiblingWelcome(key: String) {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingSiblingWelcomeMutex.withLock {
                checkActive()
                val current = loadPendingSiblingWelcomes()
                val remaining = current.filterNot { it.key == key }
                if (remaining.size == current.size) return@withLock false
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIBLING_WELCOMES)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(owner, PENDING_SIBLING_WELCOMES, encodePendingSiblingWelcomes(remaining)),
                    )
                }
                true
            }
        }
    }

    suspend fun clearPendingSiblingWelcomes() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingSiblingWelcomeMutex.withLock {
                checkActive()
                if (loadBlob(PENDING_SIBLING_WELCOMES) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_SIBLING_WELCOMES)
                true
            }
        }
    }

    internal suspend fun loadPendingAppEvents(): List<PendingDeviceGroupAppEvent> =
        loadBlob(PENDING_APP_EVENTS)?.let(::decodePendingAppEvents).orEmpty()

    internal suspend fun hasPendingAppEventCapacityFor(estimatedPayloadBytes: Int): Boolean {
        val raw = loadBlob(PENDING_APP_EVENTS)
        val needed = estimatedPayloadBytes.coerceAtLeast(0) + PENDING_APP_EVENT_OVERHEAD_BYTES
        if (raw == null) return needed <= MAX_SNAPSHOT_BYTES
        val current = decodePendingAppEvents(raw)
        if (current.size >= MAX_SNAPSHOT_ITEMS) return false
        return raw.size + needed <= MAX_SNAPSHOT_BYTES
    }

    internal suspend fun savePendingAppEvent(entry: PendingDeviceGroupAppEvent) {
        checkActive()
        val normalized = entry.copy(
            groupId = entry.groupId.lowercase(),
            senderSlot = entry.senderSlot.lowercase(),
        )
        database.withMonotonicStateAdvance {
            pendingAppEventMutex.withLock {
                checkActive()
                beforePendingAppEventSaveForTest?.invoke(normalized)
                val updated = loadPendingAppEvents().filterNot { it.key == normalized.key } + normalized
                require(updated.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many pending device-group app events: ${updated.size}"
                }
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(owner, PENDING_APP_EVENTS, encodePendingAppEvents(updated)),
                )
            }
        }
    }

    internal suspend fun removePendingAppEvent(key: String) {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
        ) {
            pendingAppEventMutex.withLock {
                checkActive()
                val current = loadPendingAppEvents()
                val remaining = current.filterNot { it.key == key }
                if (remaining.size == current.size) return@withLock false
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_APP_EVENTS)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(owner, PENDING_APP_EVENTS, encodePendingAppEvents(remaining)),
                    )
                }
                true
            }
        }
    }

    internal suspend fun clearPendingAppEvents() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingAppEventMutex.withLock {
                checkActive()
                if (loadBlob(PENDING_APP_EVENTS) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_APP_EVENTS)
                true
            }
        }
    }

    internal suspend fun loadPendingSiblingAdds(): List<PendingSiblingAdd> =
        loadBlob(PENDING_SIBLING_ADDS)?.let(::decodePendingSiblingAdds).orEmpty()

    /**
     * Atomically reserves [entry.keyPackageRef] out of `PRIVATE_KEY_PACKAGES.held` into `used`
     * and records [entry] in `PENDING_SIBLING_ADDS`. Must be called inside the caller's existing
     * `database.withMonotonicStateAdvance` transaction so the reservation, pending follow-through,
     * publish obligation, and broadcast request commit or roll back together.
     */
    internal suspend fun reserveKeyPackageAndSavePendingSiblingAddInTx(
        entry: PendingSiblingAdd,
        now: Long,
    ) {
        checkActive()
        val blobDao = database.marmotDeviceGroupBlobDao()
        val normalized = entry.copy(
            obligationId = entry.obligationId.lowercase(),
            carrierId = entry.carrierId.lowercase(),
            routingId = entry.routingId.lowercase(),
            mlsGroupIdHex = entry.mlsGroupIdHex.lowercase(),
            slot = entry.slot.lowercase(),
            keyPackageRef = entry.keyPackageRef.lowercase(),
        )
        pendingSiblingAddsMutex.withLock {
            checkActive()
            val kpBytes = blobDao.get(owner, PRIVATE_KEY_PACKAGES)?.bytes
                ?: throw IllegalStateException("No private KeyPackages stored for sibling add")
            val kps = PrivateKeyPackages.decode(kpBytes)
            val heldMatch = kps.held.firstOrNull {
                it.ref.equals(normalized.keyPackageRef, ignoreCase = true)
            } ?: throw IllegalStateException(
                "Held private KeyPackage ${normalized.keyPackageRef.take(8)}… is no longer available",
            )
            val updatedHeld = kps.held.filterNot {
                it.ref.equals(normalized.keyPackageRef, ignoreCase = true)
            }
            val alreadyUsed = kps.used.any {
                it.ref.equals(normalized.keyPackageRef, ignoreCase = true)
            }
            val updatedUsed = if (alreadyUsed) {
                kps.used.filter { now < it.notAfter }
            } else {
                kps.used.filter { now < it.notAfter } +
                    PrivateKeyPackages.Ref(heldMatch.ref, heldMatch.notAfter)
            }
            blobDao.upsert(
                MarmotDeviceGroupBlob(
                    owner,
                    PRIVATE_KEY_PACKAGES,
                    kps.copy(held = updatedHeld, used = updatedUsed).encode(),
                ),
            )
            val existing = blobDao.get(owner, PENDING_SIBLING_ADDS)?.bytes
                ?.let(::decodePendingSiblingAdds)
                .orEmpty()
            val updated = existing.filterNot {
                it.obligationId.equals(normalized.obligationId, ignoreCase = true)
            } + normalized
            require(updated.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending sibling adds: ${updated.size}"
            }
            blobDao.upsert(
                MarmotDeviceGroupBlob(owner, PENDING_SIBLING_ADDS, encodePendingSiblingAdds(updated)),
            )
        }
    }

    internal suspend fun removePendingSiblingAdd(obligationId: HexKey) {
        checkActive()
        val target = obligationId.lowercase()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
        ) {
            pendingSiblingAddsMutex.withLock {
                checkActive()
                val current = loadPendingSiblingAdds()
                val remaining = current.filterNot { it.obligationId.equals(target, ignoreCase = true) }
                if (remaining.size == current.size) return@withLock false
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIBLING_ADDS)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(owner, PENDING_SIBLING_ADDS, encodePendingSiblingAdds(remaining)),
                    )
                }
                true
            }
        }
    }

    /**
     * Atomically marks an unconfirmed M9-retained sibling-add commit superseded (clearing
     * `rejectedObligationBytes` and stamping `deletedAt`) and removes its durable
     * [PendingSiblingAdd] continuation in the same transaction so a later relay echo can never
     * recover the old commit without its continuation. Returns `false` without mutating state
     * if the commit was concurrently confirmed.
     */
    internal suspend fun expireM9PendingSiblingAdd(
        obligationId: HexKey,
        carrierId: HexKey,
        expiredAt: kotlin.time.Instant,
    ): Boolean {
        checkActive()
        val target = obligationId.lowercase()
        return database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingSiblingAddsMutex.withLock {
                checkActive()
                val commitDao = database.marmotCommitResultDao()
                val row = commitDao.getMarmotCommitRequestById(carrierId)
                if (row?.confirmedAt != null) return@withLock false
                var txChanged = false
                if (row != null && row.rejectedObligationBytes != null) {
                    commitDao.upsert(
                        row.copy(
                            deletedAt = row.deletedAt ?: expiredAt,
                            rejectedObligationBytes = null,
                            updatedAt = expiredAt,
                        ),
                    )
                    txChanged = true
                }
                val current = loadPendingSiblingAdds()
                val remaining = current.filterNot { it.obligationId.equals(target, ignoreCase = true) }
                if (remaining.size != current.size) {
                    val blobDao = database.marmotDeviceGroupBlobDao()
                    if (remaining.isEmpty()) {
                        blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIBLING_ADDS)
                    } else {
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(owner, PENDING_SIBLING_ADDS, encodePendingSiblingAdds(remaining)),
                        )
                    }
                    txChanged = true
                }
                txChanged
            }
        }
    }

    internal suspend fun clearPendingSiblingAdds() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingSiblingAddsMutex.withLock {
                checkActive()
                if (loadBlob(PENDING_SIBLING_ADDS) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_SIBLING_ADDS)
                true
            }
        }
    }

    internal suspend fun consumeIssuedKeyPackage(ref: HexKey) {
        checkActive()
        database.withMonotonicStateAdvance(shouldAdvance = { it }) {
            pendingSiblingAddsMutex.withLock {
                checkActive()
                val blobDao = database.marmotDeviceGroupBlobDao()
                val kpBytes = blobDao.get(owner, PRIVATE_KEY_PACKAGES)?.bytes ?: return@withLock false
                val current = PrivateKeyPackages.decode(kpBytes)
                val remaining = current.issued.filterNot { it.ref.equals(ref, ignoreCase = true) }
                if (remaining.size == current.issued.size) return@withLock false
                blobDao.upsert(
                    MarmotDeviceGroupBlob(
                        owner,
                        PRIVATE_KEY_PACKAGES,
                        current.copy(issued = remaining).encode(),
                    ),
                )
                true
            }
        }
    }

    internal suspend fun loadPendingOutboundAppEvents(): List<PersistedOutboundAppEvent> =
        loadBlob(PENDING_OUTBOUND_APP_EVENTS)?.let(::decodePendingOutboundAppEvents).orEmpty()

    internal suspend fun savePendingOutboundAppEvents(entries: List<PersistedOutboundAppEvent>) {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
        ) {
            pendingOutboundAppEventsMutex.withLock {
                checkActive()
                beforePendingOutboundAppEventsSaveForTest?.invoke()
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (entries.isEmpty()) {
                    if (loadBlob(PENDING_OUTBOUND_APP_EVENTS) == null) return@withLock false
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
                    true
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_OUTBOUND_APP_EVENTS,
                            encodePendingOutboundAppEvents(entries),
                        ),
                    )
                    true
                }
            }
        }
    }

    internal suspend fun clearPendingOutboundAppEvents() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingOutboundAppEventsMutex.withLock {
                checkActive()
                if (loadBlob(PENDING_OUTBOUND_APP_EVENTS) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
                true
            }
        }
    }

    internal suspend fun loadPendingSignedStateWork(): List<PendingSignedStateWork> =
        loadBlob(PENDING_SIGNED_STATE_WORK)?.let(::decodePendingSignedStateWork).orEmpty()

    internal suspend fun savePendingSignedStateWork(entry: PendingSignedStateWork) {
        checkActive()
        val normalized = entry.copy(
            chatRoomId = entry.chatRoomId.lowercase(),
            targetSlot = entry.targetSlot.lowercase(),
        )
        database.withMonotonicStateAdvance {
            pendingSignedStateWorkMutex.withLock {
                checkActive()
                beforePendingSignedStateWorkSaveForTest?.invoke(normalized)
                val existing = loadPendingSignedStateWork()
                val updated = existing.filterNot { it.key == normalized.key } + normalized
                require(updated.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many pending signed-state work items: ${updated.size}"
                }
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(
                        owner,
                        PENDING_SIGNED_STATE_WORK,
                        encodePendingSignedStateWork(updated),
                    ),
                )
            }
        }
    }

    internal suspend fun removePendingSignedStateWork(key: String) {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
        ) {
            pendingSignedStateWorkMutex.withLock {
                checkActive()
                val current = loadPendingSignedStateWork()
                val remaining = current.filterNot { it.key == key }
                if (remaining.size == current.size) return@withLock false
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_SIGNED_STATE_WORK)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_SIGNED_STATE_WORK,
                            encodePendingSignedStateWork(remaining),
                        ),
                    )
                }
                true
            }
        }
    }

    internal suspend fun clearPendingSignedStateWork() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            pendingSignedStateWorkMutex.withLock {
                checkActive()
                if (loadBlob(PENDING_SIGNED_STATE_WORK) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, PENDING_SIGNED_STATE_WORK)
                true
            }
        }
    }

    internal suspend fun loadInventoryRevisions(): Map<HexKey, Long> =
        loadBlob(INVENTORY_REVISIONS)?.let(::decodeInventoryRevisions).orEmpty()

    internal suspend fun saveInventoryRevision(slot: HexKey, revision: Long) {
        checkActive()
        val normalizedSlot = slot.lowercase()
        database.withMonotonicStateAdvance {
            inventoryRevisionsMutex.withLock {
                checkActive()
                val updated = loadInventoryRevisions().toMutableMap()
                val current = updated[normalizedSlot] ?: 0L
                if (revision > current) {
                    updated[normalizedSlot] = revision
                    database.marmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(owner, INVENTORY_REVISIONS, encodeInventoryRevisions(updated)),
                    )
                }
            }
        }
    }

    internal suspend fun clearInventoryRevisions() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            inventoryRevisionsMutex.withLock {
                checkActive()
                if (loadBlob(INVENTORY_REVISIONS) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, INVENTORY_REVISIONS)
                true
            }
        }
    }

    internal suspend fun loadFrostCustodyState(): FrostCustodyStoreState {
        if (isWorkScrubbed()) return FrostCustodyStoreState()
        return loadBlob(FROST_CUSTODY)?.let(DeviceGroupFrostCustody::decodeStoreState) ?: FrostCustodyStoreState()
    }

    internal suspend fun saveFrostCustodyState(state: FrostCustodyStoreState) {
        if (isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            frostCustodyMutex.withLock {
                if (isWorkScrubbed()) return@withLock
                checkActive()
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(owner, FROST_CUSTODY, DeviceGroupFrostCustody.encodeStoreState(state)),
                )
            }
        }
    }

    internal suspend fun clearFrostCustodyState() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            frostCustodyMutex.withLock {
                checkActive()
                if (loadBlob(FROST_CUSTODY) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, FROST_CUSTODY)
                true
            }
        }
    }

    internal suspend fun loadFrostRemoteSigningState(): FrostRemoteSigningStoreState {
        if (isWorkScrubbed()) return FrostRemoteSigningStoreState()
        return loadBlob(FROST_REMOTE_SIGNING)?.let(DeviceGroupRemoteSigning::decodeStoreState)
            ?: FrostRemoteSigningStoreState()
    }

    internal suspend fun saveFrostRemoteSigningState(state: FrostRemoteSigningStoreState) {
        if (isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            frostRemoteSigningMutex.withLock {
                if (isWorkScrubbed()) return@withLock
                checkActive()
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(
                        owner,
                        FROST_REMOTE_SIGNING,
                        DeviceGroupRemoteSigning.encodeStoreState(state),
                    ),
                )
            }
        }
    }

    internal suspend fun savePendingOutboundAppEventsWithFrostCustody(
        entries: List<PersistedOutboundAppEvent>,
        custodyState: FrostCustodyStoreState,
    ) {
        if (isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            pendingOutboundAppEventsMutex.withLock {
                frostCustodyMutex.withLock {
                    if (isWorkScrubbed()) return@withLock
                    checkActive()
                    val blobDao = database.marmotDeviceGroupBlobDao()
                    if (entries.isEmpty()) {
                        blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
                    } else {
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(
                                owner,
                                PENDING_OUTBOUND_APP_EVENTS,
                                encodePendingOutboundAppEvents(entries),
                            ),
                        )
                    }
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            FROST_CUSTODY,
                            DeviceGroupFrostCustody.encodeStoreState(custodyState),
                        ),
                    )
                }
            }
        }
    }

    internal suspend fun savePendingOutboundAppEventsWithFrostRemoteSigning(
        entries: List<PersistedOutboundAppEvent>,
        remoteState: FrostRemoteSigningStoreState,
    ) {
        if (isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            pendingOutboundAppEventsMutex.withLock {
                frostRemoteSigningMutex.withLock {
                    if (isWorkScrubbed()) return@withLock
                    checkActive()
                    val blobDao = database.marmotDeviceGroupBlobDao()
                    if (entries.isEmpty()) {
                        blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOUND_APP_EVENTS)
                    } else {
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(
                                owner,
                                PENDING_OUTBOUND_APP_EVENTS,
                                encodePendingOutboundAppEvents(entries),
                            ),
                        )
                    }
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            FROST_REMOTE_SIGNING,
                            DeviceGroupRemoteSigning.encodeStoreState(remoteState),
                        ),
                    )
                }
            }
        }
    }

    internal suspend fun saveFrostCustodyAndRemoteSigningState(
        custodyState: FrostCustodyStoreState,
        remoteState: FrostRemoteSigningStoreState,
    ) {
        if (isWorkScrubbed()) return
        checkActive()
        database.withMonotonicStateAdvance {
            frostCustodyMutex.withLock {
                frostRemoteSigningMutex.withLock {
                    if (isWorkScrubbed()) return@withLock
                    checkActive()
                    val blobDao = database.marmotDeviceGroupBlobDao()
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            FROST_CUSTODY,
                            DeviceGroupFrostCustody.encodeStoreState(custodyState),
                        ),
                    )
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            FROST_REMOTE_SIGNING,
                            DeviceGroupRemoteSigning.encodeStoreState(remoteState),
                        ),
                    )
                }
            }
        }
    }

    internal suspend fun clearFrostRemoteSigningState() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            frostRemoteSigningMutex.withLock {
                checkActive()
                if (loadBlob(FROST_REMOTE_SIGNING) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, FROST_REMOTE_SIGNING)
                true
            }
        }
    }

    suspend fun loadCeremonyLeadership(): CeremonyLeadershipConfig =
        loadBlob(CEREMONY_LEADERSHIP)?.let(::decodeCeremonyLeadership) ?: CeremonyLeadershipConfig()

    suspend fun saveCeremonyLeadership(config: CeremonyLeadershipConfig) {
        checkActive()
        val normalized = normalizeCeremonyLeadership(config)
        ceremonyLeadershipMutex.withLock {
            checkActive()
            database.withMonotonicStateAdvance {
                if (normalized.isEmpty()) {
                    database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, CEREMONY_LEADERSHIP)
                } else {
                    database.marmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(owner, CEREMONY_LEADERSHIP, encodeCeremonyLeadership(normalized)),
                    )
                }
            }
        }
    }

    internal suspend fun setCeremonyAnchorSlot(
        slot: HexKey?,
        anchorVersion: Long = 0L,
        authorSlot: HexKey? = null,
    ) {
        checkActive()
        val normalizedSlot = slot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedAuthor = authorSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ceremonyLeadershipMutex.withLock {
            checkActive()
            database.withMonotonicStateAdvance {
                val current = loadCeremonyLeadership()
                val updated = normalizeCeremonyLeadership(
                    current.copy(
                        anchorSlot = normalizedSlot,
                        anchorVersion = if (anchorVersion > 0L) anchorVersion else current.anchorVersion,
                        anchorSetBySlot = normalizedAuthor ?: current.anchorSetBySlot,
                    ),
                )
                if (updated == current) return@withMonotonicStateAdvance
                if (updated.isEmpty()) {
                    database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, CEREMONY_LEADERSHIP)
                } else {
                    database.marmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(owner, CEREMONY_LEADERSHIP, encodeCeremonyLeadership(updated)),
                    )
                }
            }
        }
    }

    internal suspend fun setKeyCustodians(dkgSessionId: HexKey, slots: Set<HexKey>) {
        checkActive()
        val normalizedKey = dkgSessionId.trim().lowercase()
        require(normalizedKey.isNotEmpty()) { "Ceremony custody key id is empty" }
        val normalizedSlots = slots.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
        ceremonyLeadershipMutex.withLock {
            checkActive()
            database.withMonotonicStateAdvance {
                val current = loadCeremonyLeadership()
                val updatedMap = current.custodiansByKey.toMutableMap()
                if (normalizedSlots.isEmpty()) {
                    updatedMap.remove(normalizedKey)
                } else {
                    updatedMap[normalizedKey] = normalizedSlots
                }
                val updated = normalizeCeremonyLeadership(current.copy(custodiansByKey = updatedMap))
                if (updated.isEmpty()) {
                    database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, CEREMONY_LEADERSHIP)
                } else {
                    database.marmotDeviceGroupBlobDao().upsert(
                        MarmotDeviceGroupBlob(owner, CEREMONY_LEADERSHIP, encodeCeremonyLeadership(updated)),
                    )
                }
            }
        }
    }

    /**
     * Atomically reads, transforms, and persists `ceremony_leadership` under
     * [ceremonyLeadershipMutex] so concurrent mutations (such as DKG session pinning vs. router
     * custody sync saves or remote merges) can never clobber each other with stale snapshots.
     */
    internal suspend fun updateCeremonyLeadership(
        transform: (CeremonyLeadershipConfig) -> CeremonyLeadershipConfig,
    ): CeremonyLeadershipConfig {
        checkActive()
        return ceremonyLeadershipMutex.withLock {
            checkActive()
            lateinit var result: CeremonyLeadershipConfig
            database.withMonotonicStateAdvance {
                val current = loadCeremonyLeadership()
                val updated = normalizeCeremonyLeadership(transform(current))
                if (updated != current) {
                    if (updated.isEmpty()) {
                        database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, CEREMONY_LEADERSHIP)
                    } else {
                        database.marmotDeviceGroupBlobDao().upsert(
                            MarmotDeviceGroupBlob(owner, CEREMONY_LEADERSHIP, encodeCeremonyLeadership(updated)),
                        )
                    }
                }
                result = updated
            }
            result
        }
    }

    internal var beforePinDkgSessionSaveForTest: (() -> Unit)? = null

    internal suspend fun pinDkgSessionLeader(
        dkgSessionId: HexKey,
        pin: PinnedDkgLeader,
    ): Boolean = pinDkgSessionLeaderIfUnset(dkgSessionId) { pin }

    /**
     * Atomically loads the latest persisted [CeremonyLeadershipConfig] under
     * [ceremonyLeadershipMutex], invokes [resolvePin] on that exact snapshot so both `slot` and
     * `anchorVersion` come from a single consistent read, merges with any existing pin via
     * [DeviceCeremonyLeadership.mergePinnedDkgLeader], evicts only terminal/missing ceremony
     * sessions at [MAX_CEREMONY_PIN_ITEMS] (failing closed if all 512 pinned sessions are live),
     * and persists the updated blob.
     */
    internal suspend fun pinDkgSessionLeaderIfUnset(
        dkgSessionId: HexKey,
        allowReplaceExisting: Boolean = false,
        resolvePin: (CeremonyLeadershipConfig) -> PinnedDkgLeader?,
    ): Boolean {
        checkActive()
        val normalizedSession = dkgSessionId.trim().lowercase()
        require(normalizedSession.isNotEmpty()) {
            "Ceremony session pin requires non-empty session id"
        }
        return ceremonyLeadershipMutex.withLock {
            checkActive()
            var wrote = false
            database.withMonotonicStateAdvance {
                val current = loadCeremonyLeadership()
                val rawPin = resolvePin(current) ?: return@withMonotonicStateAdvance
                val normalizedPin = PinnedDkgLeader(
                    slot = rawPin.slot.trim().lowercase(),
                    anchorVersion = rawPin.anchorVersion.coerceAtLeast(0L),
                )
                require(normalizedPin.slot.isNotEmpty()) {
                    "Ceremony session pin requires non-empty slot"
                }
                val existing = current.pinnedDkgLeaderBySession[normalizedSession]
                val targetPin = if (existing != null && !allowReplaceExisting) {
                    DeviceCeremonyLeadership.mergePinnedDkgLeader(existing, normalizedPin)
                } else {
                    normalizedPin
                }
                if (existing == targetPin) {
                    return@withMonotonicStateAdvance
                }
                val nextPinned = current.pinnedDkgLeaderBySession.toMutableMap()
                if (nextPinned.size >= MAX_CEREMONY_PIN_ITEMS && !nextPinned.containsKey(normalizedSession)) {
                    // Evict terminal (COMPLETE / FAILED / unknown) ceremony sessions first so active
                    // in-flight ceremonies are never silently unpinned and persisted pin count
                    // never exceeds the wire replication cap (MAX_CEREMONY_PIN_ITEMS = 512).
                    val terminalKeys = nextPinned.keys.filter { existingId ->
                        DeviceCeremonyLeadership.isTerminalCeremonySession(database, existingId, owner) != false
                    }
                    for (key in terminalKeys) {
                        nextPinned.remove(key)
                        if (nextPinned.size < MAX_CEREMONY_PIN_ITEMS) break
                    }
                    check(nextPinned.size < MAX_CEREMONY_PIN_ITEMS) {
                        "Active ceremony session pin capacity ($MAX_CEREMONY_PIN_ITEMS) reached; refusing unreplicable pin"
                    }
                }
                nextPinned[normalizedSession] = targetPin
                val updated = normalizeCeremonyLeadership(current.copy(pinnedDkgLeaderBySession = nextPinned))
                beforePinDkgSessionSaveForTest?.invoke()
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(owner, CEREMONY_LEADERSHIP, encodeCeremonyLeadership(updated)),
                )
                wrote = true
            }
            wrote
        }
    }
    suspend fun loadEpochLeafSlots(): Pair<HexKey, Map<Long, Map<Int, HexKey>>>? {
        beforeLoadEpochLeafSlotsForTest?.invoke()
        return loadBlob(EPOCH_LEAF_SLOTS)?.let(::decodeEpochLeafSlots)
    }

    suspend fun saveEpochLeafSlots(
        groupId: HexKey,
        slotsByEpoch: Map<Long, Map<Int, HexKey>>,
    ) {
        checkActive()
        val normalizedGroupId = groupId.lowercase()
        val trimmed = slotsByEpoch.entries
            .sortedBy { it.key }
            .takeLast(MAX_RETAINED_EPOCHS)
            .associate { (epoch, leafMap) ->
                epoch to leafMap.entries.associate { (leafIndex, slot) -> leafIndex to slot.lowercase() }
            }
        database.withMonotonicStateAdvance {
            epochLeafSlotsMutex.withLock {
                checkActive()
                database.marmotDeviceGroupBlobDao().upsert(
                    MarmotDeviceGroupBlob(
                        owner,
                        EPOCH_LEAF_SLOTS,
                        encodeEpochLeafSlots(normalizedGroupId, trimmed),
                    ),
                )
            }
        }
    }

    suspend fun clearEpochLeafSlots() {
        checkActive()
        database.withMonotonicStateAdvance(
            shouldAdvance = { it },
            requireVerifiedScrubBeforeFinalize = true,
        ) {
            epochLeafSlotsMutex.withLock {
                checkActive()
                if (loadBlob(EPOCH_LEAF_SLOTS) == null) return@withLock false
                database.marmotDeviceGroupBlobDao().deleteIgnoringOwnerCase(owner, EPOCH_LEAF_SLOTS)
                true
            }
        }
    }

    internal suspend fun loadQuarantinedMisfiledRoom(routingId: HexKey): QuarantinedMisfiledRoom? {
        val normalized = routingId.lowercase()
        val blobDao = database.marmotDeviceGroupBlobDao()
        val blobs = blobDao.getByNameRange(
            owner,
            "$QUARANTINED_MISFILED_PREFIX$normalized:",
            "$QUARANTINED_MISFILED_PREFIX$normalized;",
        )
        val legacyBlobs = blobDao.getIgnoringOwnerCase(owner, "$QUARANTINED_MISFILED_PREFIX$normalized")
        if (blobs.isEmpty() && legacyBlobs.isEmpty()) return null
        val seenKeys = hashSetOf<String>()
        val snapshotsByDigest = linkedMapOf<String, QuarantinedMisfiledSnapshot>()
        for (blob in blobs) {
            val (groupId, digest) = parseQuarantinedMisfiledSuffix(blob.name)
            require(groupId == normalized) {
                "Quarantined misfiled routingId mismatch: $groupId != $normalized"
            }
            check(seenKeys.add("$groupId:$digest")) {
                "Duplicate case-variant quarantined misfiled blobs for $groupId:$digest"
            }
            snapshotsByDigest[digest] = decodeQuarantinedMisfiledSnapshot(
                bytes = blob.bytes,
                expectedRoutingId = groupId,
                expectedDigest = digest,
            )
        }
        check(legacyBlobs.size <= 1) {
            "Duplicate case-variant legacy quarantined misfiled blobs for $normalized"
        }
        legacyBlobs.forEach { legacyBlob ->
            decodeLegacyQuarantinedMisfiledRoom(
                bytes = legacyBlob.bytes,
                expectedRoutingId = normalized,
            ).forEach { (snapshot, _) ->
                if (snapshot.digest !in snapshotsByDigest) {
                    snapshotsByDigest[snapshot.digest] = snapshot
                }
            }
        }
        return QuarantinedMisfiledRoom(
            routingId = normalized,
            snapshots = sortQuarantinedSnapshots(snapshotsByDigest.values.toList()),
        )
    }

    data class PreflightRecoveryResult(
        val quarantinedGroupIds: Set<HexKey> = emptySet(),
        val migratedGroupIds: Set<HexKey> = emptySet(),
        val unlinkScrubPendingLocalReset: Boolean = false,
    )

    /** Decode every recovery record before startup can replace it with fresh state. */
    suspend fun preflightRecovery(allowCanonicalizationWrite: Boolean = true) {
        preflightRecoveryWithResult(allowCanonicalizationWrite)
    }

    /** Same as [preflightRecovery], returning quarantined and migrated group IDs for engine reconciliation. */
    internal suspend fun preflightRecoveryWithResult(allowCanonicalizationWrite: Boolean = true): PreflightRecoveryResult {
        val blobDao = database.marmotDeviceGroupBlobDao()
        val scrubFenceBlob = blobDao.get(owner, WORK_SCRUB_FENCE)
        var scrubFencePhase: UnlinkScrubPhase? = null
        if (scrubFenceBlob != null) {
            scrubFencePhase = decodeWorkScrubFence(scrubFenceBlob.bytes)
            unlinkScrubPhase = scrubFencePhase
            workScrubbedUntilRelink = true
            if (allowCanonicalizationWrite) {
                val hasLeftoverScrubbedBlobs =
                    blobDao.get(owner, WORK) != null ||
                        blobDao.get(owner, PENDING_HISTORY_DELIVERIES) != null ||
                        blobDao.get(owner, FROST_CUSTODY) != null ||
                        blobDao.get(owner, FROST_REMOTE_SIGNING) != null ||
                        blobDao.get(owner, CEREMONY_LEADERSHIP) != null ||
                        listRawBlobsByNameRange(PENDING_PAIRING_APPROVAL_PREFIX, PENDING_PAIRING_APPROVAL_PREFIX_END).isNotEmpty() ||
                        listRawBlobsByNameRange(PENDING_PAIRING_OUTBOUND_PREFIX, PENDING_PAIRING_OUTBOUND_PREFIX_END).isNotEmpty() ||
                        blobDao.getByNameRange(owner, HISTORY_META_PREFIX, HISTORY_META_PREFIX_END).isNotEmpty() ||
                        blobDao.getByNameRange(owner, HISTORY_RETRACTION_PREFIX, HISTORY_RETRACTION_PREFIX_END).isNotEmpty() ||
                        blobDao.getByNameRange(owner, PENDING_HISTORY_DELIVERY_PREFIX, PENDING_HISTORY_DELIVERY_PREFIX_END).isNotEmpty() ||
                        blobDao.getByNameRange(owner, KEPT_HISTORY_OVERFLOW_PREFIX, KEPT_HISTORY_OVERFLOW_PREFIX_END).isNotEmpty() ||
                        blobDao.getByNameRange(owner, OVERFLOW_ATTACHMENT_KEY_PREFIX, OVERFLOW_ATTACHMENT_KEY_PREFIX_END).isNotEmpty() ||
                        database.dkgSessionDao().getRunningSessionsFor(owner).isNotEmpty() ||
                        database.dkgSessionDao().getUnapprovedRunningSessionsFor(owner).isNotEmpty() ||
                        database.shareRefreshDao().getRunningSessionsFor(owner).isNotEmpty() ||
                        database.shareRepairDao().getRunningSessionsFor(owner).isNotEmpty()
                if (hasLeftoverScrubbedBlobs) {
                    checkActive()
                    database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                        checkActive()
                        sweepWorkAndHistoryBlobsInTx()
                    }
                }
            }
        }
        val legacyKnownBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        val knownValidators: List<Pair<String, (ByteArray) -> Unit>> = listOf(
            WORK_SCRUB_FENCE to { decodeWorkScrubFence(it) },
            KEY_PACKAGE_ROTATION to ::validateRotationSnapshot,
            PENDING_LINK_WELCOMES to { decodePendingLinkWelcomes(it) },
            PENDING_INBOUND_LINK_WELCOMES to { decodePendingInboundLinkWelcomes(it) },
            PENDING_HISTORY_DELIVERIES to { decodePendingHistoryDeliveries(it) },
            PENDING_SIBLING_WELCOMES to { decodePendingSiblingWelcomes(it) },
            PENDING_APP_EVENTS to { decodePendingAppEvents(it) },
            PENDING_SIBLING_ADDS to { decodePendingSiblingAdds(it) },
            PENDING_OUTBOUND_APP_EVENTS to { decodePendingOutboundAppEvents(it) },
            PENDING_SIGNED_STATE_WORK to { decodePendingSignedStateWork(it) },
            INVENTORY_REVISIONS to { decodeInventoryRevisions(it) },
            FROST_CUSTODY to { DeviceGroupFrostCustody.decodeStoreState(it) },
            FROST_REMOTE_SIGNING to { DeviceGroupRemoteSigning.decodeStoreState(it) },
            CEREMONY_LEADERSHIP to { decodeCeremonyLeadership(it) },
            EPOCH_LEAF_SLOTS to { decodeEpochLeafSlots(it) },
            TRUST to { DeviceGroupTrust.decode(it) },
            PRIVATE_KEY_PACKAGES to { PrivateKeyPackages.decode(it) },
            WORK to { DeviceGroupWork.decode(it) },
            OUTBOX to { DeviceGroupOutbox.decode(it) },
            OUTBOX_RELAYS to { decodeOutboxRelays(it) },
        )
        for ((name, validator) in knownValidators) {
            val blob = blobDao.get(owner, name) ?: continue
            validator(blob.bytes)
            if (blob.ownerPublicKey != owner) {
                legacyKnownBlobs += blob
            }
        }

        val pendingPairingApprovalBlobs = getBlobsByNameRangeIndividually(
            PENDING_PAIRING_APPROVAL_PREFIX,
            PENDING_PAIRING_APPROVAL_PREFIX_END,
        )
        val seenPendingPairingApprovalSessions = hashSetOf<String>()
        val nonCanonicalPendingPairingApprovalShards = mutableListOf<MarmotDeviceGroupBlob>()
        val corruptPendingPairingShards = mutableListOf<MarmotDeviceGroupBlob>()
        for ((raw, decryptedResult) in pendingPairingApprovalBlobs) {
            val suffix = raw.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX)
            val normalizedSession = suffix.lowercase()
            var decryptedBlob: MarmotDeviceGroupBlob? = null
            val valid = try {
                val blob = decryptedResult.getOrThrow()
                require(normalizedSession.isNotEmpty()) {
                    "Missing sessionId in pending pairing approval blob name"
                }
                val decoded = decodeSinglePendingPairingApproval(blob.bytes)
                require(decoded.sessionId == normalizedSession) {
                    "Pending pairing approval sessionId mismatch: blob=$normalizedSession decoded=${decoded.sessionId}"
                }
                check(seenPendingPairingApprovalSessions.add(normalizedSession)) {
                    "Duplicate case-variant pending pairing approval blob for $normalizedSession"
                }
                decryptedBlob = blob
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Quarantining malformed pending pairing approval shard ${raw.name}: ${t.message}")
                corruptPendingPairingShards += raw
                false
            }
            if (valid && decryptedBlob != null && (decryptedBlob.ownerPublicKey != owner || suffix != normalizedSession)) {
                nonCanonicalPendingPairingApprovalShards += decryptedBlob
            }
        }

        val pendingPairingOutboundBlobs = getBlobsByNameRangeIndividually(
            PENDING_PAIRING_OUTBOUND_PREFIX,
            PENDING_PAIRING_OUTBOUND_PREFIX_END,
        )
        val seenPendingPairingOutboundKeys = hashSetOf<Pair<String, String>>()
        val nonCanonicalPendingPairingOutboundShards = mutableListOf<MarmotDeviceGroupBlob>()
        for ((raw, decryptedResult) in pendingPairingOutboundBlobs) {
            var canonicalKey: Pair<String, String>? = null
            var decryptedBlob: MarmotDeviceGroupBlob? = null
            val valid = try {
                val blob = decryptedResult.getOrThrow()
                val parsed = parsePendingPairingOutboundSuffix(raw.name)
                val decoded = decodeSinglePendingPairingOutbound(blob.bytes)
                require(decoded.sessionId == parsed.first && decoded.phaseName == parsed.second) {
                    "Pending pairing outbound mismatch: blob=${parsed.first}:${parsed.second} decoded=${decoded.sessionId}:${decoded.phaseName}"
                }
                check(seenPendingPairingOutboundKeys.add(parsed)) {
                    "Duplicate case-variant pending pairing outbound blob for ${parsed.first}:${parsed.second}"
                }
                canonicalKey = parsed
                decryptedBlob = blob
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Quarantining malformed pending pairing outbound shard ${raw.name}: ${t.message}")
                corruptPendingPairingShards += raw
                false
            }
            if (valid && canonicalKey != null && decryptedBlob != null) {
                val canonicalName = pendingPairingOutboundBlobName(canonicalKey.first, canonicalKey.second)
                if (decryptedBlob.ownerPublicKey != owner || decryptedBlob.name != canonicalName) {
                    nonCanonicalPendingPairingOutboundShards += decryptedBlob
                }
            }
        }

        val historyMetaBlobs = blobDao.getByNameRange(owner, HISTORY_META_PREFIX, HISTORY_META_PREFIX_END)
        val seenHistoryMetaGroups = hashSetOf<String>()
        val nonCanonicalHistoryMetaBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in historyMetaBlobs) {
            val suffix = blob.name.removePrefix(HISTORY_META_PREFIX)
            require(suffix.isNotEmpty()) { "Missing group id in history metadata blob name" }
            val normalizedGroupId = suffix.lowercase()
            check(seenHistoryMetaGroups.add(normalizedGroupId)) {
                "Duplicate case-variant history metadata blobs for $normalizedGroupId"
            }
            decodeHistoryGroupMeta(blob.bytes)
            if (blob.ownerPublicKey != owner || suffix != normalizedGroupId) {
                nonCanonicalHistoryMetaBlobs += blob
            }
        }

        val pendingHistoryShardBlobs = blobDao.getByNameRange(
            owner,
            PENDING_HISTORY_DELIVERY_PREFIX,
            PENDING_HISTORY_DELIVERY_PREFIX_END,
        )
        val seenPendingHistoryIds = hashSetOf<String>()
        val nonCanonicalPendingHistoryShards = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in pendingHistoryShardBlobs) {
            val suffix = blob.name.removePrefix(PENDING_HISTORY_DELIVERY_PREFIX)
            require(suffix.isNotEmpty()) { "Missing event id in pending history delivery blob name" }
            val normalizedId = suffix.lowercase()
            check(seenPendingHistoryIds.add(normalizedId)) {
                "Duplicate case-variant pending history delivery blobs for $normalizedId"
            }
            val decoded = decodeSinglePendingHistoryDelivery(blob.bytes)
            require(decoded.eventId == normalizedId) {
                "Pending history delivery event id mismatch: blob=$normalizedId decoded=${decoded.eventId}"
            }
            if (blob.ownerPublicKey != owner || suffix != normalizedId) {
                nonCanonicalPendingHistoryShards += blob
            }
        }

        val keptOverflowBlobs = blobDao.getByNameRange(
            owner,
            KEPT_HISTORY_OVERFLOW_PREFIX,
            KEPT_HISTORY_OVERFLOW_PREFIX_END,
        )
        val seenKeptOverflowHashes = hashSetOf<String>()
        val nonCanonicalKeptOverflowBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in keptOverflowBlobs) {
            val suffix = blob.name.removePrefix(KEPT_HISTORY_OVERFLOW_PREFIX)
            require(suffix.isNotEmpty()) { "Missing hash in kept history overflow blob name" }
            val normalizedHash = suffix.lowercase()
            check(seenKeptOverflowHashes.add(normalizedHash)) {
                "Duplicate case-variant kept history overflow blobs for $normalizedHash"
            }
            val decoded = decodeKeptHistoryOverflowEntry(blob.bytes)
            require(decoded.hash.toHexKey() == normalizedHash) {
                "Kept history overflow hash mismatch: blob=$normalizedHash decoded=${decoded.hash.toHexKey()}"
            }
            if (blob.ownerPublicKey != owner || suffix != normalizedHash) {
                nonCanonicalKeptOverflowBlobs += blob
            }
        }

        val overflowAttKeyBlobs = blobDao.getByNameRange(
            owner,
            OVERFLOW_ATTACHMENT_KEY_PREFIX,
            OVERFLOW_ATTACHMENT_KEY_PREFIX_END,
        )
        val seenOverflowAttKeys = hashSetOf<Pair<String, String>>()
        val nonCanonicalOverflowAttachmentKeyBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in overflowAttKeyBlobs) {
            val suffix = blob.name.removePrefix(OVERFLOW_ATTACHMENT_KEY_PREFIX)
            val (normalizedChat, normalizedDigest) = parseOverflowAttachmentKeySuffix(blob.name)
            val canonicalPair = normalizedChat to normalizedDigest
            check(seenOverflowAttKeys.add(canonicalPair)) {
                "Duplicate case-variant overflow attachment key blobs for $normalizedChat:$normalizedDigest"
            }
            val decoded = decodeOverflowAttachmentKey(blob.bytes)
            require(
                decoded.chat == normalizedChat && decoded.ciphertextSha256 == normalizedDigest,
            ) {
                "Overflow attachment key mismatch: blob=$normalizedChat:$normalizedDigest decoded=${decoded.chat}:${decoded.ciphertextSha256}"
            }
            if (blob.ownerPublicKey != owner || suffix != "$normalizedChat:$normalizedDigest") {
                nonCanonicalOverflowAttachmentKeyBlobs += blob
            }
        }

        val historyRetractionBlobs = blobDao.getByNameRange(
            owner,
            HISTORY_RETRACTION_PREFIX,
            HISTORY_RETRACTION_PREFIX_END,
        )
        val seenHistoryRetractions = hashSetOf<Triple<String, String, String>>()
        val nonCanonicalHistoryRetractionBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in historyRetractionBlobs) {
            val suffix = blob.name.removePrefix(HISTORY_RETRACTION_PREFIX)
            val parsedSuffix = parseHistoryRetractionSuffix(blob.name)
            check(seenHistoryRetractions.add(parsedSuffix)) {
                "Duplicate case-variant history retraction blobs for ${parsedSuffix.first}:${parsedSuffix.second}:${parsedSuffix.third}"
            }
            val decoded = decodeHistoryRetraction(blob.bytes)
            require(decoded == parsedSuffix) {
                "History retraction mismatch: blob=$parsedSuffix decoded=$decoded"
            }
            if (
                blob.ownerPublicKey != owner ||
                suffix != "${parsedSuffix.first}:${parsedSuffix.second}:${parsedSuffix.third}"
            ) {
                nonCanonicalHistoryRetractionBlobs += blob
            }
        }

        val retainedBlobs = blobDao.getByNameRange(owner, RETAINED_EPOCHS_PREFIX, RETAINED_EPOCHS_PREFIX_END)
        val seenRetainedBlobGroups = hashSetOf<String>()
        val retainedBlobBytesByGroup = hashMapOf<String, ByteArray>()
        val nonCanonicalRetainedBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in retainedBlobs) {
            val suffix = blob.name.removePrefix(RETAINED_EPOCHS_PREFIX)
            require(suffix.isNotEmpty()) { "Missing group id in retained epochs blob name" }
            val normalizedGroupId = suffix.lowercase()
            check(seenRetainedBlobGroups.add(normalizedGroupId)) {
                "Duplicate case-variant retained epochs blobs for $normalizedGroupId"
            }
            decodeRetainedEpochs(blob.bytes)
            retainedBlobBytesByGroup[normalizedGroupId] = blob.bytes
            if (blob.ownerPublicKey != owner || suffix != normalizedGroupId) {
                nonCanonicalRetainedBlobs += blob
            }
        }

        val stateDao = database.marmotDeviceGroupStateDao()
        val seenStateGroups = hashSetOf<String>()
        val nonCanonicalStates = mutableListOf<MarmotDeviceGroupState>()
        val misfiledOrdinaryStates = mutableListOf<MarmotDeviceGroupState>()
        for (row in stateDao.getByOwner(owner)) {
            val normalizedGroupId = row.nostrGroupId.lowercase()
            check(seenStateGroups.add(normalizedGroupId)) {
                "Duplicate case-variant device-group state rows for $normalizedGroupId"
            }
            val stateBytes = row.state
            stateBytes?.let { MlsGroupState.decodeTls(it) }
            row.senderRatchet?.let {
                requireNotNull(OwnSenderRatchet.decodeTlsOrNull(it)) {
                    "Invalid device-group sender ratchet for $normalizedGroupId"
                }
            }
            row.convergenceWindow?.let { validateConvergenceWindow(it) }
            val isMisfiledOrdinary = stateBytes != null && !SiblingRoomMaterializer.isDeviceGroupMlsState(stateBytes)
            if (isMisfiledOrdinary) {
                misfiledOrdinaryStates += row
            } else if (row.ownerPublicKey != owner || row.nostrGroupId != normalizedGroupId) {
                nonCanonicalStates += row
            }
        }

        val retainedDao = database.marmotDeviceGroupRetainedEpochDao()
        val seenLegacyKeys = hashSetOf<Pair<String, Long>>()
        val allLegacyRetainedByGroup = linkedMapOf<String, MutableList<MarmotDeviceGroupRetainedEpoch>>()
        val groupsNeedingLegacyCanonicalization = hashSetOf<String>()
        for (retained in retainedDao.getByOwner(owner)) {
            val normalizedGroupId = retained.nostrGroupId.lowercase()
            check(seenLegacyKeys.add(normalizedGroupId to retained.epoch)) {
                "Duplicate case-variant device-group retained epoch ${retained.epoch} for $normalizedGroupId"
            }
            require(normalizedGroupId !in seenRetainedBlobGroups) {
                "Dual retained-epoch storage conflict for $normalizedGroupId"
            }
            val reader = TlsReader(retained.record)
            val decoded = RetainedEpochSecrets.decodeTls(reader)
            require(!reader.hasRemaining) {
                "Trailing data in device-group retained epoch ${retained.epoch} for $normalizedGroupId"
            }
            require(decoded.epoch == retained.epoch) {
                "Retained epoch mismatch for $normalizedGroupId: row=${retained.epoch} decoded=${decoded.epoch}"
            }
            allLegacyRetainedByGroup.getOrPut(normalizedGroupId) { mutableListOf() }.add(retained)
            if (retained.ownerPublicKey != owner || retained.nostrGroupId != normalizedGroupId) {
                groupsNeedingLegacyCanonicalization += normalizedGroupId
            }
        }

        val quarantinedBlobs = blobDao.getByNameRange(
            owner,
            QUARANTINED_MISFILED_PREFIX,
            QUARANTINED_MISFILED_PREFIX_END,
        )
        val seenQuarantinedKeys = hashSetOf<String>()
        val seenLegacyQuarantinedGroups = hashSetOf<String>()
        val nonCanonicalQuarantinedBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        val legacyQuarantinedBlobs = mutableListOf<LegacyQuarantinedMigration>()
        for (blob in quarantinedBlobs) {
            val suffix = blob.name.removePrefix(QUARANTINED_MISFILED_PREFIX)
            if (':' !in suffix) {
                require(suffix.isNotEmpty()) { "Invalid quarantined misfiled blob name: ${blob.name}" }
                val normalizedGroupId = suffix.lowercase()
                check(seenLegacyQuarantinedGroups.add(normalizedGroupId)) {
                    "Duplicate case-variant legacy quarantined misfiled blobs for $normalizedGroupId"
                }
                legacyQuarantinedBlobs += LegacyQuarantinedMigration(
                    blob = blob,
                    routingId = normalizedGroupId,
                    entries = decodeLegacyQuarantinedMisfiledRoom(
                        bytes = blob.bytes,
                        expectedRoutingId = normalizedGroupId,
                    ),
                )
            } else {
                val (normalizedGroupId, normalizedDigest) = parseQuarantinedMisfiledSuffix(blob.name)
                val canonicalKey = "$normalizedGroupId:$normalizedDigest"
                check(seenQuarantinedKeys.add(canonicalKey)) {
                    "Duplicate case-variant quarantined misfiled blobs for $canonicalKey"
                }
                decodeQuarantinedMisfiledSnapshot(
                    bytes = blob.bytes,
                    expectedRoutingId = normalizedGroupId,
                    expectedDigest = normalizedDigest,
                )
                if (blob.ownerPublicKey != owner || suffix != canonicalKey) {
                    nonCanonicalQuarantinedBlobs += blob
                }
            }
        }

        val quarantinedGroupIds = linkedSetOf<HexKey>()
        val migratedGroupIds = linkedSetOf<HexKey>()
        if (
            allowCanonicalizationWrite && (
                legacyKnownBlobs.isNotEmpty() ||
                corruptPendingPairingShards.isNotEmpty() ||
                nonCanonicalPendingPairingApprovalShards.isNotEmpty() ||
                nonCanonicalPendingPairingOutboundShards.isNotEmpty() ||
                nonCanonicalHistoryMetaBlobs.isNotEmpty() ||
                nonCanonicalPendingHistoryShards.isNotEmpty() ||
                nonCanonicalKeptOverflowBlobs.isNotEmpty() ||
                nonCanonicalOverflowAttachmentKeyBlobs.isNotEmpty() ||
                nonCanonicalHistoryRetractionBlobs.isNotEmpty() ||
                nonCanonicalRetainedBlobs.isNotEmpty() ||
                nonCanonicalQuarantinedBlobs.isNotEmpty() ||
                legacyQuarantinedBlobs.isNotEmpty() ||
                nonCanonicalStates.isNotEmpty() ||
                misfiledOrdinaryStates.isNotEmpty() ||
                groupsNeedingLegacyCanonicalization.isNotEmpty()
            )
        ) {
            checkActive()
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                legacyQuarantinedBlobs.forEach { legacy ->
                    legacy.entries.forEach { (snapshot, encoded) ->
                        val canonicalKey = "${legacy.routingId}:${snapshot.digest}"
                        val canonicalName = quarantinedMisfiledBlobName(legacy.routingId, snapshot.digest)
                        nonCanonicalQuarantinedBlobs
                            .filter {
                                val (g, d) = parseQuarantinedMisfiledSuffix(it.name)
                                "$g:$d" == canonicalKey
                            }
                            .forEach { blobDao.deleteIgnoringOwnerCase(owner, it.name) }
                        nonCanonicalQuarantinedBlobs.removeAll {
                            val (g, d) = parseQuarantinedMisfiledSuffix(it.name)
                            "$g:$d" == canonicalKey
                        }
                        blobDao.deleteIgnoringOwnerCase(owner, canonicalName)
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(
                                ownerPublicKey = owner,
                                name = canonicalName,
                                bytes = encoded,
                            ),
                        )
                    }
                    blobDao.deleteIgnoringOwnerCase(owner, legacy.blob.name)
                    logger.w("Migrated legacy quarantined misfiled room ${legacy.routingId} (${legacy.entries.size} snapshots) to content-addressed blobs")
                }
                for (misfiled in misfiledOrdinaryStates) {
                    val normalizedGroupId = misfiled.nostrGroupId.lowercase()
                    val stateBytes = checkNotNull(misfiled.state)
                    val retainedEpochs = retainedBlobBytesByGroup[normalizedGroupId]?.let(::decodeRetainedEpochs)
                        ?: allLegacyRetainedByGroup[normalizedGroupId]?.map { it.record }.orEmpty()
                    val migrated = if (misfiled.convergenceWindow != null) {
                        false
                    } else {
                        SiblingRoomMaterializer.migrateMisfiledOrdinaryRoomInCurrentTransaction(
                            database = database,
                            ownerPublicKey = owner,
                            routingId = normalizedGroupId,
                            stateBytes = stateBytes,
                            senderRatchet = misfiled.senderRatchet,
                            retainedEpochs = retainedEpochs,
                        )
                    }
                    if (!migrated) {
                        val encoded = encodeQuarantinedMisfiledSnapshot(
                            routingId = normalizedGroupId,
                            stateBytes = stateBytes,
                            senderRatchet = misfiled.senderRatchet,
                            convergenceWindow = misfiled.convergenceWindow,
                            retainedEpochs = retainedEpochs,
                        )
                        val digest = sha256(encoded).toHex().lowercase()
                        val canonicalKey = "$normalizedGroupId:$digest"
                        val canonicalName = quarantinedMisfiledBlobName(normalizedGroupId, digest)
                        nonCanonicalQuarantinedBlobs
                            .filter {
                                val (g, d) = parseQuarantinedMisfiledSuffix(it.name)
                                "$g:$d" == canonicalKey
                            }
                            .forEach { blobDao.deleteIgnoringOwnerCase(owner, it.name) }
                        nonCanonicalQuarantinedBlobs.removeAll {
                            val (g, d) = parseQuarantinedMisfiledSuffix(it.name)
                            "$g:$d" == canonicalKey
                        }
                        blobDao.deleteIgnoringOwnerCase(owner, canonicalName)
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(
                                ownerPublicKey = owner,
                                name = canonicalName,
                                bytes = encoded,
                            ),
                        )
                        logger.w("Quarantined unmigratable misfiled ordinary room $normalizedGroupId ($digest) out of device storage")
                        quarantinedGroupIds += normalizedGroupId
                    } else {
                        migratedGroupIds += normalizedGroupId
                    }
                    stateDao.deleteIgnoringCase(owner, normalizedGroupId)
                    nonCanonicalRetainedBlobs
                        .filter { it.name.removePrefix(RETAINED_EPOCHS_PREFIX).lowercase() == normalizedGroupId }
                        .forEach { blobDao.deleteIgnoringOwnerCase(owner, it.name) }
                    nonCanonicalRetainedBlobs.removeAll {
                        it.name.removePrefix(RETAINED_EPOCHS_PREFIX).lowercase() == normalizedGroupId
                    }
                    blobDao.deleteIgnoringOwnerCase(owner, retainedEpochsBlobName(normalizedGroupId))
                    retainedDao.deleteIgnoringCase(owner, normalizedGroupId)
                    groupsNeedingLegacyCanonicalization.remove(normalizedGroupId)
                }
                legacyKnownBlobs.forEach { blob ->
                    blobDao.upsert(blob.copy(ownerPublicKey = owner))
                }
                corruptPendingPairingShards.forEach { blob ->
                    blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                }
                nonCanonicalPendingPairingApprovalShards.forEach { blob ->
                    val canonicalName = pendingPairingApprovalBlobName(
                        blob.name.removePrefix(PENDING_PAIRING_APPROVAL_PREFIX),
                    )
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalPendingPairingOutboundShards.forEach { blob ->
                    val (sessionId, phaseName) = parsePendingPairingOutboundSuffix(blob.name)
                    val canonicalName = pendingPairingOutboundBlobName(sessionId, phaseName)
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalHistoryMetaBlobs.forEach { blob ->
                    val canonicalName = historyMetaBlobName(blob.name.removePrefix(HISTORY_META_PREFIX))
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalPendingHistoryShards.forEach { blob ->
                    val canonicalName = pendingHistoryDeliveryBlobName(blob.name.removePrefix(PENDING_HISTORY_DELIVERY_PREFIX))
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalKeptOverflowBlobs.forEach { blob ->
                    val canonicalName = keptHistoryOverflowBlobName(blob.name.removePrefix(KEPT_HISTORY_OVERFLOW_PREFIX))
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalOverflowAttachmentKeyBlobs.forEach { blob ->
                    val (chat, digest) = parseOverflowAttachmentKeySuffix(blob.name)
                    val canonicalName = overflowAttachmentKeyBlobName(chat, digest)
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalHistoryRetractionBlobs.forEach { blob ->
                    val (groupId, targetId, authorPub) = parseHistoryRetractionSuffix(blob.name)
                    val canonicalName = historyRetractionBlobName(groupId, targetId, authorPub)
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalRetainedBlobs.forEach { blob ->
                    val canonicalName = retainedEpochsBlobName(blob.name.removePrefix(RETAINED_EPOCHS_PREFIX))
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalQuarantinedBlobs.forEach { blob ->
                    val (groupId, digest) = parseQuarantinedMisfiledSuffix(blob.name)
                    val canonicalName = quarantinedMisfiledBlobName(groupId, digest)
                    if (blob.name != canonicalName) {
                        blobDao.deleteIgnoringOwnerCase(owner, blob.name)
                    }
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, canonicalName, blob.bytes))
                }
                nonCanonicalStates.forEach { row ->
                    stateDao.upsert(row.copy(ownerPublicKey = owner, nostrGroupId = row.nostrGroupId.lowercase()))
                }
                groupsNeedingLegacyCanonicalization.forEach { normalizedGroupId ->
                    retainedDao.deleteIgnoringCase(owner, normalizedGroupId)
                    allLegacyRetainedByGroup.getValue(normalizedGroupId).forEach { row ->
                        retainedDao.upsert(row.copy(ownerPublicKey = owner, nostrGroupId = normalizedGroupId))
                    }
                }
            }
        }
        return PreflightRecoveryResult(
            quarantinedGroupIds = quarantinedGroupIds,
            migratedGroupIds = migratedGroupIds,
            unlinkScrubPendingLocalReset = scrubFencePhase == UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET,
        )
    }

    internal suspend fun migrateMisfiledOrdinaryGroup(
        routingId: String,
        stateBytes: ByteArray,
    ): Boolean {
        checkActive()
        if (SiblingRoomMaterializer.isDeviceGroupMlsState(stateBytes)) return false
        val normalizedGroupId = routingId.lowercase()
        val blobDao = database.marmotDeviceGroupBlobDao()
        val stateDao = database.marmotDeviceGroupStateDao()
        val retainedDao = database.marmotDeviceGroupRetainedEpochDao()
        val joinedAt = coroutineContext[SiblingRoomMaterializer.JoinTimestampContext]?.joinedAt ?: GENESIS_AT
        return database.withMonotonicStateAdvance(
            requireVerifiedScrubBeforeFinalize = true,
            allowDeferredScrubInOuterTx = true,
        ) {
            val existingState = stateDao.getIgnoringCase(owner, normalizedGroupId).firstOrNull()
                ?: return@withMonotonicStateAdvance false
            if (existingState.convergenceWindow != null) {
                logger.w("Refusing live misfiled ordinary migration for $normalizedGroupId: convergence window present")
                return@withMonotonicStateAdvance false
            }
            val retainedBlob = blobDao.getIgnoringOwnerCase(owner, retainedEpochsBlobName(normalizedGroupId)).firstOrNull()
            val retainedEpochs = when {
                retainedBlob != null -> decodeRetainedEpochs(retainedBlob.bytes)
                else -> retainedDao.getIgnoringCase(owner, normalizedGroupId).map { it.record }
            }
            val migrated = SiblingRoomMaterializer.migrateMisfiledOrdinaryRoomInCurrentTransaction(
                database = database,
                ownerPublicKey = owner,
                routingId = normalizedGroupId,
                stateBytes = stateBytes,
                senderRatchet = existingState.senderRatchet,
                retainedEpochs = retainedEpochs,
                joinedAt = joinedAt,
            )
            if (!migrated) return@withMonotonicStateAdvance false
            stateDao.deleteIgnoringCase(owner, normalizedGroupId)
            blobDao.deleteIgnoringOwnerCase(owner, retainedEpochsBlobName(normalizedGroupId))
            retainedDao.deleteIgnoringCase(owner, normalizedGroupId)
            true
        }
    }

    fun config(relays: List<String>, relayProvider: (suspend () -> List<String>)? = null) = MarmotDeviceGroupConfig(
        trustStore = trust,
        privateKeyPackageStore = privateKeyPackages,
        relays = relays,
        relayProvider = relayProvider,
        workStore = marmotWork,
        outboxStore = outbox,
    )

    private class LegacyQuarantinedMigration(
        val blob: MarmotDeviceGroupBlob,
        val routingId: HexKey,
        val entries: List<Pair<QuarantinedMisfiledSnapshot, ByteArray>>,
    )

    companion object {
        private const val TRUST = "trust"
        private const val PRIVATE_KEY_PACKAGES = "private_key_packages"
        private const val WORK = "work"
        private const val WORK_SCRUB_FENCE = "work_scrub_fence"
        private const val WORK_SCRUB_FENCE_LEGACY_V1 = 1
        private const val WORK_SCRUB_FENCE_VERSION = 2
        private const val KEY_PACKAGE_ROTATION = "key_package_rotation"
        private const val PENDING_LINK_WELCOMES = "pending_link_welcomes"
        private const val PENDING_INBOUND_LINK_WELCOMES = "pending_inbound_link_welcomes"
        internal const val PENDING_PAIRING_APPROVAL_PREFIX = "pending_pairing_approval:"
        private const val PENDING_PAIRING_APPROVAL_PREFIX_END = "pending_pairing_approval;"
        internal const val PENDING_PAIRING_OUTBOUND_PREFIX = "pending_pairing_outbound:"
        private const val PENDING_PAIRING_OUTBOUND_PREFIX_END = "pending_pairing_outbound;"
        private const val OUTBOX = "outbox"
        private const val OUTBOX_RELAYS = "outbox_relays"
        private const val PENDING_SIBLING_WELCOMES = "pending_sibling_welcomes"
        internal const val OUTBOUND_APP_ACK_NONE = 0
        internal const val OUTBOUND_APP_ACK_HEARTBEAT = 1
        internal const val OUTBOUND_APP_ACK_PQ_SEED = 2
        internal const val SIGNED_STATE_WORK_PUSH = 1
        internal const val SIGNED_STATE_WORK_REQUEST = 2
        private const val PENDING_APP_EVENTS = "pending_app_events"
        private const val PENDING_SIBLING_ADDS = "pending_sibling_adds"
        private const val PENDING_OUTBOUND_APP_EVENTS = "pending_outbound_app_events"
        private const val PENDING_SIGNED_STATE_WORK = "pending_signed_state_work"
        private const val INVENTORY_REVISIONS = "inventory_revisions"
        private const val FROST_CUSTODY = "frost_custody"
        private const val FROST_REMOTE_SIGNING = "frost_remote_signing"
        private const val CEREMONY_LEADERSHIP = "ceremony_leadership"
        private const val EPOCH_LEAF_SLOTS = "epoch_leaf_slots"
        private const val PENDING_HISTORY_DELIVERIES = "pending_history_deliveries"
        private const val PENDING_HISTORY_DELIVERY_PREFIX = "pending_history_delivery:"
        private const val PENDING_HISTORY_DELIVERY_PREFIX_END = "pending_history_delivery;"
        private const val KEPT_HISTORY_OVERFLOW_PREFIX = "kept_history_overflow:"
        private const val KEPT_HISTORY_OVERFLOW_PREFIX_END = "kept_history_overflow;"
        private const val OVERFLOW_ATTACHMENT_KEY_PREFIX = "overflow_attachment_key:"
        private const val OVERFLOW_ATTACHMENT_KEY_PREFIX_END = "overflow_attachment_key;"
        private const val RETAINED_EPOCHS_PREFIX = "retained_epochs:"
        private const val RETAINED_EPOCHS_PREFIX_END = "retained_epochs;"
        private const val HISTORY_META_PREFIX = "history_meta:"
        private const val HISTORY_META_PREFIX_END = "history_meta;"
        private const val HISTORY_RETRACTION_PREFIX = "history_retraction:"
        private const val HISTORY_RETRACTION_PREFIX_END = "history_retraction;"
        private const val QUARANTINED_MISFILED_PREFIX = "quarantined_misfiled_room:"
        private const val QUARANTINED_MISFILED_PREFIX_END = "quarantined_misfiled_room;"
        private const val ROTATION_SNAPSHOT_VERSION = 5
        private const val PENDING_WELCOMES_VERSION = 1
        private const val PENDING_INBOUND_LINK_WELCOMES_VERSION = 1
        private const val PENDING_PAIRING_APPROVALS_VERSION = 1
        private const val PENDING_PAIRING_OUTBOUND_VERSION = 1
        private const val OUTBOX_RELAYS_VERSION = 1
        private const val PENDING_SIBLING_WELCOMES_VERSION = 2
        private const val PENDING_APP_EVENTS_VERSION = 2
        private const val PENDING_SIBLING_ADDS_VERSION = 1
        private const val PENDING_OUTBOUND_APP_EVENTS_VERSION = 1
        private const val PENDING_SIGNED_STATE_WORK_VERSION = 1
        private const val INVENTORY_REVISIONS_VERSION = 1
        private const val CEREMONY_LEADERSHIP_VERSION_V1 = 1
        private const val CEREMONY_LEADERSHIP_VERSION_V2 = 2
        private const val CEREMONY_LEADERSHIP_VERSION_V3 = 3
        private const val CEREMONY_LEADERSHIP_VERSION_V4 = 4
        private const val CEREMONY_LEADERSHIP_VERSION_V5 = 5
        private const val CEREMONY_LEADERSHIP_VERSION = 6
        private const val EPOCH_LEAF_SLOTS_VERSION = 1
        private const val QUARANTINED_MISFILED_VERSION = 1
        private const val LEGACY_QUARANTINED_MISFILED_V2_VERSION = 2
        private const val LEGACY_MAX_QUARANTINED_SNAPSHOTS = 16
        private const val PENDING_HISTORY_DELIVERIES_VERSION = 1
        private const val SINGLE_PENDING_HISTORY_DELIVERY_VERSION = 1
        private const val KEPT_HISTORY_OVERFLOW_VERSION = 1
        private const val OVERFLOW_ATTACHMENT_KEY_VERSION = 1
        private const val HISTORY_META_VERSION = 1
        private const val HISTORY_RETRACTION_VERSION = 1
        private const val INCOMPLETE_FLAG_EXPORT_TRUNCATED = 0x01
        private const val INCOMPLETE_FLAG_META_EVICTED = 0x02
        private const val INCOMPLETE_FLAGS_MASK = INCOMPLETE_FLAG_EXPORT_TRUNCATED or INCOMPLETE_FLAG_META_EVICTED
        private const val MAX_PENDING_INBOUND_LINK_WELCOMES = 8
        internal const val MAX_PENDING_PAIRING_APPROVALS = 8
        internal const val MAX_PENDING_PAIRING_OUTBOUND = 16
        private const val MAX_OUTBOX_RELAY_ENTRIES = 512
        private const val MAX_RELAYS_PER_OUTBOX_ENTRY = 64
        internal const val MAX_PENDING_HISTORY_DELIVERIES = 256
        internal const val MAX_PENDING_HISTORY_TOTAL_BYTES = 16L * 1024L * 1024L
        internal const val MAX_KEPT_HISTORY_OVERFLOW = 2048
        internal const val MAX_HISTORY_META_ENTRIES = 16_384
        private const val RETAINED_EPOCHS_VERSION = 1
        private const val MAX_SNAPSHOT_ITEMS = 4096
        internal const val MAX_CEREMONY_PIN_ITEMS = CeremonyCustodyPayloadV1.MAX_HELD_KEYS
        private const val MAX_RETAINED_EPOCHS = 64
        private const val PENDING_SIBLING_WELCOME_OVERHEAD_BYTES = 512
        private const val PENDING_APP_EVENT_OVERHEAD_BYTES = 256
        internal const val MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024
        internal const val MAX_QUARANTINED_MISFILED_BYTES = 4 * MAX_SNAPSHOT_BYTES + 65_536

        private fun retainedEpochsBlobName(groupId: String): String = "$RETAINED_EPOCHS_PREFIX${groupId.lowercase()}"

        private fun quarantinedMisfiledBlobName(groupId: String, digest: String): String =
            "$QUARANTINED_MISFILED_PREFIX${groupId.lowercase()}:${digest.lowercase()}"

        private fun parseQuarantinedMisfiledSuffix(blobName: String): Pair<String, String> {
            val suffix = blobName.removePrefix(QUARANTINED_MISFILED_PREFIX)
            val colonIdx = suffix.lastIndexOf(':')
            require(colonIdx > 0 && colonIdx < suffix.lastIndex) {
                "Invalid quarantined misfiled blob name: $blobName"
            }
            val groupId = suffix.substring(0, colonIdx).lowercase()
            val digest = suffix.substring(colonIdx + 1).lowercase()
            require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' }) {
                "Invalid quarantined misfiled digest in blob name: $blobName"
            }
            return groupId to digest
        }

        private fun retainedEpochNumber(retainedBytes: ByteArray): Long {
            val reader = TlsReader(retainedBytes)
            val epoch = RetainedEpochSecrets.decodeTls(reader).epoch
            require(!reader.hasRemaining) {
                "Trailing data in quarantined misfiled retained epoch $epoch"
            }
            return epoch
        }

        private fun ratchetRank(ratchetBytes: ByteArray?): Triple<Long, Int, Int> {
            val decoded = ratchetBytes?.let(OwnSenderRatchet::decodeTlsOrNull)
                ?: return Triple(-1L, -1, -1)
            return Triple(decoded.epoch, decoded.applicationGeneration, decoded.handshakeGeneration)
        }

        private fun compareRatchetRank(a: Triple<Long, Int, Int>, b: Triple<Long, Int, Int>): Int {
            if (a.first != b.first) return a.first.compareTo(b.first)
            if (a.second != b.second) return a.second.compareTo(b.second)
            return a.third.compareTo(b.third)
        }

        private fun sortQuarantinedSnapshots(
            snapshots: List<QuarantinedMisfiledSnapshot>,
        ): List<QuarantinedMisfiledSnapshot> = snapshots.sortedWith { a, b ->
            val epochCmp = b.epoch.compareTo(a.epoch)
            if (epochCmp != 0) return@sortedWith epochCmp
            val ratchetCmp = compareRatchetRank(ratchetRank(b.senderRatchet), ratchetRank(a.senderRatchet))
            if (ratchetCmp != 0) return@sortedWith ratchetCmp
            val convCmp = (if (b.convergenceWindow != null) 1 else 0).compareTo(if (a.convergenceWindow != null) 1 else 0)
            if (convCmp != 0) return@sortedWith convCmp
            val retainedCmp = b.retainedEpochs.size.compareTo(a.retainedEpochs.size)
            if (retainedCmp != 0) return@sortedWith retainedCmp
            b.digest.compareTo(a.digest)
        }

        private fun serializeQuarantinedMisfiledSnapshotV1(
            normalizedRoutingId: String,
            stateBytes: ByteArray,
            senderRatchet: ByteArray?,
            convergenceWindow: ByteArray?,
            retainedEpochs: List<ByteArray>,
        ): ByteArray {
            val writer = TlsWriter()
            writer.putUint16(QUARANTINED_MISFILED_VERSION)
            writer.putOpaque2(normalizedRoutingId.encodeToByteArray())
            writer.putOpaque4(stateBytes)
            if (senderRatchet != null) {
                writer.putUint16(1)
                writer.putOpaque4(senderRatchet)
            } else {
                writer.putUint16(0)
            }
            if (convergenceWindow != null) {
                writer.putUint16(1)
                writer.putOpaque4(convergenceWindow)
            } else {
                writer.putUint16(0)
            }
            writer.putUint32(retainedEpochs.size.toLong())
            retainedEpochs.forEach { writer.putOpaque4(it) }
            return writer.toByteArray().also {
                require(it.size <= MAX_QUARANTINED_MISFILED_BYTES) {
                    "Quarantined misfiled snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun historyMetaBlobName(groupId: String): String = "$HISTORY_META_PREFIX${groupId.lowercase()}"

        private fun pendingHistoryDeliveryBlobName(eventId: String): String =
            "$PENDING_HISTORY_DELIVERY_PREFIX${eventId.lowercase()}"

        private fun keptHistoryOverflowBlobName(hashHex: String): String =
            "$KEPT_HISTORY_OVERFLOW_PREFIX${hashHex.lowercase()}"

        private fun isHex64(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        private fun overflowAttachmentKeyBlobName(chat: String, ciphertextSha256: String): String =
            "$OVERFLOW_ATTACHMENT_KEY_PREFIX${chat.lowercase()}:${ciphertextSha256.lowercase()}"

        private fun parseOverflowAttachmentKeySuffix(blobName: String): Pair<String, String> {
            val suffix = blobName.removePrefix(OVERFLOW_ATTACHMENT_KEY_PREFIX)
            val colonIdx = suffix.lastIndexOf(':')
            require(colonIdx > 0 && colonIdx < suffix.lastIndex) {
                "Invalid overflow attachment key blob name: $blobName"
            }
            val chat = suffix.substring(0, colonIdx).lowercase()
            val digest = suffix.substring(colonIdx + 1).lowercase()
            require(chat.isNotEmpty() && isHex64(digest)) {
                "Invalid overflow attachment key suffix in blob name: $blobName"
            }
            return chat to digest
        }

        private fun encodeOverflowAttachmentKey(key: DeviceGroupWork.AttachmentKey): ByteArray {
            val chat = key.chat.lowercase()
            val digest = key.ciphertextSha256.lowercase()
            val fileKey = key.fileKey.lowercase()
            require(chat.isNotEmpty()) { "Overflow attachment key chat is empty" }
            require(isHex64(digest)) { "Invalid overflow attachment ciphertextSha256" }
            require(isHex64(fileKey)) { "Invalid overflow attachment fileKey" }
            val writer = TlsWriter()
            writer.putUint16(OVERFLOW_ATTACHMENT_KEY_VERSION)
            writer.putOpaque2(chat.encodeToByteArray())
            writer.putOpaque2(digest.encodeToByteArray())
            writer.putOpaque2(fileKey.encodeToByteArray())
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Overflow attachment key exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeOverflowAttachmentKey(bytes: ByteArray): DeviceGroupWork.AttachmentKey {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Overflow attachment key exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == OVERFLOW_ATTACHMENT_KEY_VERSION) {
                "Unsupported overflow attachment key snapshot"
            }
            val chat = reader.readOpaque2().decodeToString().lowercase()
            val digest = reader.readOpaque2().decodeToString().lowercase()
            val fileKey = reader.readOpaque2().decodeToString().lowercase()
            require(!reader.hasRemaining) { "Trailing data in overflow attachment key snapshot" }
            require(chat.isNotEmpty() && isHex64(digest) && isHex64(fileKey)) {
                "Invalid overflow attachment key fields"
            }
            return DeviceGroupWork.AttachmentKey(
                chat = chat,
                ciphertextSha256 = digest,
                fileKey = fileKey,
            )
        }

        private fun historyRetractionBlobName(
            groupId: String,
            targetEventId: String,
            authorPubKey: String,
        ): String = "$HISTORY_RETRACTION_PREFIX${groupId.lowercase()}:${targetEventId.lowercase()}:${authorPubKey.lowercase()}"

        private fun parseHistoryRetractionSuffix(blobName: String): Triple<String, String, String> {
            val suffix = blobName.removePrefix(HISTORY_RETRACTION_PREFIX)
            val parts = suffix.split(':')
            require(parts.size == 3) { "Invalid history retraction blob name: $blobName" }
            val groupId = parts[0].lowercase()
            val targetId = parts[1].lowercase()
            val authorPubKey = parts[2].lowercase()
            require(groupId.isNotEmpty() && isHex64(targetId) && isHex64(authorPubKey)) {
                "Invalid history retraction fields in blob name: $blobName"
            }
            return Triple(groupId, targetId, authorPubKey)
        }

        private fun encodeHistoryRetraction(
            groupId: String,
            targetEventId: String,
            authorPubKey: String,
        ): ByteArray {
            val normalizedGroupId = groupId.lowercase()
            val normalizedTargetId = targetEventId.lowercase()
            val normalizedAuthor = authorPubKey.lowercase()
            require(normalizedGroupId.isNotEmpty()) { "History retraction groupId is empty" }
            require(isHex64(normalizedTargetId)) { "Invalid history retraction targetEventId" }
            require(isHex64(normalizedAuthor)) { "Invalid history retraction authorPubKey" }
            val writer = TlsWriter()
            writer.putUint16(HISTORY_RETRACTION_VERSION)
            writer.putOpaque2(normalizedGroupId.encodeToByteArray())
            writer.putOpaque2(normalizedTargetId.encodeToByteArray())
            writer.putOpaque2(normalizedAuthor.encodeToByteArray())
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "History retraction exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeHistoryRetraction(bytes: ByteArray): Triple<String, String, String> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "History retraction exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == HISTORY_RETRACTION_VERSION) {
                "Unsupported history retraction snapshot"
            }
            val groupId = reader.readOpaque2().decodeToString().lowercase()
            val targetId = reader.readOpaque2().decodeToString().lowercase()
            val authorPubKey = reader.readOpaque2().decodeToString().lowercase()
            require(!reader.hasRemaining) { "Trailing data in history retraction snapshot" }
            require(groupId.isNotEmpty() && isHex64(targetId) && isHex64(authorPubKey)) {
                "Invalid history retraction fields"
            }
            return Triple(groupId, targetId, authorPubKey)
        }

        private fun trimBoundedMap(
            map: LinkedHashMap<String, Long>,
            maxSize: Int,
        ): Pair<Map<String, Long>, Boolean> {
            var evicted = false
            while (map.size > maxSize) {
                val oldest = map.keys.firstOrNull() ?: break
                map.remove(oldest)
                evicted = true
            }
            return map to evicted
        }

        private fun encodeSinglePendingHistoryDelivery(entry: PendingHistoryDelivery): ByteArray {
            val writer = TlsWriter()
            writer.putUint16(SINGLE_PENDING_HISTORY_DELIVERY_VERSION)
            writer.putOpaque2(entry.eventId.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.chatNostrGroupId.lowercase().encodeToByteArray())
            require(entry.relays.size <= MAX_SNAPSHOT_ITEMS) { "Too many history delivery relays: ${entry.relays.size}" }
            writer.putUint32(entry.relays.size.toLong())
            entry.relays.forEach { relay -> writer.putOpaque2(relay.encodeToByteArray()) }
            writer.putUint64(entry.expiresAt)
            writer.putOpaque4(entry.eventJson.encodeToByteArray())
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending history delivery exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeSinglePendingHistoryDelivery(bytes: ByteArray): PendingHistoryDelivery {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending history delivery exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == SINGLE_PENDING_HISTORY_DELIVERY_VERSION) {
                "Unsupported pending history delivery snapshot"
            }
            val eventId = reader.readOpaque2().decodeToString().lowercase()
            val chatNostrGroupId = reader.readOpaque2().decodeToString().lowercase()
            val relayCount = reader.readUint32().toInt()
            require(relayCount in 0..MAX_SNAPSHOT_ITEMS) { "Invalid history delivery relay count: $relayCount" }
            val relays = List(relayCount) { reader.readOpaque2().decodeToString() }
            val expiresAt = reader.readUint64()
            val eventJson = reader.readOpaque4().decodeToString()
            require(Event.fromJson(eventJson) is GroupEvent) {
                "Pending history delivery is not a GroupEvent"
            }
            require(!reader.hasRemaining) { "Trailing data in pending history delivery snapshot" }
            return PendingHistoryDelivery(
                eventId = eventId,
                chatNostrGroupId = chatNostrGroupId,
                relays = relays,
                expiresAt = expiresAt,
                eventJson = eventJson,
            )
        }

        private fun encodeKeptHistoryOverflowEntry(entry: DeviceGroupWork.KeptDelivery): ByteArray {
            require(entry.key.size == 32 && entry.hash.size == 32) {
                "Invalid kept history overflow key or hash length"
            }
            require(HistoryDelivery.parse(entry.content) != null) {
                "Invalid HistoryDelivery content in kept history overflow"
            }
            val writer = TlsWriter()
            writer.putUint16(KEPT_HISTORY_OVERFLOW_VERSION)
            writer.putOpaque4(entry.content.encodeToByteArray())
            writer.putBytes(entry.key)
            writer.putBytes(entry.hash)
            writer.putUint64(entry.readAt)
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Kept history overflow entry exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeKeptHistoryOverflowEntry(bytes: ByteArray): DeviceGroupWork.KeptDelivery {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Kept history overflow entry exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == KEPT_HISTORY_OVERFLOW_VERSION) {
                "Unsupported kept history overflow snapshot"
            }
            val content = reader.readOpaque4().decodeToString()
            val key = reader.readBytes(32)
            val hash = reader.readBytes(32)
            val readAt = reader.readUint64()
            require(!reader.hasRemaining) { "Trailing data in kept history overflow snapshot" }
            require(HistoryDelivery.parse(content) != null) {
                "Invalid HistoryDelivery content in kept history overflow"
            }
            return DeviceGroupWork.KeptDelivery(content = content, key = key, hash = hash, readAt = readAt)
        }

        private fun encodePendingHistoryDeliveries(entries: List<PendingHistoryDelivery>): ByteArray {
            require(entries.size <= MAX_PENDING_HISTORY_DELIVERIES) {
                "Too many pending history deliveries: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_HISTORY_DELIVERIES_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                writer.putOpaque2(entry.eventId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.chatNostrGroupId.lowercase().encodeToByteArray())
                require(entry.relays.size <= MAX_SNAPSHOT_ITEMS) { "Too many history delivery relays: ${entry.relays.size}" }
                writer.putUint32(entry.relays.size.toLong())
                entry.relays.forEach { relay -> writer.putOpaque2(relay.encodeToByteArray()) }
                writer.putUint64(entry.expiresAt)
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending history deliveries snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingHistoryDeliveries(bytes: ByteArray): List<PendingHistoryDelivery> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending history deliveries snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_HISTORY_DELIVERIES_VERSION) {
                "Unsupported pending history deliveries snapshot"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_PENDING_HISTORY_DELIVERIES) {
                "Invalid pending history deliveries count: $count"
            }
            val entries = List(count) {
                val eventId = reader.readOpaque2().decodeToString().lowercase()
                val chatNostrGroupId = reader.readOpaque2().decodeToString().lowercase()
                val relayCount = reader.readUint32().toInt()
                require(relayCount in 0..MAX_SNAPSHOT_ITEMS) { "Invalid history delivery relay count: $relayCount" }
                val relays = List(relayCount) { reader.readOpaque2().decodeToString() }
                val expiresAt = reader.readUint64()
                val eventJson = reader.readOpaque4().decodeToString()
                require(Event.fromJson(eventJson) is GroupEvent) {
                    "Pending history delivery is not a GroupEvent"
                }
                PendingHistoryDelivery(
                    eventId = eventId,
                    chatNostrGroupId = chatNostrGroupId,
                    relays = relays,
                    expiresAt = expiresAt,
                    eventJson = eventJson,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending history deliveries snapshot" }
            return entries
        }

        private fun encodeHistoryGroupMeta(meta: HistoryGroupMeta): ByteArray {
            require(meta.epochs.size <= MAX_HISTORY_META_ENTRIES) { "Too many history epoch entries: ${meta.epochs.size}" }
            require(meta.expiries.size <= MAX_HISTORY_META_ENTRIES) { "Too many history expiry entries: ${meta.expiries.size}" }
            val writer = TlsWriter()
            writer.putUint16(HISTORY_META_VERSION)
            val incompleteFlags = (if (meta.exportTruncated) INCOMPLETE_FLAG_EXPORT_TRUNCATED else 0) or
                (if (meta.metaEvicted) INCOMPLETE_FLAG_META_EVICTED else 0)
            writer.putUint8(incompleteFlags)
            writer.putUint32(meta.epochs.size.toLong())
            meta.epochs.forEach { (id, epoch) ->
                writer.putOpaque2(id.lowercase().encodeToByteArray())
                writer.putUint64(epoch)
            }
            writer.putUint32(meta.expiries.size.toLong())
            meta.expiries.forEach { (id, expiresAt) ->
                writer.putOpaque2(id.lowercase().encodeToByteArray())
                writer.putUint64(expiresAt)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "History metadata snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeHistoryGroupMeta(bytes: ByteArray): HistoryGroupMeta {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "History metadata snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == HISTORY_META_VERSION) { "Unsupported history metadata snapshot" }
            val incompleteFlag = reader.readUint8()
            require(incompleteFlag in 0..INCOMPLETE_FLAGS_MASK) { "Invalid history incomplete flag: $incompleteFlag" }
            val epochCount = reader.readUint32().toInt()
            require(epochCount in 0..MAX_HISTORY_META_ENTRIES) { "Invalid history epoch count: $epochCount" }
            val epochs = LinkedHashMap<String, Long>(epochCount)
            repeat(epochCount) {
                val id = reader.readOpaque2().decodeToString().lowercase()
                val epoch = reader.readUint64()
                epochs[id] = epoch
            }
            val expiryCount = reader.readUint32().toInt()
            require(expiryCount in 0..MAX_HISTORY_META_ENTRIES) { "Invalid history expiry count: $expiryCount" }
            val expiries = LinkedHashMap<String, Long>(expiryCount)
            repeat(expiryCount) {
                val id = reader.readOpaque2().decodeToString().lowercase()
                val expiresAt = reader.readUint64()
                expiries[id] = expiresAt
            }
            require(!reader.hasRemaining) { "Trailing data in history metadata snapshot" }
            return HistoryGroupMeta(
                epochs = epochs,
                expiries = expiries,
                exportTruncated = (incompleteFlag and INCOMPLETE_FLAG_EXPORT_TRUNCATED) != 0,
                metaEvicted = (incompleteFlag and INCOMPLETE_FLAG_META_EVICTED) != 0,
            )
        }

        private fun encodeQuarantinedMisfiledSnapshot(
            routingId: HexKey,
            stateBytes: ByteArray,
            senderRatchet: ByteArray?,
            convergenceWindow: ByteArray?,
            retainedEpochs: List<ByteArray>,
        ): ByteArray {
            val normalizedRoutingId = routingId.lowercase()
            require(normalizedRoutingId.isNotEmpty()) { "Quarantined misfiled room routingId is empty" }
            require(stateBytes.size <= MAX_SNAPSHOT_BYTES) {
                "Quarantined misfiled state exceeds maximum size: ${stateBytes.size}"
            }
            MlsGroupState.decodeTls(stateBytes)
            senderRatchet?.let { ratchet ->
                require(ratchet.size <= MAX_SNAPSHOT_BYTES) {
                    "Quarantined misfiled sender ratchet exceeds maximum size: ${ratchet.size}"
                }
                requireNotNull(OwnSenderRatchet.decodeTlsOrNull(ratchet)) {
                    "Invalid quarantined misfiled sender ratchet for $normalizedRoutingId"
                }
            }
            convergenceWindow?.let { validateConvergenceWindow(it) }
            require(retainedEpochs.size <= MAX_RETAINED_EPOCHS) {
                "Too many quarantined misfiled retained epochs: ${retainedEpochs.size}"
            }
            retainedEpochs.forEach { retained ->
                retainedEpochNumber(retained)
            }
            return serializeQuarantinedMisfiledSnapshotV1(
                normalizedRoutingId = normalizedRoutingId,
                stateBytes = stateBytes,
                senderRatchet = senderRatchet,
                convergenceWindow = convergenceWindow,
                retainedEpochs = retainedEpochs,
            )
        }

        private fun decodeQuarantinedSnapshotBody(
            reader: TlsReader,
            routingId: String,
            knownDigest: String? = null,
        ): Pair<QuarantinedMisfiledSnapshot, ByteArray> {
            val state = reader.readOpaque4()
            require(state.size <= MAX_SNAPSHOT_BYTES) {
                "Quarantined misfiled state exceeds maximum size: ${state.size}"
            }
            val decodedState = MlsGroupState.decodeTls(state)
            val hasRatchet = reader.readUint16()
            require(hasRatchet == 0 || hasRatchet == 1) { "Invalid quarantined ratchet flag: $hasRatchet" }
            val senderRatchet = if (hasRatchet == 1) {
                reader.readOpaque4().also { ratchet ->
                    require(ratchet.size <= MAX_SNAPSHOT_BYTES) {
                        "Quarantined misfiled sender ratchet exceeds maximum size: ${ratchet.size}"
                    }
                    requireNotNull(OwnSenderRatchet.decodeTlsOrNull(ratchet)) {
                        "Invalid quarantined misfiled sender ratchet for $routingId"
                    }
                }
            } else {
                null
            }
            val hasConvergence = reader.readUint16()
            require(hasConvergence == 0 || hasConvergence == 1) {
                "Invalid quarantined convergence flag: $hasConvergence"
            }
            val convergenceWindow = if (hasConvergence == 1) {
                reader.readOpaque4().also(::validateConvergenceWindow)
            } else {
                null
            }
            val retainedCount = reader.readUint32().toInt()
            require(retainedCount in 0..MAX_RETAINED_EPOCHS) {
                "Invalid quarantined misfiled retained epochs count: $retainedCount"
            }
            val retainedEpochs = List(retainedCount) {
                reader.readOpaque4().also { retainedEpochNumber(it) }
            }
            val encoded = if (knownDigest == null) {
                serializeQuarantinedMisfiledSnapshotV1(
                    normalizedRoutingId = routingId,
                    stateBytes = state,
                    senderRatchet = senderRatchet,
                    convergenceWindow = convergenceWindow,
                    retainedEpochs = retainedEpochs,
                )
            } else {
                ByteArray(0)
            }
            val digest = knownDigest ?: sha256(encoded).toHex().lowercase()
            return QuarantinedMisfiledSnapshot(
                routingId = routingId,
                digest = digest,
                epoch = decodedState.groupContext.epoch,
                state = state,
                senderRatchet = senderRatchet,
                convergenceWindow = convergenceWindow,
                retainedEpochs = retainedEpochs,
            ) to encoded
        }

        private fun decodeQuarantinedMisfiledSnapshot(
            bytes: ByteArray,
            expectedRoutingId: String,
            expectedDigest: String,
        ): QuarantinedMisfiledSnapshot {
            require(bytes.size <= MAX_QUARANTINED_MISFILED_BYTES) {
                "Quarantined misfiled snapshot exceeds maximum size: ${bytes.size}"
            }
            val actualDigest = sha256(bytes).toHex().lowercase()
            val normalizedDigest = expectedDigest.lowercase()
            require(actualDigest == normalizedDigest) {
                "Quarantined misfiled digest mismatch: $actualDigest != $normalizedDigest"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == QUARANTINED_MISFILED_VERSION) {
                "Unsupported quarantined misfiled snapshot"
            }
            val routingId = reader.readOpaque2().decodeToString().lowercase()
            require(routingId.isNotEmpty()) { "Quarantined misfiled room routingId is empty" }
            val normalizedExpectedRouting = expectedRoutingId.lowercase()
            require(routingId == normalizedExpectedRouting) {
                "Quarantined misfiled routingId mismatch: $routingId != $normalizedExpectedRouting"
            }
            val (snapshot, _) = decodeQuarantinedSnapshotBody(
                reader = reader,
                routingId = routingId,
                knownDigest = actualDigest,
            )
            require(!reader.hasRemaining) { "Trailing data in quarantined misfiled snapshot" }
            return snapshot
        }

        private fun decodeLegacyQuarantinedMisfiledRoom(
            bytes: ByteArray,
            expectedRoutingId: String,
        ): List<Pair<QuarantinedMisfiledSnapshot, ByteArray>> {
            require(bytes.size <= MAX_QUARANTINED_MISFILED_BYTES) {
                "Quarantined misfiled snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == QUARANTINED_MISFILED_VERSION || version == LEGACY_QUARANTINED_MISFILED_V2_VERSION) {
                "Unsupported quarantined misfiled snapshot"
            }
            val routingId = reader.readOpaque2().decodeToString().lowercase()
            require(routingId.isNotEmpty()) { "Quarantined misfiled room routingId is empty" }
            val normalizedExpectedRouting = expectedRoutingId.lowercase()
            require(routingId == normalizedExpectedRouting) {
                "Quarantined misfiled routingId mismatch: $routingId != $normalizedExpectedRouting"
            }
            val snapshotCount = if (version == QUARANTINED_MISFILED_VERSION) {
                1
            } else {
                reader.readUint32().toInt().also {
                    require(it in 1..LEGACY_MAX_QUARANTINED_SNAPSHOTS) {
                        "Invalid quarantined misfiled snapshot count: $it"
                    }
                }
            }
            val entries = List(snapshotCount) {
                decodeQuarantinedSnapshotBody(reader = reader, routingId = routingId)
            }
            require(!reader.hasRemaining) { "Trailing data in quarantined misfiled snapshot" }
            return entries
        }

        internal fun validateConvergenceWindow(bytes: ByteArray) {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Convergence window exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            try {
                val version = reader.readUint8()
                require(version in 1..4) { "Unsupported convergence window version: $version" }
                val stateCount = reader.readUint16()
                repeat(stateCount) {
                    MlsGroupState.decodeTls(reader.readOpaqueVarInt())
                }
                val commitCount = reader.readUint16()
                repeat(commitCount) {
                    reader.readUint64()
                    reader.readOpaqueVarInt()
                }
                if (version >= 2) {
                    val loserCount = reader.readUint16()
                    repeat(loserCount) {
                        reader.readOpaqueVarInt()
                    }
                }
                if (version >= 3) {
                    val deferredCount = reader.readUint16()
                    repeat(deferredCount) {
                        reader.readUint64()
                        reader.readOpaqueVarInt()
                    }
                }
                if (version >= 4) {
                    val ownCount = reader.readUint16()
                    repeat(ownCount) {
                        reader.readOpaqueVarInt()
                        MlsGroupState.decodeTls(reader.readOpaqueVarInt())
                    }
                }
            } catch (err: IllegalArgumentException) {
                throw err
            } catch (err: Exception) {
                throw IllegalArgumentException("Malformed convergence window: ${err.message}", err)
            }
            require(!reader.hasRemaining) { "Trailing data in convergence window" }
        }

        private fun encodeRetainedEpochs(entries: List<ByteArray>): ByteArray {
            require(entries.size <= MAX_RETAINED_EPOCHS) { "Too many retained epochs: ${entries.size}" }
            val writer = TlsWriter()
            writer.putUint16(RETAINED_EPOCHS_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                val entryReader = TlsReader(entry)
                val epoch = RetainedEpochSecrets.decodeTls(entryReader).epoch
                require(!entryReader.hasRemaining) { "Trailing data in device-group retained epoch $epoch" }
                writer.putOpaque4(entry)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) { "Retained epochs snapshot exceeds maximum size: ${it.size}" }
            }
        }

        private fun decodeRetainedEpochs(bytes: ByteArray): List<ByteArray> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Retained epochs snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == RETAINED_EPOCHS_VERSION) { "Unsupported retained epochs snapshot" }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_RETAINED_EPOCHS) { "Invalid retained epochs count: $count" }
            val entries = List(count) {
                val entry = reader.readOpaque4()
                val entryReader = TlsReader(entry)
                val epoch = RetainedEpochSecrets.decodeTls(entryReader).epoch
                require(!entryReader.hasRemaining) { "Trailing data in device-group retained epoch $epoch" }
                entry
            }
            require(!reader.hasRemaining) { "Trailing data in retained epochs snapshot" }
            return entries
        }

        private fun encodePendingLinkWelcomes(entries: List<PendingLinkWelcome>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) { "Too many pending link Welcomes: ${entries.size}" }
            val writer = TlsWriter()
            writer.putUint16(PENDING_WELCOMES_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                writer.putOpaque2(entry.eventId.encodeToByteArray())
                writer.putOpaque2(entry.nostrGroupId.lowercase().encodeToByteArray())
                writer.putUint64(entry.minEpoch)
                require(entry.relays.size <= MAX_SNAPSHOT_ITEMS) { "Too many Welcome relays: ${entry.relays.size}" }
                writer.putUint32(entry.relays.size.toLong())
                entry.relays.forEach { relay -> writer.putOpaque2(relay.encodeToByteArray()) }
                writer.putUint64(entry.expiresAt)
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) { "Pending Welcome snapshot exceeds maximum size: ${it.size}" }
            }
        }

        private fun decodePendingLinkWelcomes(bytes: ByteArray): List<PendingLinkWelcome> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Pending Welcome snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_WELCOMES_VERSION) { "Unsupported pending Welcome snapshot" }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) { "Invalid pending Welcome count: $count" }
            val entries = List(count) {
                val eventId = reader.readOpaque2().decodeToString()
                val nostrGroupId = reader.readOpaque2().decodeToString().lowercase()
                val minEpoch = reader.readUint64()
                val relayCount = reader.readUint32().toInt()
                require(relayCount in 0..MAX_SNAPSHOT_ITEMS) { "Invalid Welcome relay count: $relayCount" }
                val relays = List(relayCount) { reader.readOpaque2().decodeToString() }
                val expiresAt = reader.readUint64()
                val eventJson = reader.readOpaque4().decodeToString()
                Event.fromJson(eventJson)
                PendingLinkWelcome(
                    eventId = eventId,
                    nostrGroupId = nostrGroupId,
                    minEpoch = minEpoch,
                    relays = relays,
                    expiresAt = expiresAt,
                    eventJson = eventJson,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending Welcome snapshot" }
            return entries
        }

        private fun encodePendingInboundLinkWelcomes(entries: List<PendingInboundLinkWelcome>): ByteArray {
            require(entries.size <= MAX_PENDING_INBOUND_LINK_WELCOMES) {
                "Too many pending inbound link Welcomes: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_INBOUND_LINK_WELCOMES_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                writer.putOpaque2(entry.eventId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.keyPackageRef.lowercase().encodeToByteArray())
                writer.putUint64(entry.expiresAt)
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending inbound Welcome snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingInboundLinkWelcomes(bytes: ByteArray): List<PendingInboundLinkWelcome> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending inbound Welcome snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_INBOUND_LINK_WELCOMES_VERSION) {
                "Unsupported pending inbound Welcome snapshot"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_PENDING_INBOUND_LINK_WELCOMES) {
                "Invalid pending inbound Welcome count: $count"
            }
            val entries = List(count) {
                val eventId = reader.readOpaque2().decodeToString().lowercase()
                val keyPackageRef = reader.readOpaque2().decodeToString().lowercase()
                val expiresAt = reader.readUint64()
                val eventJson = reader.readOpaque4().decodeToString()
                require(Event.fromJson(eventJson) is GiftWrapEvent) {
                    "Pending inbound Welcome is not a GiftWrapEvent"
                }
                PendingInboundLinkWelcome(
                    eventId = eventId,
                    keyPackageRef = keyPackageRef,
                    expiresAt = expiresAt,
                    eventJson = eventJson,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending inbound Welcome snapshot" }
            return entries
        }

        internal fun pendingPairingApprovalBlobName(sessionId: String): String =
            "$PENDING_PAIRING_APPROVAL_PREFIX${sessionId.lowercase()}"

        internal fun pendingPairingOutboundBlobName(sessionId: String, phaseName: String): String =
            "$PENDING_PAIRING_OUTBOUND_PREFIX${sessionId.lowercase()}:$phaseName"

        private fun parsePendingPairingOutboundSuffix(blobName: String): Pair<String, String> {
            val suffix = blobName.removePrefix(PENDING_PAIRING_OUTBOUND_PREFIX)
            val colonIdx = suffix.lastIndexOf(':')
            require(colonIdx > 0 && colonIdx < suffix.lastIndex) {
                "Invalid pending pairing outbound blob name: $blobName"
            }
            val sessionId = suffix.substring(0, colonIdx).lowercase()
            val phaseName = suffix.substring(colonIdx + 1)
            require(sessionId.isNotEmpty() && phaseName == "CONFIRM_NEW") {
                "Invalid pending pairing outbound suffix in blob name: $blobName"
            }
            return sessionId to phaseName
        }

        private fun encodeSinglePendingPairingApproval(entry: PersistedPendingPairingApproval): ByteArray {
            require(entry.sessionId.isNotEmpty() && entry.keyPackageBytes.isNotEmpty() && entry.newDeviceSlot.isNotEmpty()) {
                "Invalid pending pairing approval entry"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_PAIRING_APPROVALS_VERSION)
            writer.putOpaque2(entry.sessionId.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.keyPackageEventId.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.keyPackageRef.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.deviceGroupId.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.welcomeSenderKey.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.existingDeviceSlot.lowercase().encodeToByteArray())
            writer.putOpaque4(entry.keyPackageBytes)
            writer.putOpaque2(entry.newDeviceSlot.lowercase().encodeToByteArray())
            writer.putOpaque2(entry.approvedLabel.encodeToByteArray())
            writer.putUint64(entry.expiresAt)
            val welcomeId = entry.pendingWelcomeEventId?.takeIf { it.isNotBlank() }?.lowercase()
            if (welcomeId != null) {
                writer.putUint8(1)
                writer.putOpaque2(welcomeId.encodeToByteArray())
            } else {
                writer.putUint8(0)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending pairing approval shard exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeSinglePendingPairingApproval(bytes: ByteArray): PersistedPendingPairingApproval {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending pairing approval shard exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_PAIRING_APPROVALS_VERSION) {
                "Unsupported pending pairing approval shard"
            }
            val sessionId = reader.readOpaque2().decodeToString().lowercase()
            val keyPackageEventId = reader.readOpaque2().decodeToString().lowercase()
            val keyPackageRef = reader.readOpaque2().decodeToString().lowercase()
            val deviceGroupId = reader.readOpaque2().decodeToString().lowercase()
            val welcomeSenderKey = reader.readOpaque2().decodeToString().lowercase()
            val existingDeviceSlot = reader.readOpaque2().decodeToString().lowercase()
            val keyPackageBytes = reader.readOpaque4()
            val newDeviceSlot = reader.readOpaque2().decodeToString().lowercase()
            val approvedLabel = reader.readOpaque2().decodeToString()
            val expiresAt = reader.readUint64()
            val pendingWelcomeEventId = if (reader.hasRemaining) {
                val hasWelcomeId = reader.readUint8()
                require(hasWelcomeId == 0 || hasWelcomeId == 1) {
                    "Invalid pending pairing approval welcome flag: $hasWelcomeId"
                }
                if (hasWelcomeId == 1) {
                    reader.readOpaque2().decodeToString().lowercase().also {
                        require(it.isNotEmpty()) { "Empty pendingWelcomeEventId in approval shard" }
                    }
                } else {
                    null
                }
            } else {
                null
            }
            require(sessionId.isNotEmpty() && keyPackageBytes.isNotEmpty() && newDeviceSlot.isNotEmpty()) {
                "Invalid pending pairing approval entry"
            }
            require(!reader.hasRemaining) { "Trailing data in pending pairing approval shard" }
            return PersistedPendingPairingApproval(
                sessionId = sessionId,
                keyPackageEventId = keyPackageEventId,
                keyPackageRef = keyPackageRef,
                deviceGroupId = deviceGroupId,
                welcomeSenderKey = welcomeSenderKey,
                existingDeviceSlot = existingDeviceSlot,
                keyPackageBytes = keyPackageBytes,
                newDeviceSlot = newDeviceSlot,
                approvedLabel = approvedLabel,
                expiresAt = expiresAt,
                pendingWelcomeEventId = pendingWelcomeEventId,
            )
        }

        private fun encodeSinglePendingPairingOutbound(entry: PersistedPendingPairingOutbound): ByteArray {
            val sessionId = entry.sessionId.lowercase()
            require(sessionId.isNotEmpty() && entry.phaseName == "CONFIRM_NEW") {
                "Only post-Linked CONFIRM_NEW outbound pairing continuations may be persisted"
            }
            val decodedMsg = PairingMessage.fromContent(entry.messageKind, entry.messageContent)
            require(decodedMsg.sessionId.equals(sessionId, ignoreCase = true)) {
                "Pending pairing outbound message does not match sessionId"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_PAIRING_OUTBOUND_VERSION)
            writer.putOpaque2(sessionId.encodeToByteArray())
            writer.putOpaque2(entry.phaseName.encodeToByteArray())
            writer.putUint32(entry.messageKind.toLong())
            writer.putOpaque4(entry.messageContent.encodeToByteArray())
            val wrapJson = entry.wrapEventJson
            if (wrapJson != null) {
                require(Event.fromJson(wrapJson) is GiftWrapEvent) {
                    "Pending pairing outbound wrap is not a GiftWrapEvent"
                }
                writer.putUint8(1)
                writer.putOpaque4(wrapJson.encodeToByteArray())
            } else {
                writer.putUint8(0)
            }
            writer.putUint64(entry.expiresAt)
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending pairing outbound shard exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeSinglePendingPairingOutbound(bytes: ByteArray): PersistedPendingPairingOutbound {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending pairing outbound shard exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_PAIRING_OUTBOUND_VERSION) {
                "Unsupported pending pairing outbound shard"
            }
            val sessionId = reader.readOpaque2().decodeToString().lowercase()
            val phaseName = reader.readOpaque2().decodeToString()
            require(sessionId.isNotEmpty() && phaseName == "CONFIRM_NEW") {
                "Unsupported pending pairing outbound phase: $phaseName"
            }
            val messageKind = reader.readUint32().toInt()
            val messageContent = reader.readOpaque4().decodeToString()
            require(PairingMessage.fromContent(messageKind, messageContent).sessionId.equals(sessionId, ignoreCase = true)) {
                "Pending pairing outbound message does not match sessionId"
            }
            val hasWrap = reader.readUint8()
            require(hasWrap == 0 || hasWrap == 1) { "Invalid pending pairing outbound wrap flag: $hasWrap" }
            val wrapEventJson = if (hasWrap == 1) {
                reader.readOpaque4().decodeToString().also { json ->
                    require(Event.fromJson(json) is GiftWrapEvent) {
                        "Pending pairing outbound wrap is not a GiftWrapEvent"
                    }
                }
            } else {
                null
            }
            val expiresAt = reader.readUint64()
            require(!reader.hasRemaining) { "Trailing data in pending pairing outbound shard" }
            return PersistedPendingPairingOutbound(
                sessionId = sessionId,
                phaseName = phaseName,
                messageKind = messageKind,
                messageContent = messageContent,
                wrapEventJson = wrapEventJson,
                expiresAt = expiresAt,
            )
        }

        private fun encodeOutboxRelays(relaysByEventId: Map<String, List<String>>): ByteArray {
            require(relaysByEventId.size <= MAX_OUTBOX_RELAY_ENTRIES) {
                "Too many outbox relay entries: ${relaysByEventId.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(OUTBOX_RELAYS_VERSION)
            writer.putUint32(relaysByEventId.size.toLong())
            for ((eventId, relays) in relaysByEventId) {
                val normalized = relays.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it)?.url }.distinct()
                require(normalized.size <= MAX_RELAYS_PER_OUTBOX_ENTRY) {
                    "Too many relays for outbox event ${eventId.take(8)}: ${normalized.size}"
                }
                writer.putOpaque2(eventId.lowercase().encodeToByteArray())
                writer.putUint16(normalized.size)
                for (relay in normalized) {
                    writer.putOpaque2(relay.encodeToByteArray())
                }
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Outbox relays snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        internal fun decodeOutboxRelays(bytes: ByteArray): Map<String, List<String>> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Outbox relays snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == OUTBOX_RELAYS_VERSION) {
                "Unsupported outbox relays snapshot"
            }
            val entryCount = reader.readUint32().toInt()
            require(entryCount in 0..MAX_OUTBOX_RELAY_ENTRIES) {
                "Invalid outbox relay entry count: $entryCount"
            }
            val result = LinkedHashMap<String, List<String>>(entryCount)
            repeat(entryCount) {
                val eventId = reader.readOpaque2().decodeToString().lowercase()
                require(eventId.isNotEmpty()) { "Empty event id in outbox relays snapshot" }
                val relayCount = reader.readUint16()
                require(relayCount in 0..MAX_RELAYS_PER_OUTBOX_ENTRY) {
                    "Invalid relay count for outbox event ${eventId.take(8)}: $relayCount"
                }
                val relays = List(relayCount) {
                    val url = reader.readOpaque2().decodeToString()
                    requireNotNull(RelayUrlNormalizer.normalizeOrNull(url)?.url) {
                        "Invalid relay URL in outbox relays snapshot: $url"
                    }
                }
                result[eventId] = relays
            }
            require(!reader.hasRemaining) { "Trailing data in outbox relays snapshot" }
            return result
        }

        private fun encodePendingSiblingWelcomes(entries: List<PendingSiblingWelcome>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending sibling Welcomes: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_SIBLING_WELCOMES_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                require(entry.key.isNotEmpty()) { "Pending sibling Welcome key is empty" }
                require(entry.groupId.isNotEmpty()) { "Pending sibling Welcome groupId is empty" }
                require(entry.senderSlot.isNotEmpty()) { "Pending sibling Welcome senderSlot is empty" }
                require(entry.senderLeafIndex >= 0) { "Invalid pending sibling Welcome senderLeafIndex: ${entry.senderLeafIndex}" }
                require(Event.fromJsonOrNull(entry.innerEventJson) != null) { "Pending sibling Welcome is not a valid Event JSON" }
                writer.putOpaque2(entry.key.encodeToByteArray())
                writer.putOpaque2(entry.groupId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.senderSlot.lowercase().encodeToByteArray())
                writer.putOpaque4(entry.innerEventJson.encodeToByteArray())
                writer.putUint32(entry.senderLeafIndex.toLong())
                writer.putUint64(entry.epoch)
                writer.putUint64(entry.createdAt)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending sibling Welcome snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingSiblingWelcomes(bytes: ByteArray): List<PendingSiblingWelcome> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending sibling Welcome snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == 1 || version == PENDING_SIBLING_WELCOMES_VERSION) {
                "Unsupported pending sibling Welcome snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid pending sibling Welcome count: $count"
            }
            val entries = List(count) {
                val key = reader.readOpaque2().decodeToString()
                val groupId = reader.readOpaque2().decodeToString().lowercase()
                val senderSlot = reader.readOpaque2().decodeToString().lowercase()
                val innerEventJson = reader.readOpaque4().decodeToString()
                val senderLeafIndex = reader.readUint32().toInt()
                val epoch = reader.readUint64()
                val createdAt = reader.readUint64()
                require(key.isNotEmpty()) { "Pending sibling Welcome key is empty" }
                require(groupId.isNotEmpty()) { "Pending sibling Welcome groupId is empty" }
                require(senderSlot.isNotEmpty()) { "Pending sibling Welcome senderSlot is empty" }
                require(senderLeafIndex >= 0) { "Invalid pending sibling Welcome senderLeafIndex: $senderLeafIndex" }
                require(Event.fromJsonOrNull(innerEventJson) != null) { "Pending sibling Welcome is not a valid Event JSON" }
                PendingSiblingWelcome(
                    key = key,
                    groupId = groupId,
                    senderSlot = senderSlot,
                    innerEventJson = innerEventJson,
                    senderLeafIndex = senderLeafIndex,
                    epoch = epoch,
                    createdAt = createdAt,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending sibling Welcome snapshot" }
            return entries
        }

        private fun encodePendingAppEvents(entries: List<PendingDeviceGroupAppEvent>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending device-group app events: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_APP_EVENTS_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                require(entry.key.isNotEmpty()) { "Pending device-group app event key is empty" }
                require(entry.groupId.isNotEmpty()) { "Pending device-group app event groupId is empty" }
                require(entry.senderLeafIndex >= 0) {
                    "Invalid pending device-group app event senderLeafIndex: ${entry.senderLeafIndex}"
                }
                require(Event.fromJsonOrNull(entry.innerEventJson) != null) {
                    "Pending device-group app event is not a valid Event JSON"
                }
                writer.putOpaque2(entry.key.encodeToByteArray())
                writer.putOpaque2(entry.groupId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.senderSlot.lowercase().encodeToByteArray())
                writer.putOpaque4(entry.innerEventJson.encodeToByteArray())
                writer.putUint32(entry.senderLeafIndex.toLong())
                writer.putUint64(entry.epoch)
                writer.putUint64(entry.createdAt)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending device-group app event snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingAppEvents(bytes: ByteArray): List<PendingDeviceGroupAppEvent> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending device-group app event snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == 1 || version == PENDING_APP_EVENTS_VERSION) {
                "Unsupported pending device-group app event snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid pending device-group app event count: $count"
            }
            val entries = List(count) {
                val key = reader.readOpaque2().decodeToString()
                val groupId = reader.readOpaque2().decodeToString().lowercase()
                val senderSlot = if (version == PENDING_APP_EVENTS_VERSION) {
                    reader.readOpaque2().decodeToString().lowercase()
                } else {
                    ""
                }
                val innerEventJson = reader.readOpaque4().decodeToString()
                val senderLeafIndex = reader.readUint32().toInt()
                val epoch = reader.readUint64()
                val createdAt = reader.readUint64()
                require(key.isNotEmpty()) { "Pending device-group app event key is empty" }
                require(groupId.isNotEmpty()) { "Pending device-group app event groupId is empty" }
                require(senderLeafIndex >= 0) {
                    "Invalid pending device-group app event senderLeafIndex: $senderLeafIndex"
                }
                require(Event.fromJsonOrNull(innerEventJson) != null) {
                    "Pending device-group app event is not a valid Event JSON"
                }
                PendingDeviceGroupAppEvent(
                    key = key,
                    groupId = groupId,
                    senderSlot = senderSlot,
                    innerEventJson = innerEventJson,
                    senderLeafIndex = senderLeafIndex,
                    epoch = epoch,
                    createdAt = createdAt,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending device-group app event snapshot" }
            return entries
        }

        private fun encodeEpochLeafSlots(
            groupId: HexKey,
            slotsByEpoch: Map<Long, Map<Int, HexKey>>,
        ): ByteArray {
            val normalizedGroupId = groupId.lowercase()
            require(normalizedGroupId.isNotEmpty()) { "Epoch leaf-slot groupId is empty" }
            require(slotsByEpoch.size <= MAX_RETAINED_EPOCHS) {
                "Too many epoch leaf-slot entries: ${slotsByEpoch.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(EPOCH_LEAF_SLOTS_VERSION)
            writer.putOpaque2(normalizedGroupId.encodeToByteArray())
            writer.putUint32(slotsByEpoch.size.toLong())
            slotsByEpoch.entries.sortedBy { it.key }.forEach { (epoch, leafMap) ->
                require(leafMap.size <= MAX_SNAPSHOT_ITEMS) { "Too many leaf slots in epoch $epoch: ${leafMap.size}" }
                writer.putUint64(epoch)
                writer.putUint32(leafMap.size.toLong())
                leafMap.entries.sortedBy { it.key }.forEach { (leafIndex, slot) ->
                    require(leafIndex >= 0) { "Invalid leaf index in epoch $epoch: $leafIndex" }
                    val normalizedSlot = slot.lowercase()
                    require(normalizedSlot.isNotEmpty()) { "Empty slot in epoch $epoch" }
                    writer.putUint32(leafIndex.toLong())
                    writer.putOpaque2(normalizedSlot.encodeToByteArray())
                }
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Epoch leaf-slot snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeEpochLeafSlots(bytes: ByteArray): Pair<HexKey, Map<Long, Map<Int, HexKey>>> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Epoch leaf-slot snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == EPOCH_LEAF_SLOTS_VERSION) {
                "Unsupported epoch leaf-slot snapshot"
            }
            val groupId = reader.readOpaque2().decodeToString().lowercase()
            require(groupId.isNotEmpty()) { "Epoch leaf-slot groupId is empty" }
            val epochCount = reader.readUint32().toInt()
            require(epochCount in 0..MAX_RETAINED_EPOCHS) { "Invalid epoch leaf-slot count: $epochCount" }
            val byEpoch = linkedMapOf<Long, Map<Int, HexKey>>()
            repeat(epochCount) {
                val epoch = reader.readUint64()
                val leafCount = reader.readUint32().toInt()
                require(leafCount in 0..MAX_SNAPSHOT_ITEMS) { "Invalid leaf count in epoch $epoch: $leafCount" }
                val leafMap = hashMapOf<Int, HexKey>()
                repeat(leafCount) {
                    val leafIndex = reader.readUint32().toInt()
                    require(leafIndex >= 0) { "Invalid leaf index in epoch $epoch: $leafIndex" }
                    val slot = reader.readOpaque2().decodeToString().lowercase()
                    require(slot.isNotEmpty()) { "Empty slot in epoch $epoch" }
                    leafMap[leafIndex] = slot
                }
                byEpoch[epoch] = leafMap
            }
            require(!reader.hasRemaining) { "Trailing data in epoch leaf-slot snapshot" }
            return groupId to byEpoch
        }

        internal fun validateRotationSnapshot(bytes: ByteArray) {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "KeyPackage snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == ROTATION_SNAPSHOT_VERSION) { "Unsupported KeyPackage snapshot" }
            fun count(): Int = reader.readUint32().toInt().also { require(it in 0..MAX_SNAPSHOT_ITEMS) }

            repeat(count()) {
                reader.readOpaque2()
                val kpReader = TlsReader(reader.readOpaque4())
                MlsKeyPackage.decodeTls(kpReader)
                require(!kpReader.hasRemaining) { "Trailing data in KeyPackage entry" }
                repeat(3) { reader.readOpaque2() }
            }
            repeat(count()) { reader.readOpaque2() }
            repeat(count()) {
                reader.readOpaque2()
                reader.readOpaque2()
            }
            repeat(count()) {
                reader.readOpaque2()
                reader.readOpaque2()
            }
            repeat(count()) {
                reader.readOpaque2()
                val kpReader = TlsReader(reader.readOpaque4())
                MlsKeyPackage.decodeTls(kpReader)
                require(!kpReader.hasRemaining) { "Trailing data in KeyPackage entry" }
                repeat(3) { reader.readOpaque2() }
            }
            repeat(count()) {
                reader.readOpaque2()
                reader.readOpaque2()
                reader.readUint8()
                reader.readUint64()
            }
            // Optional trailing 0x8014 Welcome wrap-key table added in marmot-kmp 3.6.0 (v5).
            if (reader.hasRemaining) {
                repeat(count()) {
                    reader.readOpaque2()
                    reader.readOpaque2()
                }
            }
            require(!reader.hasRemaining) { "Trailing data in KeyPackage snapshot" }
        }

        private fun encodeWorkScrubFence(phase: UnlinkScrubPhase): ByteArray = TlsWriter().apply {
            putUint16(WORK_SCRUB_FENCE_VERSION)
            putUint8(phase.code)
        }.toByteArray()

        private fun decodeWorkScrubFence(bytes: ByteArray): UnlinkScrubPhase {
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            val phase = when (version) {
                WORK_SCRUB_FENCE_LEGACY_V1 -> UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET
                WORK_SCRUB_FENCE_VERSION -> UnlinkScrubPhase.fromCode(reader.readUint8())
                else -> throw IllegalArgumentException("Unsupported work scrub fence snapshot: $version")
            }
            require(!reader.hasRemaining) { "Trailing data in work scrub fence snapshot" }
            return phase
        }

        private fun encodePendingSiblingAdds(entries: List<PendingSiblingAdd>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending sibling adds: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_SIBLING_ADDS_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                require(entry.obligationId.isNotEmpty()) { "Pending sibling add obligationId is empty" }
                require(entry.carrierId.isNotEmpty()) { "Pending sibling add carrierId is empty" }
                require(entry.routingId.isNotEmpty()) { "Pending sibling add routingId is empty" }
                require(entry.mlsGroupIdHex.isNotEmpty()) { "Pending sibling add mlsGroupIdHex is empty" }
                require(entry.slot.isNotEmpty()) { "Pending sibling add slot is empty" }
                require(entry.keyPackageRef.isNotEmpty()) { "Pending sibling add keyPackageRef is empty" }
                require(entry.welcomeBytes.isNotEmpty()) { "Pending sibling add welcomeBytes is empty" }
                writer.putOpaque2(entry.obligationId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.carrierId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.routingId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.mlsGroupIdHex.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.slot.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.keyPackageRef.lowercase().encodeToByteArray())
                writer.putUint64(entry.keyPackageNotAfter)
                writer.putOpaque4(entry.welcomeBytes)
                writer.putUint32(entry.relayUrls.size.toLong())
                entry.relayUrls.forEach { relay ->
                    writer.putOpaque2(relay.encodeToByteArray())
                }
                writer.putUint64(entry.createdAt)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending sibling add snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingSiblingAdds(bytes: ByteArray): List<PendingSiblingAdd> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending sibling add snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == PENDING_SIBLING_ADDS_VERSION) {
                "Unsupported pending sibling add snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid pending sibling add count: $count"
            }
            val entries = List(count) {
                val obligationId = reader.readOpaque2().decodeToString().lowercase()
                val carrierId = reader.readOpaque2().decodeToString().lowercase()
                val routingId = reader.readOpaque2().decodeToString().lowercase()
                val mlsGroupIdHex = reader.readOpaque2().decodeToString().lowercase()
                val slot = reader.readOpaque2().decodeToString().lowercase()
                val keyPackageRef = reader.readOpaque2().decodeToString().lowercase()
                val keyPackageNotAfter = reader.readUint64()
                val welcomeBytes = reader.readOpaque4()
                val relayCount = reader.readUint32().toInt()
                require(relayCount in 0..MAX_SNAPSHOT_ITEMS) {
                    "Invalid pending sibling add relay count: $relayCount"
                }
                val relayUrls = List(relayCount) { reader.readOpaque2().decodeToString() }
                val createdAt = reader.readUint64()
                require(obligationId.isNotEmpty() && carrierId.isNotEmpty() && routingId.isNotEmpty()) {
                    "Pending sibling add missing required IDs"
                }
                require(mlsGroupIdHex.isNotEmpty() && slot.isNotEmpty() && keyPackageRef.isNotEmpty()) {
                    "Pending sibling add missing required identifiers"
                }
                require(welcomeBytes.isNotEmpty()) { "Pending sibling add welcomeBytes is empty" }
                PendingSiblingAdd(
                    obligationId = obligationId,
                    carrierId = carrierId,
                    routingId = routingId,
                    mlsGroupIdHex = mlsGroupIdHex,
                    slot = slot,
                    keyPackageRef = keyPackageRef,
                    keyPackageNotAfter = keyPackageNotAfter,
                    welcomeBytes = welcomeBytes,
                    relayUrls = relayUrls,
                    createdAt = createdAt,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending sibling add snapshot" }
            return entries
        }

        private fun encodePendingOutboundAppEvents(entries: List<PersistedOutboundAppEvent>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending outbound app events: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_OUTBOUND_APP_EVENTS_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                require(entry.logicalKey.isNotEmpty()) { "Pending outbound app event key is empty" }
                require(Event.fromJsonOrNull(entry.eventJson) != null) {
                    "Pending outbound app event is not valid Event JSON"
                }
                writer.putOpaque2(entry.logicalKey.encodeToByteArray())
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
                writer.putUint8(entry.ackKind)
                writer.putOpaque2(entry.ackSlot.lowercase().encodeToByteArray())
                writer.putUint64(entry.ackTimestamp)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending outbound app event snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingOutboundAppEvents(bytes: ByteArray): List<PersistedOutboundAppEvent> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending outbound app event snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == PENDING_OUTBOUND_APP_EVENTS_VERSION) {
                "Unsupported pending outbound app event snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid pending outbound app event count: $count"
            }
            val entries = List(count) {
                val logicalKey = reader.readOpaque2().decodeToString()
                val eventJson = reader.readOpaque4().decodeToString()
                val ackKind = reader.readUint8()
                val ackSlot = reader.readOpaque2().decodeToString().lowercase()
                val ackTimestamp = reader.readUint64()
                require(logicalKey.isNotEmpty()) { "Pending outbound app event key is empty" }
                require(Event.fromJsonOrNull(eventJson) != null) {
                    "Pending outbound app event is not valid Event JSON"
                }
                require(ackKind in OUTBOUND_APP_ACK_NONE..OUTBOUND_APP_ACK_PQ_SEED) {
                    "Invalid pending outbound app event ackKind: $ackKind"
                }
                PersistedOutboundAppEvent(
                    logicalKey = logicalKey,
                    eventJson = eventJson,
                    ackKind = ackKind,
                    ackSlot = ackSlot,
                    ackTimestamp = ackTimestamp,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending outbound app event snapshot" }
            return entries
        }

        private fun encodeInventoryRevisions(revisions: Map<HexKey, Long>): ByteArray {
            require(revisions.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many inventory revision entries: ${revisions.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(INVENTORY_REVISIONS_VERSION)
            writer.putUint32(revisions.size.toLong())
            revisions.entries.sortedBy { it.key.lowercase() }.forEach { (slot, revision) ->
                require(slot.isNotEmpty()) { "Inventory revision slot is empty" }
                require(revision >= 0L) { "Inventory revision must be non-negative: $revision" }
                writer.putOpaque2(slot.lowercase().encodeToByteArray())
                writer.putUint64(revision)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Inventory revision snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodeInventoryRevisions(bytes: ByteArray): Map<HexKey, Long> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Inventory revision snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == INVENTORY_REVISIONS_VERSION) {
                "Unsupported inventory revision snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid inventory revision count: $count"
            }
            val result = linkedMapOf<HexKey, Long>()
            repeat(count) {
                val slot = reader.readOpaque2().decodeToString().lowercase()
                val revision = reader.readUint64()
                require(slot.isNotEmpty()) { "Inventory revision slot is empty" }
                result[slot] = maxOf(result[slot] ?: 0L, revision)
            }
            require(!reader.hasRemaining) { "Trailing data in inventory revision snapshot" }
            return result
        }

        private fun encodePendingSignedStateWork(entries: List<PendingSignedStateWork>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many pending signed-state work items: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_SIGNED_STATE_WORK_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                require(entry.kind == SIGNED_STATE_WORK_PUSH || entry.kind == SIGNED_STATE_WORK_REQUEST) {
                    "Invalid pending signed-state work kind: ${entry.kind}"
                }
                require(entry.chatRoomId.isNotEmpty() && entry.targetSlot.isNotEmpty()) {
                    "Pending signed-state work missing required identifiers"
                }
                writer.putUint8(entry.kind)
                writer.putOpaque2(entry.chatRoomId.lowercase().encodeToByteArray())
                writer.putOpaque2(entry.targetSlot.lowercase().encodeToByteArray())
                writer.putUint64(entry.createdAt)
            }
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Pending signed-state work snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun normalizeCeremonyLeadership(config: CeremonyLeadershipConfig): CeremonyLeadershipConfig {
            val anchor = config.anchorSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val rawAnchorVersion = config.anchorVersion.coerceIn(0L, CeremonyCustodyPayloadV1.MAX_ANCHOR_VERSION)
            val rawAnchorSetBy = config.anchorSetBySlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val anchorVersion = if (anchor != null && rawAnchorVersion == 0L) 1L else rawAnchorVersion
            val anchorSetBy = when {
                anchor != null -> rawAnchorSetBy ?: anchor
                anchorVersion > 0L -> rawAnchorSetBy
                else -> null
            }
            val effectiveAnchorVersion = if (anchorVersion > 0L && anchorSetBy == null) 0L else anchorVersion
            val normalizedCustodians = linkedMapOf<HexKey, Set<HexKey>>()
            config.custodiansByKey.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (keyId, slots) ->
                    val normalizedKey = keyId.trim().lowercase()
                    val normalizedSlots = slots
                        .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
                        .sorted()
                        .toSet()
                    if (normalizedKey.isNotEmpty() && normalizedSlots.isNotEmpty()) {
                        normalizedCustodians[normalizedKey] = normalizedSlots
                    }
                }
            val normalizedHoldings = linkedMapOf<HexKey, Map<HexKey, Int>>()
            config.reportedHoldingsBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, genByKey) ->
                    val normalizedSlot = slot.trim().lowercase()
                    val normalizedKeys = linkedMapOf<HexKey, Int>()
                    genByKey.entries
                        .sortedBy { it.key.trim().lowercase() }
                        .forEach { (keyId, gen) ->
                            val nk = keyId.trim().lowercase()
                            if (nk.isNotEmpty() && gen >= 0) normalizedKeys[nk] = gen
                        }
                    if (normalizedSlot.isNotEmpty() && normalizedKeys.isNotEmpty()) {
                        normalizedHoldings[normalizedSlot] = normalizedKeys
                    }
                }
            val normalizedNonHolders = linkedMapOf<HexKey, Map<HexKey, Int>>()
            config.reportedNonHolderBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, genByKey) ->
                    val normalizedSlot = slot.trim().lowercase()
                    val held = normalizedHoldings[normalizedSlot].orEmpty()
                    val normalizedKeys = linkedMapOf<HexKey, Int>()
                    genByKey.entries
                        .sortedBy { it.key.trim().lowercase() }
                        .forEach { (keyId, gen) ->
                            val nk = keyId.trim().lowercase()
                            if (nk.isNotEmpty() && gen >= 0 && held[nk] != gen) {
                                normalizedKeys[nk] = gen
                            }
                        }
                    if (normalizedSlot.isNotEmpty() && normalizedKeys.isNotEmpty()) {
                        normalizedNonHolders[normalizedSlot] = normalizedKeys
                    }
                }
            val normalizedYieldedBySlot = linkedMapOf<HexKey, Map<HexKey, Int>>()
            config.reportedYieldedBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, genByKey) ->
                    val normalizedSlot = slot.trim().lowercase()
                    val normalizedKeys = linkedMapOf<HexKey, Int>()
                    genByKey.entries
                        .sortedBy { it.key.trim().lowercase() }
                        .forEach { (keyId, gen) ->
                            val nk = keyId.trim().lowercase()
                            if (nk.isNotEmpty() && gen >= 0) {
                                val existing = normalizedKeys[nk]
                                normalizedKeys[nk] = if (existing == null) gen else minOf(existing, gen)
                            }
                        }
                    if (normalizedSlot.isNotEmpty() && normalizedKeys.isNotEmpty()) {
                        normalizedYieldedBySlot[normalizedSlot] = normalizedKeys
                    }
                }
            val normalizedSeqs = linkedMapOf<HexKey, Long>()
            config.reportedSeqBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, seq) ->
                    val normalizedSlot = slot.trim().lowercase()
                    if (normalizedSlot.isNotEmpty() && seq > 0L) {
                        normalizedSeqs[normalizedSlot] = seq
                    }
                }
            val normalizedStateSeqs = linkedMapOf<HexKey, Long>()
            config.reportedStateSeqBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, seq) ->
                    val normalizedSlot = slot.trim().lowercase()
                    if (normalizedSlot.isNotEmpty() && seq > 0L) {
                        normalizedStateSeqs[normalizedSlot] = seq
                    }
                }
            val normalizedAckedStateSeqs = linkedMapOf<HexKey, Long>()
            config.reportedAckedStateSeqBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, seq) ->
                    val normalizedSlot = slot.trim().lowercase()
                    if (normalizedSlot.isNotEmpty() && seq > 0L) {
                        normalizedAckedStateSeqs[normalizedSlot] = seq
                    }
                }
            val normalizedSelfYielded = linkedMapOf<HexKey, Int>()
            config.selfYieldedGenerations.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (keyId, gen) ->
                    val nk = keyId.trim().lowercase()
                    if (nk.isNotEmpty() && gen >= 0) {
                        val existing = normalizedSelfYielded[nk]
                        normalizedSelfYielded[nk] = if (existing == null) gen else minOf(existing, gen)
                    }
                }
            val normalizedLocalHeldSince = linkedMapOf<HexKey, Long>()
            config.localHeldSinceStateSeq.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (keyId, stateSeq) ->
                    val nk = keyId.trim().lowercase()
                    if (nk.isNotEmpty() && stateSeq > 0L) {
                        normalizedLocalHeldSince[nk] = stateSeq
                    }
                }
            val normalizedYieldRankBySlot = linkedMapOf<HexKey, Map<HexKey, Int>>()
            config.reportedYieldRankBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, rankByKey) ->
                    val normalizedSlot = slot.trim().lowercase()
                    val normalizedKeys = linkedMapOf<HexKey, Int>()
                    rankByKey.entries
                        .sortedBy { it.key.trim().lowercase() }
                        .forEach { (keyId, rank) ->
                            val nk = keyId.trim().lowercase()
                            if (nk.isNotEmpty() && rank >= 1) {
                                val existing = normalizedKeys[nk]
                                normalizedKeys[nk] = if (existing == null) rank else maxOf(existing, rank)
                            }
                        }
                    if (normalizedSlot.isNotEmpty() && normalizedKeys.isNotEmpty()) {
                        normalizedYieldRankBySlot[normalizedSlot] = normalizedKeys
                    }
                }
            val normalizedSelfYieldRank = linkedMapOf<HexKey, Int>()
            config.selfYieldRankByKey.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (keyId, rank) ->
                    val nk = keyId.trim().lowercase()
                    if (nk.isNotEmpty() && rank >= 1) {
                        val existing = normalizedSelfYieldRank[nk]
                        normalizedSelfYieldRank[nk] = if (existing == null) rank else maxOf(existing, rank)
                    }
                }
            val normalizedPinned = linkedMapOf<HexKey, PinnedDkgLeader>()
            config.pinnedDkgLeaderBySession.entries
                .forEach { (sessionId, pin) ->
                    val ns = sessionId.trim().lowercase()
                    val nslot = pin.slot.trim().lowercase()
                    if (ns.isNotEmpty() && nslot.isNotEmpty()) {
                        normalizedPinned[ns] = PinnedDkgLeader(
                            slot = nslot,
                            anchorVersion = pin.anchorVersion.coerceIn(0L, CeremonyCustodyPayloadV1.MAX_ANCHOR_VERSION),
                        )
                    }
                }
            val normalizedRosterEpochs = linkedMapOf<HexKey, Long>()
            config.reportedRosterEpochBySlot.entries
                .sortedBy { it.key.trim().lowercase() }
                .forEach { (slot, epoch) ->
                    val ns = slot.trim().lowercase()
                    if (ns.isNotEmpty() && epoch > 0L) {
                        val existing = normalizedRosterEpochs[ns]
                        normalizedRosterEpochs[ns] = if (existing == null) epoch else maxOf(existing, epoch)
                    }
                }
            return CeremonyLeadershipConfig(
                anchorSlot = anchor,
                anchorVersion = effectiveAnchorVersion,
                anchorSetBySlot = anchorSetBy,
                custodiansByKey = normalizedCustodians,
                reportedHoldingsBySlot = normalizedHoldings,
                reportedNonHolderBySlot = normalizedNonHolders,
                reportedYieldedBySlot = normalizedYieldedBySlot,
                reportedYieldRankBySlot = normalizedYieldRankBySlot,
                selfYieldedGenerations = normalizedSelfYielded,
                selfYieldRankByKey = normalizedSelfYieldRank,
                pinnedDkgLeaderBySession = normalizedPinned,
                reportedSeqBySlot = normalizedSeqs,
                reportedStateSeqBySlot = normalizedStateSeqs,
                reportedAckedStateSeqBySlot = normalizedAckedStateSeqs,
                reportedRosterEpochBySlot = normalizedRosterEpochs,
                observedRosterEpoch = config.observedRosterEpoch.coerceAtLeast(0L),
                observedRosterEpochSinceEpochSeconds = if (config.observedRosterEpoch > 0L) {
                    config.observedRosterEpochSinceEpochSeconds.coerceAtLeast(0L)
                } else {
                    0L
                },
                localSeq = config.localSeq.coerceAtLeast(0L),
                localStateSeq = config.localStateSeq.coerceAtLeast(0L),
                localAnchorPendingStateSeq = config.localAnchorPendingStateSeq.coerceAtLeast(0L),
                localHeldSinceStateSeq = normalizedLocalHeldSince,
                lastPublishedFingerprint = config.lastPublishedFingerprint?.takeIf { it.isNotEmpty() },
                lastPublishedStateFingerprint = config.lastPublishedStateFingerprint?.takeIf { it.isNotEmpty() },
            )
        }

        private fun encodeCeremonyLeadership(config: CeremonyLeadershipConfig): ByteArray {
            val normalized = normalizeCeremonyLeadership(config)
            require(normalized.custodiansByKey.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony custody entries: ${normalized.custodiansByKey.size}"
            }
            require(normalized.reportedHoldingsBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony holding slots: ${normalized.reportedHoldingsBySlot.size}"
            }
            require(normalized.reportedNonHolderBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony non-holder slots: ${normalized.reportedNonHolderBySlot.size}"
            }
            require(normalized.reportedYieldedBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony yielded slots: ${normalized.reportedYieldedBySlot.size}"
            }
            require(normalized.reportedYieldRankBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony yield rank slots: ${normalized.reportedYieldRankBySlot.size}"
            }
            require(normalized.reportedSeqBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony seq slots: ${normalized.reportedSeqBySlot.size}"
            }
            require(normalized.reportedStateSeqBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony stateSeq slots: ${normalized.reportedStateSeqBySlot.size}"
            }
            require(normalized.reportedAckedStateSeqBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony acked stateSeq slots: ${normalized.reportedAckedStateSeqBySlot.size}"
            }
            require(normalized.reportedRosterEpochBySlot.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony rosterEpoch slots: ${normalized.reportedRosterEpochBySlot.size}"
            }
            require(normalized.selfYieldedGenerations.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony self-yielded keys: ${normalized.selfYieldedGenerations.size}"
            }
            require(normalized.selfYieldRankByKey.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony self-yield-rank keys: ${normalized.selfYieldRankByKey.size}"
            }
            require(normalized.localHeldSinceStateSeq.size <= MAX_SNAPSHOT_ITEMS) {
                "Too many ceremony localHeldSinceStateSeq keys: ${normalized.localHeldSinceStateSeq.size}"
            }
            require(normalized.pinnedDkgLeaderBySession.size <= MAX_CEREMONY_PIN_ITEMS) {
                "Too many pinned DKG sessions: ${normalized.pinnedDkgLeaderBySession.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(CEREMONY_LEADERSHIP_VERSION)
            writer.putOpaque2((normalized.anchorSlot ?: "").encodeToByteArray())
            writer.putUint32(normalized.custodiansByKey.size.toLong())
            normalized.custodiansByKey.forEach { (keyId, slots) ->
                require(slots.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many custodian slots for key $keyId: ${slots.size}"
                }
                writer.putOpaque2(keyId.encodeToByteArray())
                writer.putUint32(slots.size.toLong())
                slots.forEach { slot ->
                    writer.putOpaque2(slot.encodeToByteArray())
                }
            }
            // v3/v4 synced CRDT metadata
            writer.putUint64(normalized.anchorVersion)
            writer.putOpaque2((normalized.anchorSetBySlot ?: "").encodeToByteArray())
            writer.putUint64(normalized.localSeq)
            writer.putOpaque2((normalized.lastPublishedFingerprint ?: "").encodeToByteArray())
            writer.putUint32(normalized.reportedHoldingsBySlot.size.toLong())
            normalized.reportedHoldingsBySlot.forEach { (slot, genByKey) ->
                require(genByKey.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many held keys for slot $slot: ${genByKey.size}"
                }
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint32(genByKey.size.toLong())
                genByKey.forEach { (keyId, gen) ->
                    writer.putOpaque2(keyId.encodeToByteArray())
                    writer.putUint32(gen.toLong())
                }
            }
            writer.putUint32(normalized.reportedNonHolderBySlot.size.toLong())
            normalized.reportedNonHolderBySlot.forEach { (slot, genByKey) ->
                require(genByKey.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many non-holder keys for slot $slot: ${genByKey.size}"
                }
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint32(genByKey.size.toLong())
                genByKey.forEach { (keyId, gen) ->
                    writer.putOpaque2(keyId.encodeToByteArray())
                    writer.putUint32(gen.toLong())
                }
            }
            writer.putUint32(normalized.reportedSeqBySlot.size.toLong())
            normalized.reportedSeqBySlot.forEach { (slot, seq) ->
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint64(seq)
            }
            writer.putUint32(normalized.selfYieldedGenerations.size.toLong())
            normalized.selfYieldedGenerations.forEach { (keyId, gen) ->
                writer.putOpaque2(keyId.encodeToByteArray())
                writer.putUint32(gen.toLong())
            }
            writer.putUint32(normalized.pinnedDkgLeaderBySession.size.toLong())
            normalized.pinnedDkgLeaderBySession.forEach { (sessionId, pin) ->
                writer.putOpaque2(sessionId.encodeToByteArray())
                writer.putOpaque2(pin.slot.encodeToByteArray())
                writer.putUint64(pin.anchorVersion)
            }
            // v4 replicated yield partition + causal stateSeq acks
            writer.putUint32(normalized.reportedYieldedBySlot.size.toLong())
            normalized.reportedYieldedBySlot.forEach { (slot, genByKey) ->
                require(genByKey.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many yielded keys for slot $slot: ${genByKey.size}"
                }
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint32(genByKey.size.toLong())
                genByKey.forEach { (keyId, gen) ->
                    writer.putOpaque2(keyId.encodeToByteArray())
                    writer.putUint32(gen.toLong())
                }
            }
            writer.putUint32(normalized.reportedStateSeqBySlot.size.toLong())
            normalized.reportedStateSeqBySlot.forEach { (slot, seq) ->
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint64(seq)
            }
            writer.putUint32(normalized.reportedAckedStateSeqBySlot.size.toLong())
            normalized.reportedAckedStateSeqBySlot.forEach { (slot, seq) ->
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint64(seq)
            }
            writer.putUint64(normalized.localStateSeq)
            writer.putUint32(normalized.localHeldSinceStateSeq.size.toLong())
            normalized.localHeldSinceStateSeq.forEach { (keyId, stateSeq) ->
                writer.putOpaque2(keyId.encodeToByteArray())
                writer.putUint64(stateSeq)
            }
            writer.putOpaque2((normalized.lastPublishedStateFingerprint ?: "").encodeToByteArray())
            // v5 monotonic yield ranks + pending self-authored anchor ack barrier
            writer.putUint32(normalized.reportedYieldRankBySlot.size.toLong())
            normalized.reportedYieldRankBySlot.forEach { (slot, rankByKey) ->
                require(rankByKey.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many yield rank keys for slot $slot: ${rankByKey.size}"
                }
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint32(rankByKey.size.toLong())
                rankByKey.forEach { (keyId, rank) ->
                    writer.putOpaque2(keyId.encodeToByteArray())
                    writer.putUint32(rank.toLong())
                }
            }
            writer.putUint32(normalized.selfYieldRankByKey.size.toLong())
            normalized.selfYieldRankByKey.forEach { (keyId, rank) ->
                writer.putOpaque2(keyId.encodeToByteArray())
                writer.putUint32(rank.toLong())
            }
            writer.putUint64(normalized.localAnchorPendingStateSeq)
            // v6 acknowledged sibling roster epochs + bounded wait timestamp
            writer.putUint32(normalized.reportedRosterEpochBySlot.size.toLong())
            normalized.reportedRosterEpochBySlot.forEach { (slot, epoch) ->
                writer.putOpaque2(slot.encodeToByteArray())
                writer.putUint64(epoch)
            }
            writer.putUint64(normalized.observedRosterEpoch)
            writer.putUint64(normalized.observedRosterEpochSinceEpochSeconds)
            return writer.toByteArray().also {
                require(it.size <= MAX_SNAPSHOT_BYTES) {
                    "Ceremony leadership snapshot exceeds maximum size: ${it.size}"
                }
            }
        }

        private fun decodePendingSignedStateWork(bytes: ByteArray): List<PendingSignedStateWork> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Pending signed-state work snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == PENDING_SIGNED_STATE_WORK_VERSION) {
                "Unsupported pending signed-state work snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid pending signed-state work count: $count"
            }
            val entries = List(count) {
                val kind = reader.readUint8()
                val chatRoomId = reader.readOpaque2().decodeToString().lowercase()
                val targetSlot = reader.readOpaque2().decodeToString().lowercase()
                val createdAt = reader.readUint64()
                require(kind == SIGNED_STATE_WORK_PUSH || kind == SIGNED_STATE_WORK_REQUEST) {
                    "Invalid pending signed-state work kind: $kind"
                }
                require(chatRoomId.isNotEmpty() && targetSlot.isNotEmpty()) {
                    "Pending signed-state work missing required identifiers"
                }
                PendingSignedStateWork(
                    kind = kind,
                    chatRoomId = chatRoomId,
                    targetSlot = targetSlot,
                    createdAt = createdAt,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending signed-state work snapshot" }
            return entries
        }

        private fun decodeCeremonyLeadership(bytes: ByteArray): CeremonyLeadershipConfig {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) {
                "Ceremony leadership snapshot exceeds maximum size: ${bytes.size}"
            }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(
                version == CEREMONY_LEADERSHIP_VERSION_V1 ||
                    version == CEREMONY_LEADERSHIP_VERSION_V2 ||
                    version == CEREMONY_LEADERSHIP_VERSION_V3 ||
                    version == CEREMONY_LEADERSHIP_VERSION_V4 ||
                    version == CEREMONY_LEADERSHIP_VERSION_V5 ||
                    version == CEREMONY_LEADERSHIP_VERSION,
            ) {
                "Unsupported ceremony leadership snapshot: $version"
            }
            val isV3OrNewer = version >= CEREMONY_LEADERSHIP_VERSION_V3
            val isV4OrNewer = version >= CEREMONY_LEADERSHIP_VERSION_V4
            val isV5OrNewer = version >= CEREMONY_LEADERSHIP_VERSION_V5
            val isV6 = version == CEREMONY_LEADERSHIP_VERSION
            val anchorRaw = reader.readOpaque2().decodeToString().trim().lowercase()
            val anchor = anchorRaw.takeIf { it.isNotEmpty() }
            val keyCount = reader.readUint32().toInt()
            require(keyCount in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid ceremony custody key count: $keyCount"
            }
            val custodians = linkedMapOf<HexKey, Set<HexKey>>()
            repeat(keyCount) {
                val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                require(keyId.isNotEmpty()) { "Ceremony custody key id is empty" }
                val slotCount = reader.readUint32().toInt()
                require(slotCount in 1..MAX_SNAPSHOT_ITEMS) {
                    "Invalid ceremony custody slot count for $keyId: $slotCount"
                }
                val slots = linkedSetOf<HexKey>()
                repeat(slotCount) {
                    val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                    require(slot.isNotEmpty()) { "Ceremony custody slot is empty for $keyId" }
                    slots += slot
                }
                custodians[keyId] = slots
            }
            if (version == CEREMONY_LEADERSHIP_VERSION_V1) {
                require(!reader.hasRemaining) { "Trailing data in ceremony leadership snapshot" }
                return CeremonyLeadershipConfig(
                    anchorSlot = anchor,
                    anchorVersion = if (anchor != null) 1L else 0L,
                    anchorSetBySlot = anchor,
                    custodiansByKey = custodians,
                )
            }
            val anchorVersion = reader.readUint64()
            require(anchorVersion in 0L..CeremonyCustodyPayloadV1.MAX_ANCHOR_VERSION) {
                "Invalid ceremony anchor version: $anchorVersion"
            }
            val anchorSetBy = reader.readOpaque2().decodeToString().trim().lowercase().takeIf { it.isNotEmpty() }
            if (isV3OrNewer) {
                if (anchor != null) {
                    require(anchorVersion > 0L && anchorSetBy != null) {
                        "Inconsistent anchor metadata in ceremony leadership snapshot"
                    }
                }
                if (anchorVersion > 0L) {
                    require(anchorSetBy != null) {
                        "Missing anchor author for version $anchorVersion"
                    }
                }
            }
            val localSeq = reader.readUint64()
            require(localSeq >= 0L) { "Invalid ceremony localSeq: $localSeq" }
            val lastFingerprint = reader.readOpaque2().decodeToString().takeIf { it.isNotEmpty() }
            val holdingSlotCount = reader.readUint32().toInt()
            require(holdingSlotCount in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid ceremony holding slot count: $holdingSlotCount"
            }
            val reportedHoldings = linkedMapOf<HexKey, Map<HexKey, Int>>()
            repeat(holdingSlotCount) {
                val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                require(slot.isNotEmpty()) { "Ceremony holding slot is empty" }
                val heldCount = reader.readUint32().toInt()
                require(heldCount in 1..MAX_SNAPSHOT_ITEMS) {
                    "Invalid ceremony held key count for $slot: $heldCount"
                }
                val keys = linkedMapOf<HexKey, Int>()
                repeat(heldCount) {
                    val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                    require(keyId.isNotEmpty()) { "Ceremony held key id is empty for $slot" }
                    if (isV3OrNewer) {
                        val rawGen = reader.readUint32()
                        require(rawGen in 0L..Int.MAX_VALUE.toLong()) { "Invalid ceremony held generation: $rawGen" }
                        keys[keyId] = rawGen.toInt()
                    }
                }
                if (isV3OrNewer) {
                    reportedHoldings[slot] = keys
                }
            }
            val reportedNonHolders = linkedMapOf<HexKey, Map<HexKey, Int>>()
            if (isV3OrNewer) {
                val nonHolderSlotCount = reader.readUint32().toInt()
                require(nonHolderSlotCount in 0..MAX_SNAPSHOT_ITEMS) {
                    "Invalid ceremony non-holder slot count: $nonHolderSlotCount"
                }
                repeat(nonHolderSlotCount) {
                    val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                    require(slot.isNotEmpty()) { "Ceremony non-holder slot is empty" }
                    val nonHolderCount = reader.readUint32().toInt()
                    require(nonHolderCount in 1..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony non-holder key count for $slot: $nonHolderCount"
                    }
                    val keys = linkedMapOf<HexKey, Int>()
                    repeat(nonHolderCount) {
                        val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(keyId.isNotEmpty()) { "Ceremony non-holder key id is empty for $slot" }
                        val rawGen = reader.readUint32()
                        require(rawGen in 0L..Int.MAX_VALUE.toLong()) { "Invalid ceremony non-holder generation: $rawGen" }
                        keys[keyId] = rawGen.toInt()
                    }
                    reportedNonHolders[slot] = keys
                }
            }
            val seqSlotCount = reader.readUint32().toInt()
            require(seqSlotCount in 0..MAX_SNAPSHOT_ITEMS) {
                "Invalid ceremony seq slot count: $seqSlotCount"
            }
            val reportedSeqs = linkedMapOf<HexKey, Long>()
            repeat(seqSlotCount) {
                val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                require(slot.isNotEmpty()) { "Ceremony seq slot is empty" }
                val seq = reader.readUint64()
                require(seq > 0L) { "Invalid ceremony seq for $slot: $seq" }
                if (isV3OrNewer) {
                    reportedSeqs[slot] = seq
                }
            }
            val selfYielded = linkedMapOf<HexKey, Int>()
            val pinnedDkgLeaders = linkedMapOf<HexKey, PinnedDkgLeader>()
            val reportedYielded = linkedMapOf<HexKey, Map<HexKey, Int>>()
            val reportedYieldRanks = linkedMapOf<HexKey, Map<HexKey, Int>>()
            val selfYieldRanks = linkedMapOf<HexKey, Int>()
            val reportedStateSeqs = linkedMapOf<HexKey, Long>()
            val reportedAckedStateSeqs = linkedMapOf<HexKey, Long>()
            val reportedRosterEpochs = linkedMapOf<HexKey, Long>()
            var observedRosterEpoch = 0L
            var observedRosterEpochSinceEpochSeconds = 0L
            var localStateSeq = 0L
            var localAnchorPendingStateSeq = 0L
            val localHeldSinceStateSeq = linkedMapOf<HexKey, Long>()
            var lastStateFingerprint: String? = null
            if (isV3OrNewer && reader.hasRemaining) {
                val yieldedCount = reader.readUint32().toInt()
                require(yieldedCount in 0..MAX_SNAPSHOT_ITEMS) {
                    "Invalid ceremony self-yielded key count: $yieldedCount"
                }
                repeat(yieldedCount) {
                    val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                    require(keyId.isNotEmpty()) { "Ceremony self-yielded key id is empty" }
                    val rawGen = reader.readUint32()
                    require(rawGen in 0L..Int.MAX_VALUE.toLong()) { "Invalid ceremony self-yielded generation: $rawGen" }
                    val gen = rawGen.toInt()
                    val existing = selfYielded[keyId]
                    selfYielded[keyId] = if (existing == null) gen else minOf(existing, gen)
                }
                if (isV4OrNewer || reader.hasRemaining) {
                    val pinnedCount = reader.readUint32().toInt()
                    require(pinnedCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid pinned DKG session count: $pinnedCount"
                    }
                    repeat(pinnedCount) {
                        val sessionId = reader.readOpaque2().decodeToString().trim().lowercase()
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        val pinAnchorVersion = if (isV4OrNewer) {
                            val parsed = reader.readUint64()
                            require(parsed in 0L..CeremonyCustodyPayloadV1.MAX_ANCHOR_VERSION) {
                                "Invalid pinned DKG anchorVersion: $parsed"
                            }
                            parsed
                        } else {
                            0L
                        }
                        require(sessionId.isNotEmpty() && slot.isNotEmpty()) {
                            "Pinned DKG session entry is empty"
                        }
                        if (pinnedDkgLeaders.size < MAX_CEREMONY_PIN_ITEMS || pinnedDkgLeaders.containsKey(sessionId)) {
                            pinnedDkgLeaders[sessionId] = PinnedDkgLeader(slot = slot, anchorVersion = pinAnchorVersion)
                        }
                    }
                }
                if (isV4OrNewer) {
                    val yieldedSlotCount = reader.readUint32().toInt()
                    require(yieldedSlotCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony yielded slot count: $yieldedSlotCount"
                    }
                    repeat(yieldedSlotCount) {
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(slot.isNotEmpty()) { "Ceremony yielded slot is empty" }
                        val keyCountForSlot = reader.readUint32().toInt()
                        require(keyCountForSlot in 1..MAX_SNAPSHOT_ITEMS) {
                            "Invalid ceremony yielded key count for $slot: $keyCountForSlot"
                        }
                        val keys = linkedMapOf<HexKey, Int>()
                        repeat(keyCountForSlot) {
                            val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                            require(keyId.isNotEmpty()) { "Ceremony yielded key id is empty for $slot" }
                            val rawGen = reader.readUint32()
                            require(rawGen in 0L..Int.MAX_VALUE.toLong()) { "Invalid ceremony yielded generation: $rawGen" }
                            keys[keyId] = rawGen.toInt()
                        }
                        reportedYielded[slot] = keys
                    }
                    val stateSeqCount = reader.readUint32().toInt()
                    require(stateSeqCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony stateSeq slot count: $stateSeqCount"
                    }
                    repeat(stateSeqCount) {
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(slot.isNotEmpty()) { "Ceremony stateSeq slot is empty" }
                        val seq = reader.readUint64()
                        require(seq > 0L) { "Invalid ceremony stateSeq for $slot: $seq" }
                        reportedStateSeqs[slot] = seq
                    }
                    val ackedCount = reader.readUint32().toInt()
                    require(ackedCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony acked stateSeq slot count: $ackedCount"
                    }
                    repeat(ackedCount) {
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(slot.isNotEmpty()) { "Ceremony acked stateSeq slot is empty" }
                        val seq = reader.readUint64()
                        require(seq > 0L) { "Invalid ceremony acked stateSeq for $slot: $seq" }
                        reportedAckedStateSeqs[slot] = seq
                    }
                    localStateSeq = reader.readUint64()
                    require(localStateSeq >= 0L) { "Invalid ceremony localStateSeq: $localStateSeq" }
                    val heldSinceCount = reader.readUint32().toInt()
                    require(heldSinceCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony localHeldSinceStateSeq count: $heldSinceCount"
                    }
                    repeat(heldSinceCount) {
                        val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(keyId.isNotEmpty()) { "Ceremony localHeldSinceStateSeq key id is empty" }
                        val seq = reader.readUint64()
                        require(seq > 0L) { "Invalid ceremony localHeldSinceStateSeq for $keyId: $seq" }
                        localHeldSinceStateSeq[keyId] = seq
                    }
                    lastStateFingerprint = reader.readOpaque2().decodeToString().takeIf { it.isNotEmpty() }
                }
                if (isV5OrNewer) {
                    val rankSlotCount = reader.readUint32().toInt()
                    require(rankSlotCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony yield rank slot count: $rankSlotCount"
                    }
                    repeat(rankSlotCount) {
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(slot.isNotEmpty()) { "Ceremony yield rank slot is empty" }
                        val keyCountForSlot = reader.readUint32().toInt()
                        require(keyCountForSlot in 1..MAX_SNAPSHOT_ITEMS) {
                            "Invalid ceremony yield rank key count for $slot: $keyCountForSlot"
                        }
                        val keys = linkedMapOf<HexKey, Int>()
                        repeat(keyCountForSlot) {
                            val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                            require(keyId.isNotEmpty()) { "Ceremony yield rank key id is empty for $slot" }
                            val rawRank = reader.readUint32()
                            require(rawRank in 1L..Int.MAX_VALUE.toLong()) { "Invalid ceremony yield rank: $rawRank" }
                            keys[keyId] = rawRank.toInt()
                        }
                        reportedYieldRanks[slot] = keys
                    }
                    val selfRankCount = reader.readUint32().toInt()
                    require(selfRankCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony self yield rank count: $selfRankCount"
                    }
                    repeat(selfRankCount) {
                        val keyId = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(keyId.isNotEmpty()) { "Ceremony self yield rank key id is empty" }
                        val rawRank = reader.readUint32()
                        require(rawRank in 1L..Int.MAX_VALUE.toLong()) { "Invalid ceremony self yield rank: $rawRank" }
                        selfYieldRanks[keyId] = rawRank.toInt()
                    }
                    localAnchorPendingStateSeq = reader.readUint64()
                    require(localAnchorPendingStateSeq >= 0L) {
                        "Invalid ceremony localAnchorPendingStateSeq: $localAnchorPendingStateSeq"
                    }
                }
                if (isV6) {
                    val rosterEpochCount = reader.readUint32().toInt()
                    require(rosterEpochCount in 0..MAX_SNAPSHOT_ITEMS) {
                        "Invalid ceremony rosterEpoch slot count: $rosterEpochCount"
                    }
                    repeat(rosterEpochCount) {
                        val slot = reader.readOpaque2().decodeToString().trim().lowercase()
                        require(slot.isNotEmpty()) { "Ceremony rosterEpoch slot is empty" }
                        val epoch = reader.readUint64()
                        require(epoch > 0L) { "Invalid ceremony rosterEpoch for $slot: $epoch" }
                        reportedRosterEpochs[slot] = epoch
                    }
                    observedRosterEpoch = reader.readUint64()
                    require(observedRosterEpoch >= 0L) {
                        "Invalid ceremony observedRosterEpoch: $observedRosterEpoch"
                    }
                    observedRosterEpochSinceEpochSeconds = reader.readUint64()
                    require(observedRosterEpochSinceEpochSeconds >= 0L) {
                        "Invalid ceremony observedRosterEpochSinceEpochSeconds: $observedRosterEpochSinceEpochSeconds"
                    }
                }
            }
            require(!reader.hasRemaining) { "Trailing data in ceremony leadership snapshot" }
            val effectiveYielded = if (isV4OrNewer) reportedYielded else reportedNonHolders
            return CeremonyLeadershipConfig(
                anchorSlot = anchor,
                anchorVersion = if (anchor != null && anchorVersion == 0L) 1L else anchorVersion,
                anchorSetBySlot = if (anchor != null) (anchorSetBy ?: anchor) else anchorSetBy,
                custodiansByKey = custodians,
                reportedHoldingsBySlot = if (isV3OrNewer) reportedHoldings else emptyMap(),
                reportedNonHolderBySlot = if (isV3OrNewer) reportedNonHolders else emptyMap(),
                reportedYieldedBySlot = if (isV3OrNewer) effectiveYielded else emptyMap(),
                reportedYieldRankBySlot = if (isV5OrNewer) reportedYieldRanks else emptyMap(),
                selfYieldedGenerations = if (isV3OrNewer) selfYielded else emptyMap(),
                selfYieldRankByKey = if (isV5OrNewer) selfYieldRanks else emptyMap(),
                pinnedDkgLeaderBySession = if (isV3OrNewer) pinnedDkgLeaders else emptyMap(),
                reportedSeqBySlot = if (isV3OrNewer) reportedSeqs else emptyMap(),
                reportedStateSeqBySlot = if (isV4OrNewer) reportedStateSeqs else emptyMap(),
                reportedAckedStateSeqBySlot = if (isV4OrNewer) reportedAckedStateSeqs else emptyMap(),
                reportedRosterEpochBySlot = if (isV6) reportedRosterEpochs else emptyMap(),
                observedRosterEpoch = if (isV6) observedRosterEpoch else 0L,
                observedRosterEpochSinceEpochSeconds = if (isV6) observedRosterEpochSinceEpochSeconds else 0L,
                localSeq = localSeq,
                localStateSeq = if (isV4OrNewer) localStateSeq else localSeq,
                localAnchorPendingStateSeq = if (isV5OrNewer) localAnchorPendingStateSeq else 0L,
                localHeldSinceStateSeq = if (isV4OrNewer) localHeldSinceStateSeq else emptyMap(),
                lastPublishedFingerprint = if (isV6) lastFingerprint else null,
                lastPublishedStateFingerprint = if (isV6) lastStateFingerprint else null,
            )
        }
    }
}
