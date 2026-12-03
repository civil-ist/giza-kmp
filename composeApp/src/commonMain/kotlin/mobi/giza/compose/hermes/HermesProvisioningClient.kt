package mobi.giza.compose.hermes

import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mobi.giza.compose.network.platformHttpClientEngineFactory

data class HermesHttpResponse(
    val statusCode: Int,
    val bodyBytes: ByteArray,
)

/** Low-level HTTP transport seam, allowing deterministic tests without live sockets. */
fun interface HermesHttpTransport {
    suspend fun post(
        url: String,
        authorizationHeader: String,
        bodyBytes: ByteArray,
        timeoutMs: Long,
    ): HermesHttpResponse
}

class HermesProvisioningException(
    message: String,
    val statusCode: Int? = null,
    val retryable: Boolean = false,
) : Exception(message)

interface HermesProvisioningTransport {
    suspend fun providers(signer: NostrSigner): HermesProvidersCatalog
    suspend fun models(signer: NostrSigner, modelPreset: String): HermesModelCatalog
    suspend fun list(signer: NostrSigner): List<HermesProfile>
    suspend fun create(signer: NostrSigner, spec: HermesCreateSpec, apiKey: String? = null): HermesProfile
    suspend fun start(signer: NostrSigner, name: String): HermesStartResult
    suspend fun status(signer: NostrSigner, name: String): HermesStatusResult
    suspend fun rotateCredential(signer: NostrSigner, name: String, apiKey: String): HermesRotateResult
}

/**
 * Cross-platform Ktor + NIP-98 provisioning client for `hermes-profiles-http` (`agents.civil.ist`).
 *
 * Enforces the same 64 KiB payload/response ceiling, sequential action timeout budgets,
 * and API-key redaction guarantees as the Buzz Desktop plugin.
 */
