package mobi.giza.compose.hermes

import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.ui.view.model.HermesProfilesViewModel
import mobi.giza.compose.ui.view.state.HermesInventoryState

@OptIn(ExperimentalCoroutinesApi::class)
class HermesProfilesViewModelJvmTest {

    private class FakeTransport : HermesProvisioningTransport {
        var providersResult: HermesProvidersCatalog = HermesProvidersCatalog(
            version = 1,
            providers = listOf(
                HermesProviderInfo(
                    id = "deepseek-flash",
                    label = "DeepSeek Flash",
                    model = "deepseek-flash",
                    sharedCredentialAvailable = true,
                ),
                HermesProviderInfo(
                    id = "opencode-go",
                    label = "OpenCode Go",
                    sharedCredentialAvailable = false,
                ),
            ),
        )
        val modelResponses = mutableMapOf<String, CompletableDeferred<HermesModelCatalog>>()
        var listResults = ArrayDeque<Result<List<HermesProfile>>>()
        var createResult: Result<HermesProfile> = Result.success(
            HermesProfile(
                name = "civilist-ops",
                pubkey = "a".repeat(64),
                npub = "npub1agent",
                platform = "giza",
                stage = "ready-to-start",
                created = true,
            )
        )
        var capturedApiKey: String? = null
        val startedNames = mutableListOf<String>()
        val statusNames = mutableListOf<String>()
        val deferredLists = ArrayDeque<CompletableDeferred<List<HermesProfile>>>()

        override suspend fun providers(signer: NostrSigner): HermesProvidersCatalog = providersResult

        override suspend fun models(signer: NostrSigner, modelPreset: String): HermesModelCatalog {
            modelResponses[modelPreset]?.let { return it.await() }
            return when (modelPreset) {
                "opencode-go" -> HermesModelCatalog(
                    models = listOf(
                        HermesModelInfo("kimi-k3", "Kimi K3"),
                        HermesModelInfo("deepseek-v4.1-flash", "DeepSeek V4.1 Flash"),
                    ),
                    defaultModel = "deepseek-v4.1-flash",
                    stale = true,
                )
                else -> HermesModelCatalog(
                    models = listOf(HermesModelInfo("deepseek-flash", "DeepSeek Flash")),
                    defaultModel = "deepseek-flash",
                )
            }
        }

        override suspend fun list(signer: NostrSigner): List<HermesProfile> {
            if (deferredLists.isNotEmpty()) return deferredLists.removeFirst().await()
            return if (listResults.isEmpty()) emptyList() else listResults.removeFirst().getOrThrow()
        }

        override suspend fun create(signer: NostrSigner, spec: HermesCreateSpec, apiKey: String?): HermesProfile {
            capturedApiKey = apiKey
            return createResult.getOrThrow()
        }

        override suspend fun start(signer: NostrSigner, name: String): HermesStartResult {
            startedNames += name
            return HermesStartResult(name = name, platform = "giza", status = "host-gateway-restarted")
        }

        override suspend fun status(signer: NostrSigner, name: String): HermesStatusResult {
            statusNames += name
            return HermesStatusResult(name = name, platform = "giza", status = "host-active", bridgeConnected = true)
        }

        override suspend fun rotateCredential(signer: NostrSigner, name: String, apiKey: String): HermesRotateResult =
            HermesRotateResult(name = name, status = "credential-rotated-gateway-restarted")
    }

    @Test
    fun selectsDefaultModelFencesStaleProviderResponsesAndPreservesInventoryOnRefreshFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val signer = NostrSignerInternal(KeyPair())
        val transport = FakeTransport()
        val initialProfile = HermesProfile(name = "existing", pubkey = "b".repeat(64), platform = "giza")
        transport.listResults.addLast(Result.success(listOf(initialProfile)))
        transport.listResults.addLast(Result.failure(HermesProvisioningException("temporary outage")))

        val slowDeepSeek = CompletableDeferred<HermesModelCatalog>()
        val fastGo = CompletableDeferred<HermesModelCatalog>()
        transport.modelResponses["deepseek-flash"] = slowDeepSeek
        transport.modelResponses["opencode-go"] = fastGo

