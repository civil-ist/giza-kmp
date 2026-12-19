package mobi.giza.compose.managers

import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrustStore
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupConfig
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageStore
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageBundleStore
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.messages.MlsKeyPackage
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

/** Encrypted, room-independent stores for one account's hidden device group. */
class DeviceGroupStores(
    private val database: GizaDatabase,
    ownerPublicKey: String,
    private val active: () -> Boolean = { true },
) {
    private val owner = ownerPublicKey.lowercase()
    private val pendingWelcomeMutex = Mutex()

    private fun checkActive() = check(active()) { "The profile's Marmot engine has been retired" }

    private suspend fun loadBlob(name: String): ByteArray? = database.marmotDeviceGroupBlobDao().get(owner, name)?.bytes

    private suspend fun saveBlob(name: String, bytes: ByteArray) {
        checkActive()
        database.withMonotonicStateAdvance {
            database.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, name, bytes))
        }
    }

    val mls = object : MlsGroupStateStore {
        override suspend fun save(nostrGroupId: String, state: ByteArray) {
            checkActive()
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, nostrGroupId))
                dao.updateState(owner, nostrGroupId, state)
            }
        }

        override suspend fun load(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId)?.state

        override suspend fun delete(nostrGroupId: String) {
            checkActive()
            database.withMonotonicStateAdvance {
                database.marmotDeviceGroupRetainedEpochDao().delete(owner, nostrGroupId)
                database.marmotDeviceGroupStateDao().delete(owner, nostrGroupId)
            }
            database.scrubFreedPages()
        }

        override suspend fun listGroups(): List<String> = database.marmotDeviceGroupStateDao().listGroups(owner)

        override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
            checkActive()
            val rows = retainedSecrets.map { bytes ->
                val epoch = RetainedEpochSecrets.decodeTls(TlsReader(bytes)).epoch
                MarmotDeviceGroupRetainedEpoch(owner, nostrGroupId, epoch, bytes)
            }
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupRetainedEpochDao()
                dao.delete(owner, nostrGroupId)
                rows.forEach { dao.upsert(it) }
            }
            database.scrubFreedPages()
        }

        override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> =
            database.marmotDeviceGroupRetainedEpochDao().get(owner, nostrGroupId).map { it.record }

        override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean {
            checkActive()
            if (OwnSenderRatchet.decodeTlsOrNull(state) == null) return false
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, nostrGroupId))
                dao.updateSenderRatchet(owner, nostrGroupId, state)
            }
            return true
        }

        override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId)?.senderRatchet

        override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean {
            checkActive()
            database.withMonotonicStateAdvance {
                val dao = database.marmotDeviceGroupStateDao()
                dao.insertIfAbsent(MarmotDeviceGroupState(owner, nostrGroupId))
                dao.updateConvergenceWindow(owner, nostrGroupId, window)
            }
            return true
        }

        override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? =
            database.marmotDeviceGroupStateDao().get(owner, nostrGroupId)?.convergenceWindow
    }

    val trust = object : DeviceGroupTrustStore {
        override suspend fun load(): DeviceGroupTrust? = loadBlob(TRUST)?.let { DeviceGroupTrust.decode(it) }

        override suspend fun save(trust: DeviceGroupTrust) = saveBlob(TRUST, trust.encode())
    }

    val privateKeyPackages = object : PrivateKeyPackageStore {
        override suspend fun load(): PrivateKeyPackages? = loadBlob(PRIVATE_KEY_PACKAGES)?.let { PrivateKeyPackages.decode(it) }

        override suspend fun save(keyPackages: PrivateKeyPackages) = saveBlob(PRIVATE_KEY_PACKAGES, keyPackages.encode())
    }

    val keyPackageRotation = object : KeyPackageBundleStore {
        override suspend fun save(snapshot: ByteArray) = saveBlob(KEY_PACKAGE_ROTATION, snapshot)

        override suspend fun load(): ByteArray? = loadBlob(KEY_PACKAGE_ROTATION)

        override suspend fun delete() {
            checkActive()
            database.withMonotonicStateAdvance {
                database.marmotDeviceGroupBlobDao().delete(owner, KEY_PACKAGE_ROTATION)
            }
            database.scrubFreedPages()
        }
    }

    suspend fun loadPendingLinkWelcomes(): List<PendingLinkWelcome> =
        loadBlob(PENDING_LINK_WELCOMES)?.let(::decodePendingLinkWelcomes).orEmpty()

    suspend fun savePendingLinkWelcome(welcome: PendingLinkWelcome) {
        checkActive()
        pendingWelcomeMutex.withLock {
            checkActive()
            val updated = loadPendingLinkWelcomes().filterNot { it.eventId == welcome.eventId } + welcome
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
            if (remaining.isEmpty()) {
                database.withMonotonicStateAdvance {
                    database.marmotDeviceGroupBlobDao().delete(owner, PENDING_LINK_WELCOMES)
                }
            } else {
                saveBlob(PENDING_LINK_WELCOMES, encodePendingLinkWelcomes(remaining))
            }
            database.scrubFreedPages()
        }
    }

    /** Decode every recovery record before startup can replace it with fresh state. */
    suspend fun preflightRecovery() {
        loadBlob(KEY_PACKAGE_ROTATION)?.let(::validateRotationSnapshot)
        loadBlob(PENDING_LINK_WELCOMES)?.let(::decodePendingLinkWelcomes)
        trust.load()
        privateKeyPackages.load()
    }

    fun config(relays: List<String>, relayProvider: (suspend () -> List<String>)? = null) = MarmotDeviceGroupConfig(
        trustStore = trust,
        privateKeyPackageStore = privateKeyPackages,
        relays = relays,
        relayProvider = relayProvider,
    )

    companion object {
        private const val TRUST = "trust"
        private const val PRIVATE_KEY_PACKAGES = "private_key_packages"
        private const val KEY_PACKAGE_ROTATION = "key_package_rotation"
        private const val PENDING_LINK_WELCOMES = "pending_link_welcomes"
        private const val ROTATION_SNAPSHOT_VERSION = 5
        private const val PENDING_WELCOMES_VERSION = 1
        private const val MAX_SNAPSHOT_ITEMS = 4096

        private fun encodePendingLinkWelcomes(entries: List<PendingLinkWelcome>): ByteArray {
            require(entries.size <= MAX_SNAPSHOT_ITEMS) { "Too many pending link Welcomes: ${entries.size}" }
            val writer = TlsWriter()
            writer.putUint16(PENDING_WELCOMES_VERSION)
            writer.putUint32(entries.size.toLong())
            entries.forEach { entry ->
                writer.putOpaque2(entry.eventId.encodeToByteArray())
                writer.putOpaque2(entry.nostrGroupId.encodeToByteArray())
                writer.putUint64(entry.minEpoch)
                require(entry.relays.size <= MAX_SNAPSHOT_ITEMS) { "Too many Welcome relays: ${entry.relays.size}" }
                writer.putUint32(entry.relays.size.toLong())
                entry.relays.forEach { relay -> writer.putOpaque2(relay.encodeToByteArray()) }
                writer.putUint64(entry.expiresAt)
                writer.putOpaque4(entry.eventJson.encodeToByteArray())
            }
            return writer.toByteArray()
        }

        private fun decodePendingLinkWelcomes(bytes: ByteArray): List<PendingLinkWelcome> {
            val reader = TlsReader(bytes)
            require(reader.readUint16() == PENDING_WELCOMES_VERSION) { "Unsupported pending Welcome snapshot" }
            val count = reader.readUint32().toInt()
            require(count in 0..MAX_SNAPSHOT_ITEMS) { "Invalid pending Welcome count: $count" }
            val entries = List(count) {
                val eventId = reader.readOpaque2().decodeToString()
                val nostrGroupId = reader.readOpaque2().decodeToString()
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

        private fun validateRotationSnapshot(bytes: ByteArray) {
            val reader = TlsReader(bytes)
            require(reader.readUint16() == ROTATION_SNAPSHOT_VERSION) { "Unsupported KeyPackage snapshot" }
            fun count(): Int = reader.readUint32().toInt().also { require(it in 0..MAX_SNAPSHOT_ITEMS) }

            repeat(count()) {
                reader.readOpaque2()
                MlsKeyPackage.decodeTls(TlsReader(reader.readOpaque4()))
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
                MlsKeyPackage.decodeTls(TlsReader(reader.readOpaque4()))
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
