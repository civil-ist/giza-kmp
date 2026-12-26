package mobi.giza.compose.ui.view.state

import mobi.giza.compose.hermes.HermesModelInfo
import mobi.giza.compose.hermes.HermesProfile
import mobi.giza.compose.hermes.HermesProviderInfo
import mobi.giza.compose.hermes.HermesStartResult
import mobi.giza.compose.hermes.HermesStatusResult
import mobi.giza.compose.hermes.HermesValidation

sealed interface HermesInventoryState {
    data object Loading : HermesInventoryState
    data class Error(val message: String) : HermesInventoryState
    data class Loaded(val profiles: List<HermesProfile>) : HermesInventoryState
}

data class HermesProfilesUIState(
    val endpointUrl: String = HermesValidation.DEFAULT_ENDPOINT_URL,
    val endpointDraft: String = HermesValidation.DEFAULT_ENDPOINT_URL,
    val endpointError: String? = null,
    val inventory: HermesInventoryState = HermesInventoryState.Loading,
    val refreshError: String? = null,
    val providersLoading: Boolean = false,
    val providersError: String? = null,
    val providers: List<HermesProviderInfo> = emptyList(),
    val selectedProviderId: String = "",
    val modelsLoading: Boolean = false,
    val modelsError: String? = null,
    val modelsStale: Boolean = false,
    val models: List<HermesModelInfo> = emptyList(),
    val selectedModelId: String = "",
    val nameDraft: String = "",
    val relaysDraft: String = HermesValidation.DEFAULT_GIZA_RELAYS.joinToString("\n"),
    val allowedUsersDraft: String = "",
    val allowedGroupsDraft: String = "",
    val requireMention: Boolean = true,
    val fieldErrors: HermesValidation.DraftErrors = HermesValidation.DraftErrors(),
    val isSubmitting: Boolean = false,
    val pendingProfileAction: String? = null,
    val lastCreatedProfile: HermesProfile? = null,
    val profileStatuses: Map<String, HermesStatusResult> = emptyMap(),
    val profileStarts: Map<String, HermesStartResult> = emptyMap(),
    val actionMessage: String? = null,
    val actionError: String? = null,
) {
    val selectedProvider: HermesProviderInfo?
        get() = providers.firstOrNull { it.id == selectedProviderId }

    val canCreate: Boolean
        get() = !isSubmitting &&
            pendingProfileAction == null &&
            !providersLoading &&
            !modelsLoading &&
            providersError == null &&
            modelsError == null &&
            selectedProviderId.isNotBlank() &&
            selectedModelId.isNotBlank()
}