class HermesProvisioningClient(
    private val endpointUrlProvider: () -> String,
    private val httpTransport: HermesHttpTransport = KtorHermesHttpTransport(),
    private val allowLoopbackHttp: Boolean = false,
) : HermesProvisioningTransport {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun providers(signer: NostrSigner): HermesProvidersCatalog {
        val result = rpc(
            signer = signer,
            action = "providers",
            payload = buildJsonObject { put("action", "providers") },
            timeoutMs = READ_TIMEOUT_MS,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun models(signer: NostrSigner, modelPreset: String): HermesModelCatalog {
        val result = rpc(
            signer = signer,
            action = "models",
            payload = buildJsonObject {
                put("action", "models")
                put("model_preset", modelPreset)
            },
            timeoutMs = READ_TIMEOUT_MS,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun list(signer: NostrSigner): List<HermesProfile> {
        val result = rpc(
            signer = signer,
            action = "list",
            payload = buildJsonObject { put("action", "list") },
            timeoutMs = READ_TIMEOUT_MS,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun create(
        signer: NostrSigner,
        spec: HermesCreateSpec,
        apiKey: String?,
    ): HermesProfile {
        if (!apiKey.isNullOrEmpty()) {
            HermesValidation.validateApiKey(apiKey)?.let { throw HermesProvisioningException(it) }
        }
        val payload = buildJsonObject {
            put("action", "create")
            put("platform", "giza")
            put("name", spec.name)
            put("relay_url", spec.relays.first())
            put("relays", buildJsonArray { spec.relays.forEach { add(JsonPrimitive(it)) } })
            put("allowed_users", buildJsonArray { spec.allowedUsers.forEach { add(JsonPrimitive(it)) } })
            put("allowed_groups", buildJsonArray { spec.allowedGroups.forEach { add(JsonPrimitive(it)) } })
            put("require_mention", spec.requireMention)
            put("model_preset", spec.modelPreset)
            put("model_id", spec.modelId)
            if (!apiKey.isNullOrEmpty()) {
                put("api_key", apiKey)
            }
        }
        val result = rpc(
            signer = signer,
            action = "create",
            payload = payload,
            timeoutMs = CREATE_TIMEOUT_MS,
            redactSecret = apiKey,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun start(signer: NostrSigner, name: String): HermesStartResult {
        val result = rpc(
            signer = signer,
            action = "start",
            payload = buildJsonObject {
                put("action", "start")
                put("name", name)
            },
            timeoutMs = START_TIMEOUT_MS,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun status(signer: NostrSigner, name: String): HermesStatusResult {
        val result = rpc(
            signer = signer,
            action = "status",
            payload = buildJsonObject {
                put("action", "status")
                put("name", name)
            },
            timeoutMs = READ_TIMEOUT_MS,
        )
        return json.decodeFromJsonElement(result)
    }

    override suspend fun rotateCredential(
        signer: NostrSigner,
        name: String,
        apiKey: String,
    ): HermesRotateResult {
        if (apiKey.isBlank()) throw HermesProvisioningException("A new API key is required.")
        HermesValidation.validateApiKey(apiKey)?.let { throw HermesProvisioningException(it) }
        val result = rpc(
            signer = signer,
            action = "rotate-credential",
            payload = buildJsonObject {
                put("action", "rotate-credential")
                put("name", name)
                put("api_key", apiKey)
            },
            timeoutMs = ROTATE_TIMEOUT_MS,
            redactSecret = apiKey,
        )
        return json.decodeFromJsonElement(result)
    }

    private suspend fun rpc(
        signer: NostrSigner,
        action: String,
        payload: JsonObject,
        timeoutMs: Long,
        redactSecret: String? = null,
    ): JsonElement {
        val baseUrl = HermesValidation.normalizeEndpointUrl(
            endpointUrlProvider(),
            allowLoopbackHttp = allowLoopbackHttp,
        ) ?: throw HermesProvisioningException("Invalid Hermes provisioning endpoint URL.")
        val url = "$baseUrl/v1/rpc/$action"
        val bodyBytes = json.encodeToString(JsonObject.serializer(), payload).encodeToByteArray()
        if (bodyBytes.size > MAX_BYTES) {
            throw HermesProvisioningException("Provisioning request exceeds the 64 KiB limit.")
        }

        val response = try {
            val authHeader = HermesNip98Auth.buildAuthorizationHeader(
                signer = signer,
                method = "POST",
                url = url,
                bodyBytes = bodyBytes,
            )
            httpTransport.post(
                url = url,
                authorizationHeader = authHeader,
                bodyBytes = bodyBytes,
                timeoutMs = timeoutMs,
            )
        } catch (error: HermesProvisioningException) {
            throw redact(error, redactSecret)
        } catch (error: Exception) {
            val detail = error.message ?: error::class.simpleName ?: "Network error"
            throw redact(HermesProvisioningException("Could not reach Hermes provisioner: $detail"), redactSecret)
        }

        if (response.bodyBytes.size > MAX_BYTES) {
            throw HermesProvisioningException(
                "Hermes provisioner response exceeded 64 KiB.",
                statusCode = response.statusCode,
            )
        }

        val envelope = try {
            json.parseToJsonElement(response.bodyBytes.decodeToString()).jsonObject
        } catch (_: Exception) {
            throw HermesProvisioningException(
                "Hermes provisioner returned malformed JSON (HTTP ${response.statusCode}).",
                statusCode = response.statusCode,
            )
        }

        val ok = envelope["ok"]?.jsonPrimitive?.booleanOrNull
        if (response.statusCode in 200..299 && ok == true) {
            return envelope["result"]
                ?: throw HermesProvisioningException("Hermes provisioner returned an empty result.", statusCode = response.statusCode)
        }

        val errorMessage = envelope["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: when (response.statusCode) {
                401 -> "NIP-98 authentication failed."
                403 -> "This npub is not authorized to provision Hermes profiles."
                else -> "Hermes provisioner request failed (HTTP ${response.statusCode})."
            }
        val retryable = envelope["retryable"]?.jsonPrimitive?.booleanOrNull == true
        throw redact(
            HermesProvisioningException(errorMessage, statusCode = response.statusCode, retryable = retryable),
            redactSecret,
        )
    }

    private fun redact(error: HermesProvisioningException, secret: String?): HermesProvisioningException {
        if (secret.isNullOrEmpty() || error.message.isNullOrEmpty() || !error.message!!.contains(secret)) {
            return error
        }
        return HermesProvisioningException(
            message = error.message!!.replace(secret, "[redacted API key]"),
            statusCode = error.statusCode,
            retryable = error.retryable,
        )
    }

    companion object {
        const val MAX_BYTES: Int = 64 * 1024
        const val CREATE_TIMEOUT_MS: Long = 300_000L
        const val START_TIMEOUT_MS: Long = 270_000L
        const val ROTATE_TIMEOUT_MS: Long = 210_000L
        const val READ_TIMEOUT_MS: Long = 60_000L
    }
}

class KtorHermesHttpTransport(
    private val client: HttpClient = HttpClient(platformHttpClientEngineFactory()) {
        install(HttpTimeout)
    },
    private val maxResponseBytes: Int = HermesProvisioningClient.MAX_BYTES,
) : HermesHttpTransport {
    override suspend fun post(
        url: String,
        authorizationHeader: String,
        bodyBytes: ByteArray,
        timeoutMs: Long,
    ): HermesHttpResponse {
        return client.preparePost(url) {
            timeout {
                requestTimeoutMillis = timeoutMs
                connectTimeoutMillis = 15_000L
                socketTimeoutMillis = timeoutMs
            }
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, authorizationHeader)
            setBody(bodyBytes)
        }.execute { response ->
            val statusCode = response.status.value
            val declaredLength = response.contentLength()
            if (declaredLength != null && declaredLength > maxResponseBytes) {
                throw HermesProvisioningException(
                    "Hermes provisioner response exceeded 64 KiB.",
                    statusCode = statusCode,
                )
            }
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(maxResponseBytes + 1)
            var total = 0
            while (true) {
                val read = channel.readAvailable(buffer, total, buffer.size - total)
                if (read <= 0) break
                total += read
                if (total > maxResponseBytes) {
                    throw HermesProvisioningException(
                        "Hermes provisioner response exceeded 64 KiB.",
                        statusCode = statusCode,
                    )
                }
            }
            HermesHttpResponse(
                statusCode = statusCode,
                bodyBytes = buffer.copyOf(total),
            )
        }
    }
}
