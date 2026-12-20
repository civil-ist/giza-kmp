package mobi.giza.compose.managers

import com.vitorpamplona.marmot.groups.MlsGroupStateStore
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
    private val rejectedLock = PlatformLock()
    private val rejectedMaterializations = linkedSetOf<String>()

    internal fun drainRejectedMaterializations(): Set<String> = rejectedLock.withLock {
        if (rejectedMaterializations.isEmpty()) emptySet() else rejectedMaterializations.toSet().also { rejectedMaterializations.clear() }
    }

    internal fun requeueRejectedMaterialization(routingId: String) {
        rejectedLock.withLock { rejectedMaterializations += routingId.lowercase() }
    }

    private fun clearRejectedMaterialization(routingId: String) {
        rejectedLock.withLock { rejectedMaterializations.remove(routingId.lowercase()) }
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
                    requeueRejectedMaterialization(nostrGroupId)
                    throw e
                } catch (t: Throwable) {
                    requeueRejectedMaterialization(nostrGroupId)
                    throw t
                }
                if (!materialized) {
                    requeueRejectedMaterialization(nostrGroupId)
                    error("Refusing to persist joined room $nostrGroupId without an ordinary ChatRoom row")
                }
                clearRejectedMaterialization(nostrGroupId)
            }
        }
    }

    override suspend fun load(nostrGroupId: String): ByteArray? = route(nostrGroupId).load(nostrGroupId)

    override suspend fun delete(nostrGroupId: String) {
        checkActive()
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
