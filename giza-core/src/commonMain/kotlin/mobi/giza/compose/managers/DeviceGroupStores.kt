package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutbox
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutboxStore
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrustStore
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWorkStore
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupConfig
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageStore
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageBundleStore
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.extensions.toHex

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

data class PendingSiblingWelcome(
    val key: String,
    val groupId: String,
    val senderSlot: HexKey,
    val innerEventJson: String,
    val senderLeafIndex: Int,
    val epoch: Long,
    val createdAt: Long,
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
    internal val ownerPublicKey: String
        get() = owner
    private val pendingWelcomeMutex = Mutex()
    private val pendingInboundWelcomeMutex = Mutex()
    private val outboxSaveMutex = Mutex()
    private val pendingSiblingWelcomeMutex = Mutex()
    private val pendingAppEventMutex = Mutex()
    private val epochLeafSlotsMutex = Mutex()
    internal var resolveOutboxRelaysForGroup: (suspend (String) -> List<String>)? = null
    internal var beforeTrustSaveHookForTest: (() -> Unit)? = null
    internal var beforeWorkSaveHookForTest: (() -> Unit)? = null
    internal var beforeInboundWelcomeSaveHookForTest: (() -> Unit)? = null
    internal var beforeOutboxSaveHookForTest: (() -> Unit)? = null
    internal var beforePendingSiblingWelcomeSaveForTest: ((PendingSiblingWelcome) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforePendingAppEventSaveForTest: (suspend (PendingDeviceGroupAppEvent) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var beforeLoadEpochLeafSlotsForTest: (() -> Unit)? = null

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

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

    val work = object : DeviceGroupWorkStore {
        override suspend fun load(): DeviceGroupWork? = loadBlob(WORK)?.let { DeviceGroupWork.decode(it) }

        override suspend fun save(work: DeviceGroupWork) {
            beforeWorkSaveHookForTest?.invoke()
            saveBlob(WORK, work.encode())
        }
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

    suspend fun loadPendingLinkWelcomes(): List<PendingLinkWelcome> =
        loadBlob(PENDING_LINK_WELCOMES)?.let(::decodePendingLinkWelcomes).orEmpty()

    suspend fun savePendingLinkWelcome(welcome: PendingLinkWelcome) {
        checkActive()
        val normalized = welcome.copy(nostrGroupId = welcome.nostrGroupId.lowercase())
        pendingWelcomeMutex.withLock {
            checkActive()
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
    )

    /** Decode every recovery record before startup can replace it with fresh state. */
    suspend fun preflightRecovery(allowCanonicalizationWrite: Boolean = true) {
        preflightRecoveryWithResult(allowCanonicalizationWrite)
    }

    /** Same as [preflightRecovery], returning quarantined and migrated group IDs for engine reconciliation. */
    internal suspend fun preflightRecoveryWithResult(allowCanonicalizationWrite: Boolean = true): PreflightRecoveryResult {
        val blobDao = database.marmotDeviceGroupBlobDao()
        val legacyKnownBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        val knownValidators: List<Pair<String, (ByteArray) -> Unit>> = listOf(
            KEY_PACKAGE_ROTATION to ::validateRotationSnapshot,
            PENDING_LINK_WELCOMES to { decodePendingLinkWelcomes(it) },
            PENDING_INBOUND_LINK_WELCOMES to { decodePendingInboundLinkWelcomes(it) },
            PENDING_SIBLING_WELCOMES to { decodePendingSiblingWelcomes(it) },
            PENDING_APP_EVENTS to { decodePendingAppEvents(it) },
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
        workStore = work,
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
        private const val KEY_PACKAGE_ROTATION = "key_package_rotation"
        private const val PENDING_LINK_WELCOMES = "pending_link_welcomes"
        private const val PENDING_INBOUND_LINK_WELCOMES = "pending_inbound_link_welcomes"
        private const val OUTBOX = "outbox"
        private const val OUTBOX_RELAYS = "outbox_relays"
        private const val PENDING_SIBLING_WELCOMES = "pending_sibling_welcomes"
        private const val PENDING_APP_EVENTS = "pending_app_events"
        private const val EPOCH_LEAF_SLOTS = "epoch_leaf_slots"
        private const val RETAINED_EPOCHS_PREFIX = "retained_epochs:"
        private const val RETAINED_EPOCHS_PREFIX_END = "retained_epochs;"
        private const val QUARANTINED_MISFILED_PREFIX = "quarantined_misfiled_room:"
        private const val QUARANTINED_MISFILED_PREFIX_END = "quarantined_misfiled_room;"
        private const val ROTATION_SNAPSHOT_VERSION = 5
        private const val PENDING_WELCOMES_VERSION = 1
        private const val PENDING_INBOUND_LINK_WELCOMES_VERSION = 1
        private const val OUTBOX_RELAYS_VERSION = 1
        private const val PENDING_SIBLING_WELCOMES_VERSION = 2
        private const val PENDING_APP_EVENTS_VERSION = 2
        private const val EPOCH_LEAF_SLOTS_VERSION = 1
        private const val QUARANTINED_MISFILED_VERSION = 1
        private const val LEGACY_QUARANTINED_MISFILED_V2_VERSION = 2
        private const val LEGACY_MAX_QUARANTINED_SNAPSHOTS = 16
        private const val MAX_PENDING_INBOUND_LINK_WELCOMES = 8
        private const val MAX_OUTBOX_RELAY_ENTRIES = 512
        private const val MAX_RELAYS_PER_OUTBOX_ENTRY = 64
        private const val RETAINED_EPOCHS_VERSION = 1
        private const val MAX_SNAPSHOT_ITEMS = 4096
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
    }
}
