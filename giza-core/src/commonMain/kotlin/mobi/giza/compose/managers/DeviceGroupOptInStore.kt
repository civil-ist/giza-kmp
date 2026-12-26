package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.utils.AtomicFileWrite
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.PlatformLock
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

/**
 * Persists per-profile explicit dogfooding opt-ins for device groups in a local JSON file
 * outside Room so no database schema migration is required. Off by default for every profile.
 */
class DeviceGroupOptInStore(
    private val dir: Path,
) {
    constructor(phoenixGlobal: PhoenixGlobal) : this(SeedManager.getDatadir(phoenixGlobal.ctx))

    @Serializable
    private data class StoredOptIns(
        val version: Int = 1,
        val optedInPublicKeys: Set<String> = emptySet(),
    )

    private val logger = Logger.withTag("DeviceGroupOptInStore")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = PlatformLock()
    private var loaded = false
    private val _optedInPublicKeys = MutableStateFlow<Set<String>>(emptySet())
    val optedInPublicKeys: StateFlow<Set<String>> = _optedInPublicKeys.asStateFlow()

    fun loadOptedInPublicKeys(): Set<String> = lock.withLock {
        loadLocked()
    }

    fun isOptedIn(publicKey: String): Boolean = lock.withLock {
        publicKey.lowercase() in loadLocked()
    }

    fun setOptedIn(publicKey: String, enabled: Boolean): Set<String> = lock.withLock {
        val normalized = publicKey.lowercase()
        val current = loadLocked()
        val next = if (enabled) current + normalized else current - normalized
        if (next != current) {
            writeLocked(next)
            _optedInPublicKeys.value = next
        }
        next
    }

    fun clearOptIn(publicKey: String): Set<String> = setOptedIn(publicKey, enabled = false)

    private fun loadLocked(): Set<String> {
        if (loaded) return _optedInPublicKeys.value
        val file = dir.resolve(FILE_NAME)
        val keys = if (!FileSystem.SYSTEM.exists(file)) {
            emptySet()
        } else {
            runCatching {
                val raw = FileSystem.SYSTEM.source(file).buffer().use { it.readUtf8() }
                val parsed = json.decodeFromString<StoredOptIns>(raw)
                parsed.optedInPublicKeys.map { it.lowercase() }.toSet()
            }.getOrElse { error ->
                logger.w("Could not read device-group opt-in config; defaulting to off: ${error.message}")
                emptySet()
            }
        }
        _optedInPublicKeys.value = keys
        loaded = true
        return keys
    }

    private fun writeLocked(keys: Set<String>) {
        if (!FileSystem.SYSTEM.exists(dir)) {
            FileSystem.SYSTEM.createDirectories(dir)
        }
        val payload = json.encodeToString(StoredOptIns(optedInPublicKeys = keys.sorted().toSet())).encodeToByteArray()
        AtomicFileWrite.writeVerified(
            dir = dir,
            fileName = FILE_NAME,
            temporaryFileName = TEMP_FILE_NAME,
            bytes = payload,
            check = { readBack -> readBack.contentEquals(payload) },
            onMismatch = { IllegalStateException("Failed to verify device-group opt-in configuration write.") },
        )
    }

    companion object {
        private const val FILE_NAME = "device-group-opt-in.json"
        private const val TEMP_FILE_NAME = "temporary_device_group_opt_in.json"
    }
}
