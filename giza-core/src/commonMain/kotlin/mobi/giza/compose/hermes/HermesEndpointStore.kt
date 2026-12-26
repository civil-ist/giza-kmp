package mobi.giza.compose.hermes

import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.utils.AtomicFileWrite
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

/**
 * Persists only the non-secret Hermes provisioning server base URL (defaulting to
 * `https://agents.civil.ist`, overridable for self-hosted or NostrVPN endpoints).
 * Provider API keys are never persisted by this store.
 */
class HermesEndpointStore(
    private val dir: Path,
) {
    constructor(phoenixGlobal: PhoenixGlobal) : this(SeedManager.getDatadir(phoenixGlobal.ctx))

    @Serializable
    private data class StoredConfig(
        val version: Int = 1,
        val endpointUrl: String = HermesValidation.DEFAULT_ENDPOINT_URL,
    )

    private val logger = Logger.withTag("HermesEndpointStore")
    private val json = Json { ignoreUnknownKeys = true }

    fun loadEndpointUrl(allowLoopbackHttp: Boolean = false): String {
        val file = dir.resolve(FILE_NAME)
        if (!FileSystem.SYSTEM.exists(file)) return HermesValidation.DEFAULT_ENDPOINT_URL
        return runCatching {
            val raw = FileSystem.SYSTEM.source(file).buffer().use { it.readUtf8() }
            val parsed = json.decodeFromString<StoredConfig>(raw)
            HermesValidation.normalizeEndpointUrl(parsed.endpointUrl, allowLoopbackHttp = allowLoopbackHttp)
                ?: HermesValidation.DEFAULT_ENDPOINT_URL
        }.getOrElse { error ->
            logger.w("Could not read Hermes endpoint config; using default: ${error.message}")
            HermesValidation.DEFAULT_ENDPOINT_URL
        }
    }

    fun saveEndpointUrl(url: String, allowLoopbackHttp: Boolean = false): String {
        val normalized = HermesValidation.normalizeEndpointUrl(url, allowLoopbackHttp = allowLoopbackHttp)
            ?: throw IllegalArgumentException("Provisioning endpoint must be a valid HTTPS origin.")
        if (!FileSystem.SYSTEM.exists(dir)) {
            FileSystem.SYSTEM.createDirectories(dir)
        }
        val payload = json.encodeToString(StoredConfig(endpointUrl = normalized)).encodeToByteArray()
        AtomicFileWrite.writeVerified(
            dir = dir,
            fileName = FILE_NAME,
            temporaryFileName = TEMP_FILE_NAME,
            bytes = payload,
            check = { readBack -> readBack.contentEquals(payload) },
            onMismatch = { IllegalStateException("Failed to verify Hermes endpoint configuration write.") },
        )
        return normalized
    }

    companion object {
        private const val FILE_NAME = "hermes-endpoint.json"
        private const val TEMP_FILE_NAME = "temporary_hermes_endpoint.json"
    }
}
