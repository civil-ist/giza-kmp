package mobi.giza.compose.managers

import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GizaDatabase

/** Routes ordinary rooms and one owner's hidden device groups through the engine's single manager. */
class RoutedMlsGroupStateStore(
    private val database: GizaDatabase,
    private val rooms: RoomMlsGroupStateStore,
    private val devices: MlsGroupStateStore,
    private val active: () -> Boolean,
    private val onMaterializeJoinedRoom: (suspend (routingId: String, stateBytes: ByteArray) -> Boolean)? = null,
) : EngineMlsGroupStateStore {
    internal class RejectedEvictionContext(
        val routingId: String,
        val expectedGeneration: Long,
    ) : AbstractCoroutineContextElement(Key) {
        @kotlin.concurrent.Volatile
        var foundPersistedRoom: Boolean = false

        companion object Key : CoroutineContext.Key<RejectedEvictionContext>
    }

    private val rejectedLock = PlatformLock()
    private var generationCounter = 0L
    private val rejectedGenerations = linkedMapOf<String, Long>()

    internal fun snapshotRejectedMaterializations(): Map<String, Long> = rejectedLock.withLock {
        if (rejectedGenerations.isEmpty()) emptyMap() else rejectedGenerations.toMap()
    }

    private fun recordRejectedMaterialization(routingId: String) {
        rejectedLock.withLock {
            rejectedGenerations[routingId.lowercase()] = ++generationCounter
        }
    }

    internal fun clearRejectedMaterialization(routingId: String, expectedGeneration: Long? = null) {
        val key = routingId.lowercase()
        rejectedLock.withLock {
            if (expectedGeneration == null) {
                ++generationCounter
                rejectedGenerations.remove(key)
            } else if (rejectedGenerations[key] == expectedGeneration) {
                rejectedGenerations.remove(key)
            }
        }
    }

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

    private suspend fun roomExists(id: String): Boolean =
        database.chatRoomDao().exists(database.marmotRoutingDao().chatRoomIdFor(id))

    private suspend fun deviceExists(id: String): Boolean {
        val target = id.lowercase()
        return devices.listGroups().any { it.lowercase() == target }
    }

    private suspend fun route(id: String): MlsGroupStateStore {
        checkActive()
        val room = roomExists(id)
        val device = deviceExists(id)
        check(!(room && device)) { "Group $id has both room and hidden device state" }
        return if (device) devices else rooms
    }

    private suspend fun writeRoute(id: String): MlsGroupStateStore {
        checkActive()
        val room = roomExists(id)
        val device = deviceExists(id)
        check(!(room && device)) { "Group $id has both room and hidden device state" }
        return if (device || !room) devices else rooms
    }

    suspend fun isStoredDeviceGroup(id: String): Boolean {
        checkActive()
        val room = roomExists(id)
        val device = deviceExists(id)
        check(!(room && device)) { "Group $id has both room and hidden device state" }
        return device
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray) {
        save(nostrGroupId, state, advanceRollbackEpoch = true)
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray, advanceRollbackEpoch: Boolean) {
        checkActive()
        val room = roomExists(nostrGroupId)
        val device = deviceExists(nostrGroupId)
        check(!(room && device)) { "Group $nostrGroupId has both room and hidden device state" }
        when {
            device -> {
                devices.save(nostrGroupId, state)
                clearRejectedMaterialization(nostrGroupId)
            }
            room -> {
                rooms.save(nostrGroupId, state, advanceRollbackEpoch)
                clearRejectedMaterialization(nostrGroupId)
            }
            SiblingRoomMaterializer.isDeviceGroupMlsState(state) -> {
                devices.save(nostrGroupId, state)
                clearRejectedMaterialization(nostrGroupId)
            }
            else -> {
                val materialized = try {
                    onMaterializeJoinedRoom?.invoke(nostrGroupId, state) == true && roomExists(nostrGroupId)
                } catch (e: CancellationException) {
                    recordRejectedMaterialization(nostrGroupId)
                    throw e
                } catch (t: Throwable) {
                    recordRejectedMaterialization(nostrGroupId)
                    throw t
                }
                if (!materialized) {
                    recordRejectedMaterialization(nostrGroupId)
                    error("Refusing to persist joined room $nostrGroupId without an ordinary ChatRoom row")
                }
                clearRejectedMaterialization(nostrGroupId)
            }
        }
    }

    override suspend fun load(nostrGroupId: String): ByteArray? = route(nostrGroupId).load(nostrGroupId)

    override suspend fun delete(nostrGroupId: String) {
        checkActive()
        val evictionCtx = coroutineContext[RejectedEvictionContext]
        if (evictionCtx != null && evictionCtx.routingId.equals(nostrGroupId, ignoreCase = true)) {
            if (roomExists(nostrGroupId)) {
                evictionCtx.foundPersistedRoom = true
            }
            clearRejectedMaterialization(nostrGroupId, expectedGeneration = evictionCtx.expectedGeneration)
            return
        }
        val room = roomExists(nostrGroupId)
        val device = deviceExists(nostrGroupId)
        check(!(room && device)) { "Group $nostrGroupId has both room and hidden device state" }
        clearRejectedMaterialization(nostrGroupId)
        when {
            device -> devices.delete(nostrGroupId)
            room -> rooms.delete(nostrGroupId)
        }
    }

    override suspend fun listGroups(): List<String> {
        checkActive()
        val roomGroups = rooms.listGroups()
        val deviceGroups = devices.listGroups()
        val roomSet = roomGroups.mapTo(hashSetOf()) { it.lowercase() }
        val duplicate = deviceGroups.any { it.lowercase() in roomSet }
        check(!duplicate) { "A group has both room and hidden device state" }
        return (roomGroups + deviceGroups).distinct()
    }

    override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) =
        writeRoute(nostrGroupId).saveRetainedEpochs(nostrGroupId, retainedSecrets)

    override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> = route(nostrGroupId).loadRetainedEpochs(nostrGroupId)

    override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean =
        writeRoute(nostrGroupId).saveSenderRatchet(nostrGroupId, state)

    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? = route(nostrGroupId).loadSenderRatchet(nostrGroupId)

    override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean =
        writeRoute(nostrGroupId).saveConvergenceWindow(nostrGroupId, window)

    override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? = route(nostrGroupId).loadConvergenceWindow(nostrGroupId)
}
