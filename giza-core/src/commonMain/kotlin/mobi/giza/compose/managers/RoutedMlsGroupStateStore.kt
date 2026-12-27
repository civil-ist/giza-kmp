package mobi.giza.compose.managers

import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatRoom

/** Routes ordinary rooms and one owner's hidden device groups through the engine's single manager. */
class RoutedMlsGroupStateStore(
    private val database: GizaDatabase,
    internal val ownerPublicKey: String,
    private val rooms: RoomMlsGroupStateStore,
    private val devices: MlsGroupStateStore,
    private val active: () -> Boolean,
    private val onMaterializeJoinedRoom: (suspend (routingId: String, stateBytes: ByteArray) -> Boolean)? = null,
    private val onMigrateMisfiledRoom: (suspend (routingId: String, stateBytes: ByteArray) -> Boolean)? = null,
) : EngineMlsGroupStateStore {
    @kotlin.concurrent.Volatile
    internal var beginOrdinaryRoomSave: ((routingId: String) -> Long)? = null
    @kotlin.concurrent.Volatile
    internal var finishOrdinaryRoomSave: ((routingId: String, savedOrdinaryRoom: Boolean, inOuterTx: Boolean, preSaveForgetGen: Long) -> Unit)? = null
    internal var onOrdinaryRoomStateDeleted: ((routingId: String) -> Unit)? = null

    internal class WelcomeMaterializationContext : AbstractCoroutineContextElement(Key) {
        private val lock = PlatformLock()
        private val snapshots = linkedMapOf<String, PreWelcomeRoomSnapshot>()

        @kotlin.concurrent.Volatile
        var enteredStorePersist: Boolean = false

        @kotlin.concurrent.Volatile
        var permanentlyRefused: Boolean = false

        internal data class PreWelcomeRoomSnapshot(
            val roomId: String,
            val priorRow: ChatRoom?,
        )

        fun recordBeforeSave(routingId: String, roomId: String, priorRow: ChatRoom?) {
            val key = routingId.lowercase()
            lock.withLock {
                if (key !in snapshots) {
                    snapshots[key] = PreWelcomeRoomSnapshot(roomId = roomId, priorRow = priorRow)
                }
            }
        }

        fun snapshotFor(routingId: String): PreWelcomeRoomSnapshot? = lock.withLock {
            snapshots[routingId.lowercase()]
        }

        companion object Key : CoroutineContext.Key<WelcomeMaterializationContext>
    }

    internal data class RejectedMaterialization(
        val generation: Long,
        val forceEvict: Boolean,
        val preWelcomeSnapshot: WelcomeMaterializationContext.PreWelcomeRoomSnapshot? = null,
    )

    internal class RejectedEvictionContext(
        val routingId: String,
        val expectedGeneration: Long,
        val allowReAdopt: Boolean,
    ) : AbstractCoroutineContextElement(Key) {
        @kotlin.concurrent.Volatile
        var foundPersistedRoom: Boolean = false
        @kotlin.concurrent.Volatile
        var staleEviction: Boolean = false

        companion object Key : CoroutineContext.Key<RejectedEvictionContext>
    }

    internal class InMemoryEvictionContext(
        val routingId: String,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<InMemoryEvictionContext>
    }

    internal class ScopedRestoreContext(
        val groupIds: Set<String>? = null,
    ) : AbstractCoroutineContextElement(Key) {
        private val lock = PlatformLock()
        private val loadedState = mutableSetOf<String>()
        private val loadedRatchet = mutableSetOf<String>()
        private val loadedRetainedCount = mutableMapOf<String, Int>()
        private val failures = mutableMapOf<String, Throwable>()

        fun recordStateLoaded(id: String) = lock.withLock {
            loadedState += id.lowercase()
        }

        fun recordRatchetLoaded(id: String) = lock.withLock {
            loadedRatchet += id.lowercase()
        }

        fun recordRetainedLoaded(id: String, count: Int) = lock.withLock {
            loadedRetainedCount[id.lowercase()] = count
        }

        fun recordFailure(id: String, error: Throwable) = lock.withLock {
            val key = id.lowercase()
            if (key !in failures) {
                failures[key] = error
            }
        }

        fun failureFor(id: String): Throwable? = lock.withLock {
            failures[id.lowercase()]
        }

        fun isComplete(id: String): Boolean = lock.withLock {
            val key = id.lowercase()
            key !in failures && key in loadedState && key in loadedRatchet && key in loadedRetainedCount
        }

        fun expectedRetainedCount(id: String): Int = lock.withLock {
            loadedRetainedCount[id.lowercase()] ?: 0
        }

        companion object Key : CoroutineContext.Key<ScopedRestoreContext>
    }

    private val stateMutationMutex = Mutex()
    private val rejectedLock = PlatformLock()
    private var generationCounter = 0L
    private val rejectedGenerations = linkedMapOf<String, RejectedMaterialization>()
    internal var beforeMaterializeForTest: ((String) -> Unit)? = null
    internal var beforeAuxiliaryWriteForTest: ((String) -> Unit)? = null
    internal var afterSidecarBeforeMlsSaveForTest: ((String) -> Unit)? = null
    internal var beforeEnterStorePersistForTest: ((String) -> Unit)? = null
    internal var beforeLoadSenderRatchetForTest: ((String) -> Unit)? = null
    internal var beforeLoadRetainedEpochsForTest: ((String) -> Unit)? = null

    internal suspend fun <T> withStateMutationLock(block: suspend () -> T): T =
        database.useWriterConnection {
            stateMutationMutex.withLock { block() }
        }

    internal fun currentRejectedMaterialization(routingId: String): RejectedMaterialization? = rejectedLock.withLock {
        rejectedGenerations[routingId.lowercase()]
    }

    internal fun snapshotRejectedMaterializations(): Map<String, RejectedMaterialization> = rejectedLock.withLock {
        if (rejectedGenerations.isEmpty()) emptyMap() else rejectedGenerations.toMap()
    }

    private fun recordRejectedMaterialization(
        routingId: String,
        forceEvict: Boolean = false,
        preWelcomeSnapshot: WelcomeMaterializationContext.PreWelcomeRoomSnapshot? = null,
    ) {
        val key = routingId.lowercase()
        rejectedLock.withLock {
            val existing = rejectedGenerations[key]
            rejectedGenerations[key] = RejectedMaterialization(
                generation = ++generationCounter,
                forceEvict = forceEvict || (existing?.forceEvict == true),
                preWelcomeSnapshot = preWelcomeSnapshot ?: existing?.preWelcomeSnapshot,
            )
        }
    }

    internal fun clearRejectedMaterialization(routingId: String, expectedGeneration: Long? = null) {
        val key = routingId.lowercase()
        rejectedLock.withLock {
            if (expectedGeneration == null) {
                ++generationCounter
                rejectedGenerations.remove(key)
            } else if (rejectedGenerations[key]?.generation == expectedGeneration) {
                rejectedGenerations.remove(key)
            }
        }
    }

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

    internal suspend fun activeOwnRoomExists(id: String): Boolean =
        database.chatRoomDao().isActiveRoomForOwner(database.marmotRoutingDao().chatRoomIdFor(id), ownerPublicKey)

    private suspend fun deviceExists(id: String): Boolean {
        val target = id.lowercase()
        return devices.listGroups().any { it.lowercase() == target }
    }

    internal suspend fun hasValidStoredDeviceGroupState(id: String): Boolean =
        deviceExists(id) && devices.load(id)?.let(SiblingRoomMaterializer::isDeviceGroupMlsState) == true

    private suspend fun readRoute(id: String): MlsGroupStateStore? {
        checkActive()
        val room = activeOwnRoomExists(id)
        val device = deviceExists(id)
        val validDevice = device && hasValidStoredDeviceGroupState(id)
        check(!(room && validDevice)) { "Group $id has both room and hidden device state" }
        return when {
            validDevice -> devices
            room -> rooms
            else -> null
        }
    }

    private suspend fun writeRoute(id: String): MlsGroupStateStore {
        checkActive()
        val room = activeOwnRoomExists(id)
        val device = deviceExists(id)
        check(!(room && device)) { "Group $id has both room and hidden device state" }
        return when {
            device -> devices
            room -> rooms
            else -> error("Refusing auxiliary write for unowned or unmaterialized group $id")
        }
    }

    suspend fun isStoredDeviceGroup(id: String): Boolean {
        checkActive()
        val room = activeOwnRoomExists(id)
        val device = deviceExists(id)
        check(!(room && device)) { "Group $id has both room and hidden device state" }
        return device
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray) {
        save(nostrGroupId, state, advanceRollbackEpoch = true)
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean) {
        var savedOrdinaryRoom = false
        var inOuterTx = false
        var preSaveForgetGen = 0L
        var saveTracked = false
        var commitCompleted = false
        try {
            beforeEnterStorePersistForTest?.invoke(nostrGroupId)
            withStateMutationLock {
                preSaveForgetGen = beginOrdinaryRoomSave?.invoke(nostrGroupId)?.also { saveTracked = true } ?: 0L
                savedOrdinaryRoom = saveUnlocked(nostrGroupId, state, advanceRollbackEpoch)
                if (savedOrdinaryRoom) {
                    inOuterTx = database.useWriterConnection { it.inTransaction() }
                }
            }
            commitCompleted = true
        } catch (t: Throwable) {
            if (!SiblingRoomMaterializer.isDeviceGroupMlsState(state)) {
                recordRejectedMaterialization(nostrGroupId, forceEvict = false)
            }
            throw t
        } finally {
            if (saveTracked) {
                finishOrdinaryRoomSave?.invoke(nostrGroupId, savedOrdinaryRoom && commitCompleted, inOuterTx, preSaveForgetGen)
            }
        }
    }

    internal suspend fun saveAtomicWith(
        nostrGroupId: String,
        state: ByteArray,
        advanceRollbackEpoch: Boolean,
        beforeSaveInTransaction: suspend () -> Boolean,
    ): Boolean {
        var savedOrdinaryRoom = false
        var inOuterTx = false
        var preSaveForgetGen = 0L
        var saveTracked = false
        var commitCompleted = false
        return try {
            val didSidecar = withStateMutationLock {
                preSaveForgetGen = beginOrdinaryRoomSave?.invoke(nostrGroupId)?.also { saveTracked = true } ?: 0L
                val sidecar = database.withMonotonicStateAdvance(
                    shouldAdvance = { didSidecar -> advanceRollbackEpoch || didSidecar },
                ) {
                    val didSidecar = beforeSaveInTransaction()
                    afterSidecarBeforeMlsSaveForTest?.invoke(nostrGroupId)
                    savedOrdinaryRoom = saveUnlocked(nostrGroupId, state, advanceRollbackEpoch)
                    didSidecar
                }
                if (savedOrdinaryRoom) {
                    inOuterTx = database.useWriterConnection { it.inTransaction() }
                }
                sidecar
            }
            commitCompleted = true
            didSidecar
        } finally {
            if (saveTracked) {
                finishOrdinaryRoomSave?.invoke(nostrGroupId, savedOrdinaryRoom && commitCompleted, inOuterTx, preSaveForgetGen)
            }
        }
    }

    private suspend fun saveUnlocked(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean): Boolean {
        checkActive()
        coroutineContext[WelcomeMaterializationContext]?.enteredStorePersist = true
        val activeRoom = activeOwnRoomExists(nostrGroupId)
        val device = deviceExists(nostrGroupId)
        val isDeviceState = SiblingRoomMaterializer.isDeviceGroupMlsState(state)
        if (device && !isDeviceState) {
            val migrated = try {
                beforeMaterializeForTest?.invoke(nostrGroupId)
                onMigrateMisfiledRoom?.invoke(nostrGroupId, state) == true &&
                    activeOwnRoomExists(nostrGroupId) &&
                    !deviceExists(nostrGroupId)
            } catch (e: CancellationException) {
                recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                throw e
            } catch (t: Throwable) {
                recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                throw t
            }
            if (!migrated) {
                coroutineContext[WelcomeMaterializationContext]?.permanentlyRefused = true
                recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                error("Refusing to leave ordinary room $nostrGroupId in hidden device storage")
            }
            clearRejectedMaterialization(nostrGroupId)
            return true
        }
        check(!(activeRoom && device)) { "Group $nostrGroupId has both room and hidden device state" }
        return when {
            device -> {
                (devices as? EngineMlsGroupStateStore)?.save(nostrGroupId, state, advanceRollbackEpoch)
                    ?: devices.save(nostrGroupId, state)
                clearRejectedMaterialization(nostrGroupId)
                false
            }
            activeRoom -> {
                rooms.save(nostrGroupId, state, advanceRollbackEpoch)
                clearRejectedMaterialization(nostrGroupId)
                true
            }
            isDeviceState -> {
                (devices as? EngineMlsGroupStateStore)?.save(nostrGroupId, state, advanceRollbackEpoch)
                    ?: devices.save(nostrGroupId, state)
                clearRejectedMaterialization(nostrGroupId)
                false
            }
            else -> {
                val materialized = try {
                    beforeMaterializeForTest?.invoke(nostrGroupId)
                    onMaterializeJoinedRoom?.invoke(nostrGroupId, state) == true && activeOwnRoomExists(nostrGroupId)
                } catch (e: CancellationException) {
                    recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                    throw e
                } catch (t: Throwable) {
                    recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                    throw t
                }
                if (!materialized) {
                    coroutineContext[WelcomeMaterializationContext]?.permanentlyRefused = true
                    recordRejectedMaterialization(nostrGroupId, forceEvict = true)
                    error("Refusing to persist joined room $nostrGroupId without an ordinary ChatRoom row")
                }
                clearRejectedMaterialization(nostrGroupId)
                true
            }
        }
    }

    override suspend fun load(nostrGroupId: String): ByteArray? {
        val scopedCtx = coroutineContext[ScopedRestoreContext]
        return try {
            val route = readRoute(nostrGroupId)
            val bytes = route?.load(nostrGroupId)
            if (scopedCtx != null && bytes != null && route !== rooms) {
                try {
                    MlsGroup.restore(MlsGroupState.decodeTls(bytes), MarmotGroupPolicy)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    throw UnreadableMlsGroupStateException(nostrGroupId, t)
                }
            }
            if (bytes != null) {
                scopedCtx?.recordStateLoaded(nostrGroupId)
            }
            bytes
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    override suspend fun delete(nostrGroupId: String) {
        checkActive()
        val inMemoryEvictionCtx = coroutineContext[InMemoryEvictionContext]
        if (inMemoryEvictionCtx != null && inMemoryEvictionCtx.routingId.equals(nostrGroupId, ignoreCase = true)) {
            return
        }
        val evictionCtx = coroutineContext[RejectedEvictionContext]
        if (evictionCtx != null && evictionCtx.routingId.equals(nostrGroupId, ignoreCase = true)) {
            val isStale = stateMutationMutex.withLock {
                val currentRejection = currentRejectedMaterialization(nostrGroupId)
                if (currentRejection == null || currentRejection.generation != evictionCtx.expectedGeneration) {
                    evictionCtx.staleEviction = true
                    true
                } else {
                    clearRejectedMaterialization(nostrGroupId, expectedGeneration = evictionCtx.expectedGeneration)
                    false
                }
            }
            if (!isStale && evictionCtx.allowReAdopt && activeOwnRoomExists(nostrGroupId)) {
                evictionCtx.foundPersistedRoom = true
            }
            return
        }
        var deletedOrdinaryRoom = false
        withStateMutationLock {
            checkActive()
            val room = activeOwnRoomExists(nostrGroupId)
            val device = deviceExists(nostrGroupId)
            check(!(room && device)) { "Group $nostrGroupId has both room and hidden device state" }
            clearRejectedMaterialization(nostrGroupId)
            when {
                device -> devices.delete(nostrGroupId)
                room -> {
                    rooms.delete(nostrGroupId)
                    deletedOrdinaryRoom = true
                }
            }
        }
        if (deletedOrdinaryRoom) {
            onOrdinaryRoomStateDeleted?.invoke(nostrGroupId)
        }
    }

    override suspend fun listGroups(): List<String> {
        checkActive()
        coroutineContext[ScopedRestoreContext]?.groupIds?.let { return it.toList() }
        val roomGroups = database.chatRoomDao()
            .getChatRoomIdsWithMlsStateForOwner(ownerPublicKey)
            .map { chatRoomId -> database.marmotRoutingDao().activeRoutingIdFor(chatRoomId) }
        val deviceGroups = devices.listGroups().filter { hasValidStoredDeviceGroupState(it) }
        val roomSet = roomGroups.mapTo(hashSetOf()) { it.lowercase() }
        val duplicate = deviceGroups.any { it.lowercase() in roomSet }
        check(!duplicate) { "A group has both room and hidden device state" }
        return (roomGroups + deviceGroups).distinct()
    }

    private suspend fun <T> runAuxiliaryWrite(
        nostrGroupId: String,
        block: suspend (MlsGroupStateStore) -> T,
    ): T = withStateMutationLock {
        try {
            coroutineContext[WelcomeMaterializationContext]?.enteredStorePersist = true
            beforeAuxiliaryWriteForTest?.invoke(nostrGroupId)
            block(writeRoute(nostrGroupId))
        } catch (t: Throwable) {
            coroutineContext[WelcomeMaterializationContext]?.let { welcomeCtx ->
                recordRejectedMaterialization(
                    routingId = nostrGroupId,
                    forceEvict = true,
                    preWelcomeSnapshot = welcomeCtx.snapshotFor(nostrGroupId),
                )
            }
            throw t
        }
    }

    override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) =
        runAuxiliaryWrite(nostrGroupId) { it.saveRetainedEpochs(nostrGroupId, retainedSecrets) }

    override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> {
        val scopedCtx = coroutineContext[ScopedRestoreContext]
        return try {
            beforeLoadRetainedEpochsForTest?.invoke(nostrGroupId)
            val rows = readRoute(nostrGroupId)?.loadRetainedEpochs(nostrGroupId).orEmpty()
            scopedCtx?.recordRetainedLoaded(nostrGroupId, rows.size)
            rows
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean =
        runAuxiliaryWrite(nostrGroupId) { it.saveSenderRatchet(nostrGroupId, state) }

    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? {
        val scopedCtx = coroutineContext[ScopedRestoreContext]
        return try {
            beforeLoadSenderRatchetForTest?.invoke(nostrGroupId)
            val bytes = readRoute(nostrGroupId)?.loadSenderRatchet(nostrGroupId)
            if (bytes != null) {
                if (com.vitorpamplona.mls.group.OwnSenderRatchet.decodeTlsOrNull(bytes) == null) {
                    throw MalformedSenderRatchetException(nostrGroupId)
                }
            }
            scopedCtx?.recordRatchetLoaded(nostrGroupId)
            bytes
        } catch (t: Throwable) {
            scopedCtx?.recordFailure(nostrGroupId, t)
            throw t
        }
    }

    override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean =
        runAuxiliaryWrite(nostrGroupId) { it.saveConvergenceWindow(nostrGroupId, window) }

    override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? =
        readRoute(nostrGroupId)?.loadConvergenceWindow(nostrGroupId)
}