        val vm = HermesProfilesViewModel(
            signerProvider = { signer },
            transport = transport,
            loadEndpoint = { "https://agents.civil.ist" },
            saveEndpoint = { it },
            initialAllowedUsers = "c".repeat(64),
            initialAllowedGroups = "",
            initialRelays = "wss://ephemeral.mantra.press",
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        vm.loadInitial()
        advanceUntilIdle()
        // Switch provider before slowDeepSeek resolves.
        vm.selectProvider("opencode-go")
        fastGo.complete(
            HermesModelCatalog(
                models = listOf(
                    HermesModelInfo("kimi-k3", "Kimi K3"),
                    HermesModelInfo("deepseek-v4.1-flash", "DeepSeek V4.1 Flash"),
                ),
                defaultModel = "deepseek-v4.1-flash",
                stale = true,
            )
        )
        advanceUntilIdle()
        // Now complete the older provider's response; generation fencing must ignore it.
        slowDeepSeek.complete(
            HermesModelCatalog(
                models = listOf(HermesModelInfo("deepseek-flash", "DeepSeek Flash")),
                defaultModel = "deepseek-flash",
            )
        )
        advanceUntilIdle()

        assertEquals("opencode-go", vm.uiState.selectedProviderId)
        assertEquals("deepseek-v4.1-flash", vm.uiState.selectedModelId)
        assertTrue(vm.uiState.modelsStale)

        // Failed refresh must preserve the existing profile list.
        vm.refreshProfiles()
        advanceUntilIdle()
        val loaded = assertIs<HermesInventoryState.Loaded>(vm.uiState.inventory)
        assertEquals(listOf(initialProfile), loaded.profiles)
        assertEquals("temporary outage", vm.uiState.refreshError)
    }

    @Test
    fun createClearsApiKeyBeforeDispatchAndPreservesDraftOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val signer = NostrSignerInternal(KeyPair())
        val transport = FakeTransport()
        transport.createResult = Result.failure(HermesProvisioningException("worker busy"))

        val vm = HermesProfilesViewModel(
            signerProvider = { signer },
            transport = transport,
            loadEndpoint = { "https://agents.civil.ist" },
            saveEndpoint = { it },
            initialAllowedUsers = "c".repeat(64),
            initialAllowedGroups = "",
            initialRelays = "wss://ephemeral.mantra.press",
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        vm.loadInitial()
        advanceUntilIdle()
        vm.updateName("civilist-ops")

        var cleared = false
        vm.createProfile(
            apiKey = "sk-transient",
            onClearApiKey = { cleared = true },
        )
        advanceUntilIdle()

        assertTrue(cleared)
        assertEquals("sk-transient", transport.capturedApiKey)
        assertEquals("civilist-ops", vm.uiState.nameDraft)
        assertEquals("worker busy", vm.uiState.actionError)
    }

    @Test
    fun switchingEndpointClearsStaleInventoryFencesInFlightLoadsAndBlocksOldProfileActions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val signer = NostrSignerInternal(KeyPair())
        val transport = FakeTransport()
        val serverAProfile = HermesProfile(name = "shared-ops", pubkey = "a".repeat(64), platform = "giza")
        transport.listResults.addLast(Result.success(listOf(serverAProfile)))

        var currentEndpoint = "https://server-a.civil.ist"
        val vm = HermesProfilesViewModel(
            signerProvider = { signer },
            transport = transport,
            loadEndpoint = { currentEndpoint },
            saveEndpoint = { raw ->
                currentEndpoint = raw.trim().trimEnd('/')
                currentEndpoint
            },
            initialAllowedUsers = "c".repeat(64),
            initialAllowedGroups = "",
            initialRelays = "wss://relay.twentyone.ist",
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        vm.loadInitial()
        advanceUntilIdle()
        assertEquals(listOf(serverAProfile), assertIs<HermesInventoryState.Loaded>(vm.uiState.inventory).profiles)

        // Start an in-flight refresh on server A, then switch to server B whose refresh fails.
        val staleServerARefresh = CompletableDeferred<List<HermesProfile>>()
        transport.deferredLists.addLast(staleServerARefresh)
        vm.refreshProfiles()

        transport.listResults.addLast(Result.failure(HermesProvisioningException("server B unreachable")))
        vm.updateEndpointDraft("https://server-b.civil.ist")
        vm.saveEndpointUrl()

        // Immediately after switching, endpoint-scoped state must be cleared (never showing server A's rows).
        assertIs<HermesInventoryState.Loading>(vm.uiState.inventory)
        assertTrue(vm.uiState.providers.isEmpty())
        assertTrue(vm.uiState.models.isEmpty())
        assertTrue(vm.uiState.profileStatuses.isEmpty())

        advanceUntilIdle()
        // Server B's refresh failed -> inventory is Error, NOT server A's cached profiles.
        val errState = assertIs<HermesInventoryState.Error>(vm.uiState.inventory)
        assertEquals("server B unreachable", errState.message)

        // Late response from server A must be ignored by endpoint generation fencing.
        staleServerARefresh.complete(listOf(serverAProfile))
        advanceUntilIdle()
        assertIs<HermesInventoryState.Error>(vm.uiState.inventory)

        // Attempting to start or check status of server A's old profile must be a no-op against server B.
        vm.startProfile("shared-ops")
        vm.checkStatus("shared-ops")
        advanceUntilIdle()
        assertTrue(transport.startedNames.isEmpty())
        assertTrue(transport.statusNames.isEmpty())
    }
}
