package mobi.giza.compose.hermes

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HermesProviderInfo(
    val id: String,
    val label: String,
    val provider: String = "",
    val model: String = "",
    @SerialName("credential_env") val credentialEnv: String = "",
    @SerialName("context_length") val contextLength: Long = 0,
    @SerialName("supports_vision") val supportsVision: Boolean = false,
    @SerialName("quota_warning") val quotaWarning: String = "",
    @SerialName("allow_custom_model") val allowCustomModel: Boolean = false,
    val models: List<String> = emptyList(),
    @SerialName("shared_credential_available") val sharedCredentialAvailable: Boolean = false,
)

@Serializable
data class HermesProvidersCatalog(
    val version: Int,
    val providers: List<HermesProviderInfo>,
)

@Serializable
data class HermesModelInfo(
    val id: String,
    val label: String,
    @SerialName("context_length") val contextLength: Long? = null,
    @SerialName("supports_vision") val supportsVision: Boolean? = null,
    @SerialName("allowance_go") val allowanceGo: String? = null,
)

@Serializable
data class HermesModelCatalog(
    val models: List<HermesModelInfo>,
    @SerialName("default_model") val defaultModel: String = "",
    val stale: Boolean = false,
)

@Serializable
data class HermesProfile(
    val name: String,
    val pubkey: String,
    val npub: String? = null,
    val platform: String = "buzz",
    @SerialName("relay_url") val relayUrl: String = "",
    val relays: List<String> = emptyList(),
    @SerialName("allowed_users") val allowedUsers: List<String> = emptyList(),
    @SerialName("allowed_groups") val allowedGroups: List<String> = emptyList(),
    @SerialName("require_mention") val requireMention: Boolean = true,
    @SerialName("model_preset") val modelPreset: String = "deepseek-flash",
    @SerialName("model_id") val modelId: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    val created: Boolean? = null,
    val stage: String? = null,
    @SerialName("relay_member") val relayMember: Boolean? = null,
)

@Serializable
data class HermesStartResult(
    val name: String,
    val platform: String = "giza",
    val status: String,
    @SerialName("bridge_connected") val bridgeConnected: Boolean = false,
    @SerialName("key_package_published") val keyPackagePublished: Boolean = false,
    val detail: String = "",
)

@Serializable
data class HermesStatusResult(
    val name: String,
    val platform: String = "giza",
    val status: String,
    @SerialName("bridge_connected") val bridgeConnected: Boolean = false,
    @SerialName("key_package_valid") val keyPackageValid: Boolean? = null,
    @SerialName("connected_relays") val connectedRelays: Int? = null,
    val detail: String = "",
)

@Serializable
data class HermesRotateResult(
    val name: String,
    val status: String,
    val detail: String = "",
)

/**
 * Validated non-secret profile creation specification for Giza Hermes agents.
 * An optional provider API key is passed separately into [HermesProvisioningTransport.create]
 * and never retained inside profile state.
 */
data class HermesCreateSpec(
    val name: String,
    val relays: List<String>,
    val allowedUsers: List<String>,
    val allowedGroups: List<String> = emptyList(),
    val requireMention: Boolean = true,
    val modelPreset: String,
    val modelId: String,
)
