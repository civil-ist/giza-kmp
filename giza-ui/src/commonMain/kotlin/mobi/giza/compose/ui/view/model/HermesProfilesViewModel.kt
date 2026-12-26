package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.hermes.HermesEndpointStore
import mobi.giza.compose.hermes.HermesProvisioningTransport
import mobi.giza.compose.hermes.HermesValidation
import mobi.giza.compose.ui.view.state.HermesInventoryState
import mobi.giza.compose.ui.view.state.HermesProfilesUIState

/**
 * Coordinates Hermes profile discovery, provider/model catalog loading (with generation fencing),
 * profile creation, start, and status checks against `hermes-profiles-http`.
 *
 * API keys are intentionally kept out of [uiState] and accepted only as a transient argument to
 * [createProfile], so secrets never linger in Compose UI state or logs.
 */
class HermesProfilesViewModel(
    private val signerProvider: () -> NostrSigner?,
    private val transport: HermesProvisioningTransport,
    private val loadEndpoint: () -> String,
    private val saveEndpoint: (String) -> String,
    initialAllowedUsers: String,
    initialAllowedGroups: String,
    initialRelays: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : ViewModel() {

    var uiState: HermesProfilesUIState by mutableStateOf(
        HermesProfilesUIState(
            endpointUrl = loadEndpoint(),
            endpointDraft = loadEndpoint(),
            relaysDraft = initialRelays.ifBlank { HermesValidation.DEFAULT_GIZA_RELAYS.joinToString("\n") },
            allowedUsersDraft = initialAllowedUsers,
            allowedGroupsDraft = initialAllowedGroups,
            requireMention = initialAllowedGroups.isNotBlank(),
        )
    )
        private set

    private var modelGeneration: Long = 0L
    private var endpointGeneration: Long = 0L

    fun loadInitial() {
        refreshProfiles()
        loadProviders()
    }

    fun updateEndpointDraft(value: String) {
        uiState = uiState.copy(endpointDraft = value, endpointError = null)
    }

    fun saveEndpointUrl(onSaved: () -> Unit = {}) {
        val result = runCatching { saveEndpoint(uiState.endpointDraft) }
        result.fold(
            onSuccess = { normalized ->
                val endpointChanged = normalized != uiState.endpointUrl
                if (endpointChanged) {
                    endpointGeneration += 1
                    modelGeneration += 1
                }
                uiState = if (endpointChanged) {
                    uiState.copy(
                        endpointUrl = normalized,
                        endpointDraft = normalized,
                        endpointError = null,
                        inventory = HermesInventoryState.Loading,
                        refreshError = null,
                        providersLoading = true,
                        providersError = null,
                        providers = emptyList(),
                        selectedProviderId = "",
                        modelsLoading = false,
                        modelsError = null,
                        modelsStale = false,
                        models = emptyList(),
                        selectedModelId = "",
                        isSubmitting = false,
                        pendingProfileAction = null,
                        lastCreatedProfile = null,
                        profileStatuses = emptyMap(),
                        profileStarts = emptyMap(),
                        actionMessage = null,
                        actionError = null,
                    )
                } else {
                    uiState.copy(
                        endpointUrl = normalized,
                        endpointDraft = normalized,
                        endpointError = null,
                        actionError = null,
                    )
                }
                onSaved()
                loadInitial()
            },
            onFailure = { err ->
                uiState = uiState.copy(
                    endpointError = err.message ?: "Provisioning endpoint must be a valid HTTPS origin."
                )
            },
        )
    }

    fun updateName(value: String) {
        uiState = uiState.copy(
            nameDraft = value,
            fieldErrors = uiState.fieldErrors.copy(name = null),
            actionError = null,
        )
    }

    fun updateRelays(value: String) {
        uiState = uiState.copy(
            relaysDraft = value,
            fieldErrors = uiState.fieldErrors.copy(relays = null),
            actionError = null,
        )
    }

    fun updateAllowedUsers(value: String) {
        uiState = uiState.copy(
            allowedUsersDraft = value,
            fieldErrors = uiState.fieldErrors.copy(allowedUsers = null),
            actionError = null,
        )
    }

    fun updateAllowedGroups(value: String) {
        uiState = uiState.copy(
            allowedGroupsDraft = value,
            fieldErrors = uiState.fieldErrors.copy(allowedGroups = null),
            actionError = null,
        )
    }

    fun updateRequireMention(value: Boolean) {
        uiState = uiState.copy(requireMention = value)
    }

    fun selectProvider(providerId: String) {
        if (providerId == uiState.selectedProviderId && uiState.models.isNotEmpty() && uiState.modelsError == null) {
            return
        }
        uiState = uiState.copy(
            selectedProviderId = providerId,
            selectedModelId = "",
            models = emptyList(),
            modelsError = null,
            modelsStale = false,
            fieldErrors = uiState.fieldErrors.copy(model = null, apiKey = null),
        )
        loadModels(providerId)
    }

    fun selectModel(modelId: String) {
        uiState = uiState.copy(
            selectedModelId = modelId,
            fieldErrors = uiState.fieldErrors.copy(model = null),
        )
    }

    fun clearApiKeyError() {
        if (uiState.fieldErrors.apiKey != null) {
            uiState = uiState.copy(fieldErrors = uiState.fieldErrors.copy(apiKey = null))
        }
    }

    fun refreshProfiles() {
        val signer = signerProvider() ?: run {
            uiState = uiState.copy(
                inventory = HermesInventoryState.Error("A signing identity is required to manage Hermes profiles.")
            )
            return
        }
        val reqEndpointGen = endpointGeneration
        val hadProfiles = uiState.inventory is HermesInventoryState.Loaded
        if (!hadProfiles) {
            uiState = uiState.copy(inventory = HermesInventoryState.Loading, refreshError = null)
        } else {
            uiState = uiState.copy(refreshError = null)
        }
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.list(signer) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration) return@withContext
                result.fold(
                    onSuccess = { profiles ->
                        uiState = uiState.copy(
                            inventory = HermesInventoryState.Loaded(profiles),
                            refreshError = null,
                        )
                    },
                    onFailure = { error ->
                        val message = error.message ?: "Could not load Hermes profiles."
                        uiState = if (hadProfiles) {
                            // Failed refreshes on the SAME endpoint preserve the current inventory.
                            uiState.copy(refreshError = message)
                        } else {
                            uiState.copy(inventory = HermesInventoryState.Error(message))
                        }
                    },
                )
            }
        }
    }

    fun loadProviders() {
        val signer = signerProvider() ?: run {
            uiState = uiState.copy(
                providersLoading = false,
                providersError = "A signing identity is required to load providers.",
            )
            return
        }
        val reqEndpointGen = endpointGeneration
        uiState = uiState.copy(providersLoading = true, providersError = null)
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.providers(signer) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration) return@withContext
                result.fold(
                    onSuccess = { catalog ->
                        val providers = catalog.providers
                        val chosen = providers.firstOrNull { it.id == uiState.selectedProviderId }
                            ?: providers.firstOrNull()
                        uiState = uiState.copy(
                            providersLoading = false,
                            providersError = null,
                            providers = providers,
                            selectedProviderId = chosen?.id.orEmpty(),
                        )
                        if (chosen != null) {
                            loadModels(chosen.id)
                        }
                    },
                    onFailure = { error ->
                        uiState = uiState.copy(
                            providersLoading = false,
                            providersError = error.message ?: "Could not load model providers.",
                        )
                    },
                )
            }
        }
    }

    fun loadModels(providerId: String = uiState.selectedProviderId) {
        if (providerId.isBlank()) return
        val signer = signerProvider() ?: return
        val reqEndpointGen = endpointGeneration
        val generation = ++modelGeneration
        val previousModelId = uiState.selectedModelId
        uiState = uiState.copy(modelsLoading = true, modelsError = null, modelsStale = false)
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.models(signer, providerId) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration || generation != modelGeneration) return@withContext
                result.fold(
                    onSuccess = { catalog ->
                        val ids = catalog.models.map { it.id }.toSet()
                        val selected = when {
                            previousModelId in ids -> previousModelId
                            catalog.defaultModel in ids -> catalog.defaultModel
                            else -> catalog.models.firstOrNull()?.id.orEmpty()
                        }
                        uiState = uiState.copy(
                            modelsLoading = false,
                            modelsError = null,
                            modelsStale = catalog.stale,
                            models = catalog.models,
                            selectedModelId = selected,
                        )
                    },
                    onFailure = { error ->
                        uiState = uiState.copy(
                            modelsLoading = false,
                            modelsError = error.message ?: "Could not load provider models.",
                            models = emptyList(),
                            selectedModelId = "",
                        )
                    },
                )
            }
        }
    }

    fun createProfile(
        apiKey: String,
        onClearApiKey: () -> Unit,
        onCreated: (String) -> Unit = {},
    ) {
        if (uiState.isSubmitting || uiState.pendingProfileAction != null) return
        val signer = signerProvider() ?: run {
            onClearApiKey()
            uiState = uiState.copy(actionError = "A signing identity is required to create a profile.")
            return
        }
        val reqEndpointGen = endpointGeneration
        val requiresApiKey = uiState.selectedProvider?.sharedCredentialAvailable != true
        val validation = HermesValidation.validateCreateDraft(
            name = uiState.nameDraft,
            relaysInput = uiState.relaysDraft,
            allowedUsersInput = uiState.allowedUsersDraft,
            allowedGroupsInput = uiState.allowedGroupsDraft,
            requireMention = uiState.requireMention,
            modelPreset = uiState.selectedProviderId,
            modelId = uiState.selectedModelId,
            apiKey = apiKey,
            requiresApiKey = requiresApiKey,
        )
        val spec = validation.spec
        if (spec == null) {
            uiState = uiState.copy(fieldErrors = validation.errors, actionError = null)
            return
        }
        // Clear secret immediately before dispatching network request.
        onClearApiKey()
        val submittedKey = apiKey.takeIf { it.isNotEmpty() }
        uiState = uiState.copy(
            isSubmitting = true,
            fieldErrors = HermesValidation.DraftErrors(),
            actionError = null,
            actionMessage = null,
        )
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.create(signer, spec, submittedKey) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration) return@withContext
                result.fold(
                    onSuccess = { profile ->
                        val initialProvider = uiState.providers.firstOrNull()?.id.orEmpty()
                        uiState = uiState.copy(
                            isSubmitting = false,
                            nameDraft = "",
                            lastCreatedProfile = profile,
                            selectedProviderId = initialProvider,
                            selectedModelId = "",
                            actionError = null,
                            actionMessage = "Created ${profile.name} (${profile.npub ?: profile.pubkey}).",
                        )
                        onCreated(profile.name)
                        refreshProfiles()
                        if (initialProvider.isNotBlank()) loadModels(initialProvider)
                    },
                    onFailure = { error ->
                        // Failed creates preserve the non-secret form draft.
                        uiState = uiState.copy(
                            isSubmitting = false,
                            actionError = error.message ?: "Could not create Hermes profile.",
                        )
                    },
                )
            }
        }
    }

    fun startProfile(name: String, onStarted: (String) -> Unit = {}) {
        if (uiState.isSubmitting || uiState.pendingProfileAction != null) return
        val loaded = uiState.inventory as? HermesInventoryState.Loaded ?: return
        if (loaded.profiles.none { it.name == name }) return
        val signer = signerProvider() ?: return
        val reqEndpointGen = endpointGeneration
        uiState = uiState.copy(pendingProfileAction = name, actionError = null, actionMessage = null)
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.start(signer, name) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration) return@withContext
                result.fold(
                    onSuccess = { startResult ->
                        uiState = uiState.copy(
                            pendingProfileAction = null,
                            profileStarts = uiState.profileStarts + (name to startResult),
                            actionMessage = "Started $name (${startResult.status}).",
                        )
                        onStarted(name)
                    },
                    onFailure = { error ->
                        uiState = uiState.copy(
                            pendingProfileAction = null,
                            actionError = error.message ?: "Could not start $name.",
                        )
                    },
                )
            }
        }
    }

    fun checkStatus(name: String) {
        if (uiState.isSubmitting || uiState.pendingProfileAction != null) return
        val loaded = uiState.inventory as? HermesInventoryState.Loaded ?: return
        if (loaded.profiles.none { it.name == name }) return
        val signer = signerProvider() ?: return
        val reqEndpointGen = endpointGeneration
        uiState = uiState.copy(pendingProfileAction = name, actionError = null, actionMessage = null)
        viewModelScope.launch(ioDispatcher) {
            val result = runCatching { transport.status(signer, name) }
            withContext(mainDispatcher) {
                if (reqEndpointGen != endpointGeneration) return@withContext
                result.fold(
                    onSuccess = { statusResult ->
                        uiState = uiState.copy(
                            pendingProfileAction = null,
                            profileStatuses = uiState.profileStatuses + (name to statusResult),
                            actionMessage = "$name: ${statusResult.status}",
                        )
                    },
                    onFailure = { error ->
                        uiState = uiState.copy(
                            pendingProfileAction = null,
                            actionError = error.message ?: "Could not check status for $name.",
                        )
                    },
                )
            }
        }
    }

    companion object {
        fun factory(
            signerProvider: () -> NostrSigner?,
            transport: HermesProvisioningTransport,
            endpointStore: HermesEndpointStore,
            initialAllowedUsers: String,
            initialAllowedGroups: String,
            initialRelays: String,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                HermesProfilesViewModel(
                    signerProvider = signerProvider,
                    transport = transport,
                    loadEndpoint = { endpointStore.loadEndpointUrl() },
                    saveEndpoint = { endpointStore.saveEndpointUrl(it) },
                    initialAllowedUsers = initialAllowedUsers,
                    initialAllowedGroups = initialAllowedGroups,
                    initialRelays = initialRelays,
                )
            }
        }
    }
}
