package mobi.giza.bridge

import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class StoredKeyPackageBundle(
    val eventId: String,
    val dTag: String,
    val keyPackageTlsHex: String,
    val initPrivateKeyHex: String,
    val encryptionPrivateKeyHex: String,
    val signaturePrivateKeyHex: String,
    val createdAt: Long,
    val consumed: Boolean = false,
    val signedEventJson: String? = null,
)

@Serializable
data class StoredRoomMapping(
    val routingId: String,
    val roomId: String,
    val isDm: Boolean,
    val relays: List<String> = emptyList(),
)

@Serializable
data class StoredOutboundPublish(
    val eventId: String,
    val eventJson: String,
    val relays: List<String>,
)

@Serializable
private data class PersistedBridgeIndex(
    val version: Int = 1,
    val groups: Map<String, String> = emptyMap(),
    val retainedEpochs: Map<String, List<String>> = emptyMap(),
    val senderRatchets: Map<String, String> = emptyMap(),
    val bundles: List<StoredKeyPackageBundle> = emptyList(),
    val rooms: Map<String, StoredRoomMapping> = emptyMap(),
    val processedEventIds: List<String> = emptyList(),
    val pendingPublishes: List<StoredOutboundPublish> = emptyList(),
)

/**
 * Atomic file-backed [MlsGroupStateStore] and metadata store for one Giza agent profile.
 * Keeps mode 0700 directory / mode 0600 files so MLS state and KeyPackage secrets stay private.
 */
class BridgeMlsStateStore(
    private val stateDir: Path,
) : MlsGroupStateStore {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val indexFile: Path = stateDir.resolve("bridge-state.json")
    private var state: PersistedBridgeIndex = loadIndex()

    private fun loadIndex(): PersistedBridgeIndex {
        if (!Files.exists(indexFile)) return PersistedBridgeIndex()
        if (!Files.isRegularFile(indexFile)) {
            throw IllegalStateException("MLS state path is not a regular file: $indexFile")
        }
        return json.decodeFromString(Files.readString(indexFile))
    }

    private fun persist() {
        Files.createDirectories(stateDir)
        runCatching {
            Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------"))
        }
        val tmp = Files.createTempFile(stateDir, ".bridge-state.", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(state))
            runCatching {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            }
            Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (err: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw err
        }
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray) {
        this.state = this.state.copy(groups = this.state.groups + (nostrGroupId to state.toHexKey()))
        persist()
    }

    override suspend fun load(nostrGroupId: String): ByteArray? =
        state.groups[nostrGroupId]?.hexToByteArray()

    override suspend fun delete(nostrGroupId: String) {
        state = state.copy(
            groups = state.groups - nostrGroupId,
            retainedEpochs = state.retainedEpochs - nostrGroupId,
            senderRatchets = state.senderRatchets - nostrGroupId,
            rooms = state.rooms - nostrGroupId,
        )
        persist()
    }

    override suspend fun listGroups(): List<String> = state.groups.keys.toList()

    override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
        state = state.copy(
            retainedEpochs = state.retainedEpochs + (nostrGroupId to retainedSecrets.map { it.toHexKey() })
        )
        persist()
    }

    override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> =
        state.retainedEpochs[nostrGroupId].orEmpty().map { it.hexToByteArray() }

    override suspend fun saveSenderRatchet(nostrGroupId: String, ratchet: ByteArray): Boolean {
        if (nostrGroupId !in state.groups) return false
        state = state.copy(senderRatchets = state.senderRatchets + (nostrGroupId to ratchet.toHexKey()))
        persist()
        return true
    }

    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
        state.senderRatchets[nostrGroupId]?.hexToByteArray()

    fun saveBundle(bundle: StoredKeyPackageBundle) {
        val updated = state.bundles.filterNot { it.eventId == bundle.eventId } + bundle
        state = state.copy(bundles = updated.takeLast(16))
        persist()
    }

    fun markBundleConsumed(eventId: String) {
        state = state.copy(
            bundles = state.bundles.map { if (it.eventId == eventId) it.copy(consumed = true) else it }
        )
        persist()
    }

    fun allBundles(): List<StoredKeyPackageBundle> = state.bundles

    fun unconsumedBundles(): List<StoredKeyPackageBundle> =
        state.bundles.filterNot { it.consumed }

    fun activeBundle(): StoredKeyPackageBundle? =
        state.bundles.lastOrNull { !it.consumed }

    fun saveRoomMapping(mapping: StoredRoomMapping) {
        state = state.copy(rooms = state.rooms + (mapping.routingId to mapping))
        persist()
    }

    fun roomByRoutingId(routingId: HexKey): StoredRoomMapping? = state.rooms[routingId]

    fun roomByRoomId(roomId: HexKey): StoredRoomMapping? =
        state.rooms.values.firstOrNull { it.roomId.equals(roomId, ignoreCase = true) }

    fun allRooms(): List<StoredRoomMapping> = state.rooms.values.toList()

    fun hasProcessedEvent(eventId: HexKey): Boolean = eventId in state.processedEventIds

    fun markEventProcessed(eventId: HexKey) {
        if (eventId in state.processedEventIds) return
        val next = (state.processedEventIds + eventId).takeLast(MAX_PROCESSED_EVENTS)
        state = state.copy(processedEventIds = next)
        persist()
    }

    fun enqueuePendingPublish(item: StoredOutboundPublish) {
        val updated = (state.pendingPublishes.filterNot { it.eventId == item.eventId } + item)
            .takeLast(MAX_PENDING_PUBLISHES)
        state = state.copy(pendingPublishes = updated)
        persist()
    }

    fun removePendingPublish(eventId: String) {
        if (state.pendingPublishes.none { it.eventId == eventId }) return
        state = state.copy(pendingPublishes = state.pendingPublishes.filterNot { it.eventId == eventId })
        persist()
    }

    fun pendingPublishes(): List<StoredOutboundPublish> = state.pendingPublishes

    companion object {
        private const val MAX_PROCESSED_EVENTS = 4096
        private const val MAX_PENDING_PUBLISHES = 512
    }
}
