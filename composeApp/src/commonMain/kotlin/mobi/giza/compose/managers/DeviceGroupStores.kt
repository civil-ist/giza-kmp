package mobi.giza.compose.managers

import com.vitorpamplona.marmot.features.accountSync.AccountSyncState
import com.vitorpamplona.marmot.features.accountSync.AccountSyncStore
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
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState

data class PendingLinkWelcome(
    val eventId: String,
    val nostrGroupId: String,
    val minEpoch: Long,
    val relays: List<String>,
    val expiresAt: Long,
    val eventJson: String,
)

data class PendingDeviceGroupEvent(
    val eventId: String,
    val nostrGroupId: String,
    val eventJson: String,
    val targetRelays: List<String> = emptyList(),
)

internal data class PendingRoomAdmission(
    val routingId: String,
    val founded: Boolean,
)

/** Encrypted, room-independent stores for one account's hidden device group. */
class DeviceGroupStores(
    private val database: GizaDatabase,
    ownerPublicKey: String,
    private val active: () -> Boolean = { true },
) {
    internal val ownerPublicKey: String = ownerPublicKey.lowercase()
    private val owner = this.ownerPublicKey
    private val pendingWelcomeMutex = Mutex()
    private val pendingOutboxMutex = Mutex()
    private val pendingCriticalOutboxMutex = Mutex()
    private val pendingCatchupMutex = Mutex()
    private val pendingRoomAdmissionsMutex = Mutex()

    internal var maxCriticalOutboxShards: Int = MAX_CRITICAL_OUTBOX_SHARDS

    internal val maxCriticalOutboxEvents: Int
        get() {
            val shards = maxCriticalOutboxShards
            require(shards >= 1) { "Invalid maxCriticalOutboxShards: $shards" }
            return MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD * shards
        }

    internal val maxCriticalOutboxBytes: Int
        get() {
            val shards = maxCriticalOutboxShards
            require(shards >= 1) { "Invalid maxCriticalOutboxShards: $shards" }
            return MAX_SNAPSHOT_BYTES * shards
        }

    @kotlin.concurrent.Volatile
    internal var drainWriteCheck: () -> Boolean = active

    private fun checkActive(allowDuringDrain: Boolean = false) {
        val allowed = active() || (allowDuringDrain && drainWriteCheck())
        check(allowed) { "The profile's Marmot engine has been retired" }
    }

    private suspend fun loadBlob(name: String): ByteArray? = database.marmotDeviceGroupBlobDao().get(owner, name)?.bytes

    private suspend fun saveBlob(name: String, bytes: ByteArray, allowDuringDrain: Boolean = false) {
        checkActive(allowDuringDrain)
        database.withMonotonicStateAdvance {
            database.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, name, bytes))
        }
    }

    val mls = object : MlsGroupStateStore {
        override suspend fun save(nostrGroupId: String, state: ByteArray) {
            checkActive()
            val groupId = nostrGroupId.lowercase()
            database.withMonotonicStateAdvance {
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

        override suspend fun save(trust: DeviceGroupTrust) = saveBlob(TRUST, trust.encode())
    }

    val privateKeyPackages = object : PrivateKeyPackageStore {
        override suspend fun load(): PrivateKeyPackages? = loadBlob(PRIVATE_KEY_PACKAGES)?.let { PrivateKeyPackages.decode(it) }

        override suspend fun save(keyPackages: PrivateKeyPackages) = saveBlob(PRIVATE_KEY_PACKAGES, keyPackages.encode())
    }

    val accountSync = object : AccountSyncStore {
        override suspend fun load(): AccountSyncState? = loadBlob(ACCOUNT_SYNC)?.let { bytes ->
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Account sync state exceeds maximum size: ${bytes.size}" }
            AccountSyncState.decode(bytes)
        }

        override suspend fun save(state: AccountSyncState) {
            val encoded = state.encode()
            require(encoded.size <= MAX_SNAPSHOT_BYTES) { "Account sync state exceeds maximum size: ${encoded.size}" }
            saveBlob(ACCOUNT_SYNC, encoded)
        }
    }

    val work = object : DeviceGroupWorkStore {
        override suspend fun load(): DeviceGroupWork? = loadBlob(WORK)?.let { bytes ->
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Device-group work state exceeds maximum size: ${bytes.size}" }
            DeviceGroupWork.decode(bytes)
        }

        override suspend fun save(work: DeviceGroupWork) {
            val encoded = work.encode()
            require(encoded.size <= MAX_SNAPSHOT_BYTES) { "Device-group work state exceeds maximum size: ${encoded.size}" }
            saveBlob(WORK, encoded)
        }
    }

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

    suspend fun loadPendingOutboxEvents(): List<PendingDeviceGroupEvent> =
        loadBlob(PENDING_OUTBOX_EVENTS)?.let { decodePendingOutboxEvents(it, MAX_PENDING_OUTBOX_EVENTS) }.orEmpty()

    suspend fun pendingOutboxCount(): Int = loadPendingOutboxEvents().size

    suspend fun pendingOutboxSnapshotBytes(): Int = loadBlob(PENDING_OUTBOX_EVENTS)?.size ?: 0

    suspend fun remainingOutboxCapacity(): Int =
        (MAX_PENDING_OUTBOX_EVENTS - loadPendingOutboxEvents().size).coerceAtLeast(0)

    suspend fun remainingOutboxBytes(): Int = (MAX_SNAPSHOT_BYTES - pendingOutboxSnapshotBytes()).coerceAtLeast(0)

    suspend fun enqueuePendingOutboxEvents(events: List<PendingDeviceGroupEvent>, allowDuringDrain: Boolean = false) {
        if (events.isEmpty()) return
        checkActive(allowDuringDrain)
        val normalized = events.map {
            it.copy(
                nostrGroupId = it.nostrGroupId.lowercase(),
                targetRelays = it.targetRelays.distinct(),
            )
        }
        pendingOutboxMutex.withLock {
            checkActive(allowDuringDrain)
            val incomingIds = normalized.mapTo(hashSetOf()) { it.eventId }
            val merged = (loadPendingOutboxEvents().filterNot { it.eventId in incomingIds } + normalized)
                .distinctBy { it.eventId }
            check(merged.size <= MAX_PENDING_OUTBOX_EVENTS) {
                "Pending device-group outbox is full ($MAX_PENDING_OUTBOX_EVENTS)"
            }
            val encoded = encodePendingOutboxEvents(merged, MAX_PENDING_OUTBOX_EVENTS)
            saveBlob(PENDING_OUTBOX_EVENTS, encoded, allowDuringDrain = allowDuringDrain)
        }
    }

    suspend fun removePendingOutboxEvent(eventId: String, allowDuringDrain: Boolean = false) {
        checkActive(allowDuringDrain)
        pendingOutboxMutex.withLock {
            checkActive(allowDuringDrain)
            val current = loadPendingOutboxEvents()
            val remaining = current.filterNot { it.eventId == eventId }
            if (remaining.size == current.size) return
            database.withMonotonicStateAdvance {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOX_EVENTS)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_OUTBOX_EVENTS,
                            encodePendingOutboxEvents(remaining, MAX_PENDING_OUTBOX_EVENTS),
                        ),
                    )
                }
            }
        }
    }

    private data class CriticalShard(
        val name: String,
        val index: Int,
        val entries: List<PendingDeviceGroupEvent>,
        val byteSize: Int,
    )

    private suspend fun loadCriticalShardsLocked(): List<CriticalShard> {
        val blobDao = database.marmotDeviceGroupBlobDao()
        val out = mutableListOf<CriticalShard>()
        blobDao.get(owner, PENDING_CRITICAL_OUTBOX_EVENTS)?.let { shard0 ->
            val decoded = decodePendingOutboxEvents(shard0.bytes, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD)
            out += CriticalShard(PENDING_CRITICAL_OUTBOX_EVENTS, 0, decoded, shard0.bytes.size)
        }
        val overflowBlobs = blobDao.getByNameRange(
            owner,
            PENDING_CRITICAL_OUTBOX_SHARD_PREFIX,
            PENDING_CRITICAL_OUTBOX_SHARD_PREFIX_END,
        )
        val parsedOverflow = overflowBlobs.map { blob ->
            val suffix = blob.name.removePrefix(PENDING_CRITICAL_OUTBOX_SHARD_PREFIX)
            val index = parseCriticalShardIndex(suffix)
                ?: throw IllegalArgumentException("Malformed critical outbox shard name: ${blob.name}")
            val decoded = decodePendingOutboxEvents(blob.bytes, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD)
            CriticalShard(blob.name, index, decoded, blob.bytes.size)
        }.sortedBy { it.index }
        out += parsedOverflow
        return out
    }

    suspend fun loadPendingCriticalOutboxEvents(): List<PendingDeviceGroupEvent> =
        loadCriticalShardsLocked().flatMap { it.entries }

    suspend fun pendingCriticalOutboxCount(): Int = loadPendingCriticalOutboxEvents().size

    suspend fun pendingCriticalOutboxSnapshotBytes(): Int =
        loadCriticalShardsLocked().sumOf { it.byteSize }

    suspend fun remainingCriticalOutboxCapacity(): Int =
        (maxCriticalOutboxEvents - loadPendingCriticalOutboxEvents().size).coerceAtLeast(0)

    suspend fun remainingCriticalOutboxBytes(): Int =
        (maxCriticalOutboxBytes - pendingCriticalOutboxSnapshotBytes()).coerceAtLeast(0)

    private fun packCriticalShards(entries: List<PendingDeviceGroupEvent>): List<Pair<String, ByteArray>> {
        if (entries.isEmpty()) return emptyList()
        val shardChunks = mutableListOf<MutableList<PendingDeviceGroupEvent>>()
        var currentChunk = mutableListOf<PendingDeviceGroupEvent>()
        var currentBytes = OUTBOX_HEADER_BYTES
        for (entry in entries) {
            val entryBytes = estimatedEncodedEntryBytes(entry)
            require(OUTBOX_HEADER_BYTES + entryBytes <= MAX_SNAPSHOT_BYTES) {
                "Critical outbox entry exceeds single-shard size ceiling: $entryBytes"
            }
            val fitsCurrent = currentChunk.isNotEmpty() &&
                currentChunk.size < MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD &&
                currentBytes + entryBytes <= MAX_SNAPSHOT_BYTES
            if (fitsCurrent) {
                currentChunk += entry
                currentBytes += entryBytes
            } else {
                if (currentChunk.isNotEmpty()) shardChunks += currentChunk
                currentChunk = mutableListOf(entry)
                currentBytes = OUTBOX_HEADER_BYTES + entryBytes
            }
        }
        if (currentChunk.isNotEmpty()) shardChunks += currentChunk
        val allowedShards = maxCriticalOutboxShards.also {
            require(it >= 1) { "Invalid maxCriticalOutboxShards: $it" }
        }
        check(shardChunks.size <= allowedShards) {
            "Pending critical device-group outbox is full ($maxCriticalOutboxEvents across $allowedShards shards)"
        }
        return shardChunks.mapIndexed { idx, chunk ->
            criticalShardBlobName(idx) to encodePendingOutboxEvents(chunk, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD)
        }
    }

    suspend fun enqueuePendingCriticalOutboxEvents(events: List<PendingDeviceGroupEvent>, allowDuringDrain: Boolean = false) {
        if (events.isEmpty()) return
        checkActive(allowDuringDrain)
        val normalized = events.map {
            it.copy(
                nostrGroupId = it.nostrGroupId.lowercase(),
                targetRelays = it.targetRelays.distinct(),
            )
        }
        pendingCriticalOutboxMutex.withLock {
            checkActive(allowDuringDrain)
            val existingShards = loadCriticalShardsLocked()
            val existingEntries = existingShards.flatMap { it.entries }
            val incomingIds = normalized.mapTo(hashSetOf()) { it.eventId }
            val merged = (existingEntries.filterNot { it.eventId in incomingIds } + normalized)
                .distinctBy { it.eventId }
            check(merged.size <= maxCriticalOutboxEvents) {
                "Pending critical device-group outbox is full ($maxCriticalOutboxEvents)"
            }
            val packed = packCriticalShards(merged)
            val targetNames = packed.mapTo(hashSetOf()) { it.first }
            val obsoleteNames = existingShards.map { it.name }.filterNot { it in targetNames }
            checkActive(allowDuringDrain)
            database.withMonotonicStateAdvance {
                val blobDao = database.marmotDeviceGroupBlobDao()
                obsoleteNames.forEach { oldName -> blobDao.deleteIgnoringOwnerCase(owner, oldName) }
                packed.forEach { (blobName, bytes) ->
                    blobDao.upsert(MarmotDeviceGroupBlob(owner, blobName, bytes))
                }
            }
        }
    }

    suspend fun removePendingCriticalOutboxEvent(eventId: String, allowDuringDrain: Boolean = false) {
        checkActive(allowDuringDrain)
        pendingCriticalOutboxMutex.withLock {
            checkActive(allowDuringDrain)
            val existingShards = loadCriticalShardsLocked()
            val affectedShards = existingShards.filter { shard ->
                shard.entries.any { it.eventId == eventId }
            }
            if (affectedShards.isEmpty()) return
            database.withMonotonicStateAdvance {
                val blobDao = database.marmotDeviceGroupBlobDao()
                affectedShards.forEach { shard ->
                    val remaining = shard.entries.filterNot { it.eventId == eventId }
                    if (remaining.isEmpty()) {
                        blobDao.deleteIgnoringOwnerCase(owner, shard.name)
                    } else {
                        blobDao.upsert(
                            MarmotDeviceGroupBlob(
                                owner,
                                shard.name,
                                encodePendingOutboxEvents(remaining, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD),
                            ),
                        )
                    }
                }
            }
        }
    }

    internal suspend fun loadPendingCatchupSince(): Map<String, Long> =
        loadBlob(PENDING_CATCHUP_SINCE)
            ?.let(::decodePendingCatchupSince)
            .orEmpty()

    internal suspend fun recordPendingCatchupSince(
        groupId: String,
        sinceEpochSecs: Long,
        allowDuringDrain: Boolean = false,
    ) {
        checkActive(allowDuringDrain)
        val normalizedGroupId = groupId.lowercase()
        val boundedSince = sinceEpochSecs.coerceAtLeast(0L)
        pendingCatchupMutex.withLock {
            checkActive(allowDuringDrain)
            val current = loadPendingCatchupSince()
            val existing = current[normalizedGroupId]
            val mergedSince = if (existing == null) boundedSince else minOf(existing, boundedSince)
            if (existing == mergedSince) return
            val updated = LinkedHashMap(current)
            updated[normalizedGroupId] = mergedSince
            check(updated.size <= MAX_PENDING_CATCHUP_GROUPS) {
                "Pending catch-up watermarks full ($MAX_PENDING_CATCHUP_GROUPS)"
            }
            saveBlob(PENDING_CATCHUP_SINCE, encodePendingCatchupSince(updated), allowDuringDrain = allowDuringDrain)
        }
    }

    internal suspend fun clearPendingCatchupSince(groupId: String, allowDuringDrain: Boolean = false) {
        checkActive(allowDuringDrain)
        val normalizedGroupId = groupId.lowercase()
        pendingCatchupMutex.withLock {
            checkActive(allowDuringDrain)
            val current = loadPendingCatchupSince()
            if (normalizedGroupId !in current) return
            val remaining = LinkedHashMap(current).apply { remove(normalizedGroupId) }
            database.withMonotonicStateAdvance {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_CATCHUP_SINCE)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_CATCHUP_SINCE,
                            encodePendingCatchupSince(remaining),
                        ),
                    )
                }
            }
        }
    }

    internal suspend fun loadPendingRoomAdmissions(): List<PendingRoomAdmission> =
        loadBlob(PENDING_ROOM_ADMISSIONS)
            ?.let(::decodePendingRoomAdmissions)
            .orEmpty()

    internal suspend fun enqueuePendingRoomAdmission(
        entry: PendingRoomAdmission,
        allowDuringDrain: Boolean = false,
    ): Boolean {
        checkActive(allowDuringDrain)
        val normalized = entry.copy(routingId = entry.routingId.lowercase())
        return pendingRoomAdmissionsMutex.withLock {
            checkActive(allowDuringDrain)
            val current = loadPendingRoomAdmissions()
            val existing = current.firstOrNull { it.routingId == normalized.routingId }
            val combined = PendingRoomAdmission(
                routingId = normalized.routingId,
                founded = (existing?.founded == true) || normalized.founded,
            )
            val merged = (current.filterNot { it.routingId == normalized.routingId } + combined)
            if (merged.size > MAX_PENDING_ROOM_ADMISSIONS) return@withLock false
            val encoded = encodePendingRoomAdmissions(merged)
            saveBlob(PENDING_ROOM_ADMISSIONS, encoded, allowDuringDrain = allowDuringDrain)
            true
        }
    }

    internal suspend fun removePendingRoomAdmission(routingId: String, allowDuringDrain: Boolean = false) {
        checkActive(allowDuringDrain)
        val normalizedId = routingId.lowercase()
        pendingRoomAdmissionsMutex.withLock {
            checkActive(allowDuringDrain)
            val current = loadPendingRoomAdmissions()
            val remaining = current.filterNot { it.routingId == normalizedId }
            if (remaining.size == current.size) return
            database.withMonotonicStateAdvance {
                val blobDao = database.marmotDeviceGroupBlobDao()
                if (remaining.isEmpty()) {
                    blobDao.deleteIgnoringOwnerCase(owner, PENDING_ROOM_ADMISSIONS)
                } else {
                    blobDao.upsert(
                        MarmotDeviceGroupBlob(
                            owner,
                            PENDING_ROOM_ADMISSIONS,
                            encodePendingRoomAdmissions(remaining),
                        ),
                    )
                }
            }
        }
    }

    suspend fun clearPendingOutboxEvents() {
        checkActive()
        pendingOutboxMutex.withLock {
            pendingCriticalOutboxMutex.withLock {
                pendingCatchupMutex.withLock {
                    pendingRoomAdmissionsMutex.withLock {
                        checkActive()
                        database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                            val blobDao = database.marmotDeviceGroupBlobDao()
                            blobDao.deleteIgnoringOwnerCase(owner, PENDING_OUTBOX_EVENTS)
                            blobDao.deleteIgnoringOwnerCase(owner, PENDING_CRITICAL_OUTBOX_EVENTS)
                            blobDao.getByNameRange(
                                owner,
                                PENDING_CRITICAL_OUTBOX_SHARD_PREFIX,
                                PENDING_CRITICAL_OUTBOX_SHARD_PREFIX_END,
                            ).forEach { shard ->
                                blobDao.deleteIgnoringOwnerCase(owner, shard.name)
                            }
                            blobDao.deleteIgnoringOwnerCase(owner, PENDING_CATCHUP_SINCE)
                            blobDao.deleteIgnoringOwnerCase(owner, PENDING_ROOM_ADMISSIONS)
                        }
                    }
                }
            }
        }
    }

    /** Decode every recovery record before startup can replace it with fresh state. */
    suspend fun preflightRecovery(allowCanonicalizationWrite: Boolean = true) {
        val blobDao = database.marmotDeviceGroupBlobDao()
        val legacyKnownBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        val knownValidators: List<Pair<String, (ByteArray) -> Unit>> = listOf(
            KEY_PACKAGE_ROTATION to ::validateRotationSnapshot,
            PENDING_LINK_WELCOMES to { decodePendingLinkWelcomes(it) },
            PENDING_OUTBOX_EVENTS to { decodePendingOutboxEvents(it, MAX_PENDING_OUTBOX_EVENTS) },
            PENDING_CRITICAL_OUTBOX_EVENTS to { decodePendingOutboxEvents(it, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD) },
            PENDING_CATCHUP_SINCE to { decodePendingCatchupSince(it) },
            PENDING_ROOM_ADMISSIONS to { decodePendingRoomAdmissions(it) },
            TRUST to { DeviceGroupTrust.decode(it) },
            PRIVATE_KEY_PACKAGES to { PrivateKeyPackages.decode(it) },
            ACCOUNT_SYNC to { bytes ->
                require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Account sync state exceeds maximum size: ${bytes.size}" }
                AccountSyncState.decode(bytes)
            },
            WORK to { bytes ->
                require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Device-group work state exceeds maximum size: ${bytes.size}" }
                DeviceGroupWork.decode(bytes)
            },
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
        val nonCanonicalRetainedBlobs = mutableListOf<MarmotDeviceGroupBlob>()
        for (blob in retainedBlobs) {
            val suffix = blob.name.removePrefix(RETAINED_EPOCHS_PREFIX)
            require(suffix.isNotEmpty()) { "Missing group id in retained epochs blob name" }
            val normalizedGroupId = suffix.lowercase()
            check(seenRetainedBlobGroups.add(normalizedGroupId)) {
                "Duplicate case-variant retained epochs blobs for $normalizedGroupId"
            }
            decodeRetainedEpochs(blob.bytes)
            if (blob.ownerPublicKey != owner || suffix != normalizedGroupId) {
                nonCanonicalRetainedBlobs += blob
            }
        }

        val criticalShardBlobs = blobDao.getByNameRange(
            owner,
            PENDING_CRITICAL_OUTBOX_SHARD_PREFIX,
            PENDING_CRITICAL_OUTBOX_SHARD_PREFIX_END,
        )
        val seenCriticalShardIndexes = hashSetOf<Int>()
        for (blob in criticalShardBlobs) {
            val suffix = blob.name.removePrefix(PENDING_CRITICAL_OUTBOX_SHARD_PREFIX)
            val index = parseCriticalShardIndex(suffix)
                ?: throw IllegalArgumentException("Malformed critical outbox shard blob name: ${blob.name}")
            check(seenCriticalShardIndexes.add(index)) {
                "Duplicate critical outbox shard $index"
            }
            decodePendingOutboxEvents(blob.bytes, MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD)
            if (blob.ownerPublicKey != owner) {
                legacyKnownBlobs += blob
            }
        }

        val stateDao = database.marmotDeviceGroupStateDao()
        val seenStateGroups = hashSetOf<String>()
        val nonCanonicalStates = mutableListOf<MarmotDeviceGroupState>()
        for (row in stateDao.getByOwner(owner)) {
            val normalizedGroupId = row.nostrGroupId.lowercase()
            check(seenStateGroups.add(normalizedGroupId)) {
                "Duplicate case-variant device-group state rows for $normalizedGroupId"
            }
            row.state?.let { MlsGroupState.decodeTls(it) }
            row.senderRatchet?.let {
                requireNotNull(OwnSenderRatchet.decodeTlsOrNull(it)) {
                    "Invalid device-group sender ratchet for $normalizedGroupId"
                }
            }
            row.convergenceWindow?.let { validateConvergenceWindow(it) }
            if (row.ownerPublicKey != owner || row.nostrGroupId != normalizedGroupId) {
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

        if (
            allowCanonicalizationWrite && (
                legacyKnownBlobs.isNotEmpty() ||
                nonCanonicalRetainedBlobs.isNotEmpty() ||
                nonCanonicalStates.isNotEmpty() ||
                groupsNeedingLegacyCanonicalization.isNotEmpty()
            )
        ) {
            checkActive()
            database.withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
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
    }

    fun config(
        relays: List<String>,
        relayProvider: (suspend () -> List<String>)? = null,
        client: String = "",
        platform: String = "",
    ) = MarmotDeviceGroupConfig(
        trustStore = trust,
        privateKeyPackageStore = privateKeyPackages,
        relays = relays,
        accountSyncStore = accountSync,
        relayProvider = relayProvider,
        client = client,
        platform = platform,
        workStore = work,
    )

    companion object {
        private const val TRUST = "trust"
        private const val PRIVATE_KEY_PACKAGES = "private_key_packages"
        private const val ACCOUNT_SYNC = "account_sync"
        private const val WORK = "work"
        private const val KEY_PACKAGE_ROTATION = "key_package_rotation"
        private const val PENDING_LINK_WELCOMES = "pending_link_welcomes"
        private const val PENDING_OUTBOX_EVENTS = "pending_outbox_events"
        private const val PENDING_CRITICAL_OUTBOX_EVENTS = "pending_critical_outbox_events"
        private const val PENDING_CRITICAL_OUTBOX_SHARD_PREFIX = "pending_critical_outbox_events:"
        private const val PENDING_CRITICAL_OUTBOX_SHARD_PREFIX_END = "pending_critical_outbox_events;"
        private const val PENDING_CATCHUP_SINCE = "pending_catchup_since"
        private const val PENDING_ROOM_ADMISSIONS = "pending_room_admissions"
        private const val RETAINED_EPOCHS_PREFIX = "retained_epochs:"
        private const val RETAINED_EPOCHS_PREFIX_END = "retained_epochs;"
        private const val ROTATION_SNAPSHOT_VERSION = 5
        private const val PENDING_WELCOMES_VERSION = 1
        private const val PENDING_OUTBOX_VERSION_V1 = 1
        private const val PENDING_OUTBOX_VERSION = 2
        private const val PENDING_CATCHUP_SINCE_VERSION = 1
        private const val PENDING_ROOM_ADMISSIONS_VERSION = 1
        private const val RETAINED_EPOCHS_VERSION = 1
        private const val MAX_SNAPSHOT_ITEMS = 4096
        internal const val MAX_PENDING_OUTBOX_EVENTS = 128
        internal const val MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD = 256
        internal const val MAX_CRITICAL_OUTBOX_SHARDS = 16
        internal const val MAX_CRITICAL_OUTBOX_EVENTS = MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD
        internal const val MAX_PENDING_CATCHUP_GROUPS = 16
        internal const val MAX_PENDING_ROOM_ADMISSIONS = 512
        internal const val OUTBOX_HEADER_BYTES = 6
        private const val MAX_RETAINED_EPOCHS = 64
        internal const val MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024

        private fun criticalShardBlobName(index: Int): String =
            if (index == 0) {
                PENDING_CRITICAL_OUTBOX_EVENTS
            } else {
                "$PENDING_CRITICAL_OUTBOX_SHARD_PREFIX${index.toString().padStart(4, '0')}"
            }

        private fun parseCriticalShardIndex(suffix: String): Int? {
            if (suffix.length != 4 || suffix.any { it !in '0'..'9' }) return null
            val index = suffix.toIntOrNull() ?: return null
            return index.takeIf { it >= 1 }
        }

        private fun retainedEpochsBlobName(groupId: String): String = "$RETAINED_EPOCHS_PREFIX${groupId.lowercase()}"

        internal fun validateConvergenceWindow(bytes: ByteArray) {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Convergence window exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            try {
                val version = reader.readUint8()
                require(version == 1 || version == 2) { "Unsupported convergence window version: $version" }
                val stateCount = reader.readUint16()
                repeat(stateCount) {
                    MlsGroupState.decodeTls(reader.readOpaqueVarInt())
                }
                val commitCount = reader.readUint16()
                repeat(commitCount) {
                    reader.readUint64()
                    reader.readOpaqueVarInt()
                }
                if (version == 2) {
                    val loserCount = reader.readUint16()
                    repeat(loserCount) {
                        reader.readOpaqueVarInt()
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

        internal fun estimatedEncodedEntryBytes(entry: PendingDeviceGroupEvent): Int =
            2 + entry.eventId.encodeToByteArray().size +
                2 + entry.nostrGroupId.lowercase().encodeToByteArray().size +
                4 + entry.eventJson.encodeToByteArray().size +
                4 + entry.targetRelays.sumOf { 2 + it.encodeToByteArray().size }

        private fun encodePendingOutboxEvents(entries: List<PendingDeviceGroupEvent>, maxItems: Int): ByteArray {
            require(entries.size <= maxItems) {
                "Too many pending device-group outbox events: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_OUTBOX_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                writer.putOpaque2(entry.eventId.encodeToByteArray())
                writer.putOpaque2(entry.nostrGroupId.lowercase().encodeToByteArray())
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
                require(entry.targetRelays.size <= MAX_SNAPSHOT_ITEMS) {
                    "Too many outbox target relays: ${entry.targetRelays.size}"
                }
                writer.putUint32(entry.targetRelays.size.toLong())
                entry.targetRelays.forEach { relay -> writer.putOpaque2(relay.encodeToByteArray()) }
            }
            return writer.toByteArray().also {
                check(it.size <= MAX_SNAPSHOT_BYTES) { "Pending outbox snapshot exceeds maximum size: ${it.size}" }
            }
        }

        private fun decodePendingOutboxEvents(bytes: ByteArray, maxItems: Int): List<PendingDeviceGroupEvent> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Pending outbox snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            val version = reader.readUint16()
            require(version == PENDING_OUTBOX_VERSION || version == PENDING_OUTBOX_VERSION_V1) {
                "Unsupported pending outbox snapshot: $version"
            }
            val count = reader.readUint32().toInt()
            require(count in 0..maxItems) { "Invalid pending outbox count: $count" }
            val entries = List(count) {
                val eventId = reader.readOpaque2().decodeToString()
                val nostrGroupId = reader.readOpaque2().decodeToString().lowercase()
                val eventJson = reader.readOpaque4().decodeToString()
                val targetRelays = if (version >= PENDING_OUTBOX_VERSION) {
                    val relayCount = reader.readUint32().toInt()
                    require(relayCount in 0..MAX_SNAPSHOT_ITEMS) { "Invalid outbox target relay count: $relayCount" }
                    List(relayCount) { reader.readOpaque2().decodeToString() }
                } else {
                    emptyList()
                }
                val parsed = Event.fromJson(eventJson)
                require(parsed is GroupEvent && parsed.id == eventId) {
                    "Pending outbox event payload mismatch for $eventId"
                }
                PendingDeviceGroupEvent(
                    eventId = eventId,
                    nostrGroupId = nostrGroupId,
                    eventJson = eventJson,
                    targetRelays = targetRelays,
                )
            }
            require(!reader.hasRemaining) { "Trailing data in pending outbox snapshot" }
            return entries
        }

        private fun encodePendingRoomAdmissions(entries: List<PendingRoomAdmission>): ByteArray {
            require(entries.size <= MAX_PENDING_ROOM_ADMISSIONS) {
                "Too many pending room admissions: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_ROOM_ADMISSIONS_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                val normalized = entry.routingId.lowercase()
                require(normalized.isNotEmpty()) { "Pending room admission routingId cannot be empty" }
                writer.putOpaque2(normalized.encodeToByteArray())
                writer.putUint8(if (entry.founded) 1 else 0)
            }
            return writer.toByteArray().also {
                check(it.size <= MAX_SNAPSHOT_BYTES) { "Pending room admissions snapshot exceeds maximum size: ${it.size}" }
            }
        }

        private fun decodePendingRoomAdmissions(bytes: ByteArray): List<PendingRoomAdmission> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Pending room admissions snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_ROOM_ADMISSIONS_VERSION) { "Unsupported pending room admissions snapshot" }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_PENDING_ROOM_ADMISSIONS) { "Invalid pending room admissions count: $count" }
            val entries = List(count) {
                val routingId = reader.readOpaque2().decodeToString().lowercase()
                require(routingId.isNotEmpty()) { "Pending room admission routingId cannot be empty" }
                val foundedByte = reader.readUint8()
                require(foundedByte == 0 || foundedByte == 1) { "Invalid pending room admission founded flag: $foundedByte" }
                PendingRoomAdmission(routingId = routingId, founded = foundedByte == 1)
            }
            require(!reader.hasRemaining) { "Trailing data in pending room admissions snapshot" }
            return entries
        }

        private fun encodePendingCatchupSince(entries: Map<String, Long>): ByteArray {
            require(entries.size <= MAX_PENDING_CATCHUP_GROUPS) {
                "Too many pending catch-up groups: ${entries.size}"
            }
            val writer = TlsWriter()
            writer.putUint16(PENDING_CATCHUP_SINCE_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { (groupId, sinceEpochSecs) ->
                val normalized = groupId.lowercase()
                require(normalized.isNotEmpty()) { "Pending catch-up groupId cannot be empty" }
                require(sinceEpochSecs >= 0L) { "Negative catch-up since timestamp: $sinceEpochSecs" }
                writer.putOpaque2(normalized.encodeToByteArray())
                writer.putUint64(sinceEpochSecs)
            }
            return writer.toByteArray().also {
                check(it.size <= MAX_SNAPSHOT_BYTES) { "Pending catch-up snapshot exceeds maximum size: ${it.size}" }
            }
        }

        private fun decodePendingCatchupSince(bytes: ByteArray): Map<String, Long> {
            require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Pending catch-up snapshot exceeds maximum size: ${bytes.size}" }
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_CATCHUP_SINCE_VERSION) { "Unsupported pending catch-up snapshot" }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_PENDING_CATCHUP_GROUPS) { "Invalid pending catch-up count: $count" }
            val result = LinkedHashMap<String, Long>(count)
            repeat(count) {
                val groupId = reader.readOpaque2().decodeToString().lowercase()
                require(groupId.isNotEmpty()) { "Pending catch-up groupId cannot be empty" }
                val sinceEpochSecs = reader.readUint64()
                require(sinceEpochSecs >= 0L) { "Invalid catch-up timestamp: $sinceEpochSecs" }
                val existing = result[groupId]
                result[groupId] = if (existing == null) sinceEpochSecs else minOf(existing, sinceEpochSecs)
            }
            require(!reader.hasRemaining) { "Trailing data in pending catch-up snapshot" }
            return result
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
            require(!reader.hasRemaining) { "Trailing data in KeyPackage snapshot" }
        }
    }
}
