package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import mobi.giza.compose.database.model.intermdiate.LocalAccount
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.ui.composable.navigation.routes.SovereignWalletStartupRoute
import mobi.giza.compose.ui.composable.navigation.routes.StorageIntegrityErrorRoute
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.NavigationViewModel
import mobi.giza.compose.ui.view.state.NavigationUIState
import mobi.giza.compose.ui.view.state.StorageIntegrityFailure
import mobi.giza.compose.ui.view.state.StorageIntegrityFailureKind
import mobi.giza.compose.ui.view.state.classifyStorageIntegrityFailure
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
internal object StorageIntegrityRouteTestStart

@OptIn(ExperimentalTestApi::class)
class StorageIntegrityErrorScreenJvmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val privateKey = PrivateKey(ByteVector32("02".repeat(32)))

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun testIdentity(): Identity = Identity.signing(
        id = privateKey.publicKey().xOnly().toWalletId(),
        kind = IdentityKind.NostrSecret,
        nostrPrivateKey = privateKey,
        userPrefs = UserPrefs(prefsStore("user")),
        internalPrefs = InternalPrefs(prefsStore("internal")),
    )

    private class ThrowingStorageRepository(
        private val onGetLocalAccounts: () -> List<LocalAccount> = { emptyList() },
        private val onObserveLocalAccount: () -> Flow<LocalAccount?> = { flow { emit(null) } },
    ) : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        override suspend fun getLocalAccounts(): List<LocalAccount> = onGetLocalAccounts()
        override suspend fun observeLocalAccount(publicKey: HexKey): Flow<LocalAccount?> =
            onObserveLocalAccount()
    }

    @Test
    fun `classifyStorageIntegrityFailure classifies direct and wrapped integrity exceptions and ignores cancellations`() {
        val rollback = DatabaseStateRollbackException(
            "Live MLS/FROST database state rollback or divergence detected: dbEpoch=642, platformEpoch=643",
        )
        assertEquals(
            StorageIntegrityFailure(
                kind = StorageIntegrityFailureKind.STATE_ROLLBACK,
                detail = "Live MLS/FROST database state rollback or divergence detected: dbEpoch=642, platformEpoch=643",
            ),
            classifyStorageIntegrityFailure(rollback),
        )

        val wrappedKey = IllegalStateException("open failed", DatabaseSecretKeyException("DEK missing"))
        assertEquals(
            StorageIntegrityFailure(
                kind = StorageIntegrityFailureKind.KEY_UNAVAILABLE,
                detail = "DEK missing",
            ),
            classifyStorageIntegrityFailure(wrappedKey),
        )

        val wrappedDecrypt = RuntimeException(DatabaseSecretDecryptionException("AEAD tag mismatch"))
        assertEquals(
            StorageIntegrityFailure(
                kind = StorageIntegrityFailureKind.DECRYPTION_FAILED,
                detail = "AEAD tag mismatch",
            ),
            classifyStorageIntegrityFailure(wrappedDecrypt),
        )

        assertNull(classifyStorageIntegrityFailure(CancellationException("cancelled")))
        assertNull(classifyStorageIntegrityFailure(IllegalStateException("unrelated error")))
    }

    @Test
    fun `loadNostrProfile catching DatabaseStateRollbackException transitions to latched StorageIntegrityError`() = runBlocking {
        val rollbackMessage =
            "Live MLS/FROST database state rollback or divergence detected: dbEpoch=642, platformEpoch=643"
        var throwRollback = true
        val repo = ThrowingStorageRepository(
            onGetLocalAccounts = {
                if (throwRollback) throw DatabaseStateRollbackException(rollbackMessage)
                emptyList()
            },
        )
        val scope = CoroutineScope(Job())
        val viewModel = NavigationViewModel(
            activeIdentityStateFlow = MutableStateFlow<Identity?>(null),
            initialNavigationUIState = NavigationUIState.StartupPhoenix,
            nostrRepository = repo,
            scope = scope,
        ).also { scope.cancel() }

        viewModel.loadNostrProfile(SovereignWalletStartupRoute)
        val state = viewModel.navigationUIState.value
        assertTrue(state is NavigationUIState.StorageIntegrityError)
        assertEquals(StorageIntegrityFailureKind.STATE_ROLLBACK, state.failure.kind)
        assertEquals(rollbackMessage, state.failure.detail)

        // Once latched, subsequent calls cannot silently overwrite the fail-closed state.
        throwRollback = false
        viewModel.loadNostrProfile(SovereignWalletStartupRoute)
        assertEquals(state, viewModel.navigationUIState.value)
    }

    @Test
    fun `observeProfile catching wrapped DatabaseSecretKeyException transitions to StorageIntegrityError instead of stranding`() {
        val identity = testIdentity()
        val repo = ThrowingStorageRepository(
            onObserveLocalAccount = {
                flow {
                    throw IllegalStateException("room open failed", DatabaseSecretKeyException("KeyStore locked"))
                }
            },
        )
        val scope = CoroutineScope(Job())
        val viewModel = NavigationViewModel(
            activeIdentityStateFlow = MutableStateFlow<Identity?>(identity),
            initialNavigationUIState = NavigationUIState.StartupPhoenix,
            nostrRepository = repo,
            scope = scope,
        )

        try {
            val destination = runBlocking {
                withTimeout(15_000) {
                    viewModel.navigationUIState.first { it !is NavigationUIState.StartupPhoenix }
                }
            }
            assertEquals(
                NavigationUIState.StorageIntegrityError(
                    StorageIntegrityFailure(
                        kind = StorageIntegrityFailureKind.KEY_UNAVAILABLE,
                        detail = "KeyStore locked",
                    ),
                ),
                destination,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `StorageIntegrityErrorScreen renders fail-closed messaging for every failure kind without spinner or retry`() {
        val expectedTitles = mapOf(
            StorageIntegrityFailureKind.STATE_ROLLBACK to "Storage integrity check failed",
            StorageIntegrityFailureKind.KEY_UNAVAILABLE to "Storage encryption key unavailable",
            StorageIntegrityFailureKind.DECRYPTION_FAILED to "Encrypted storage verification failed",
        )
        expectedTitles.forEach { (kind, title) ->
            val detail = "Diagnostic detail for $kind"
            runDesktopComposeUiTest(width = 600, height = 900) {
                setContent {
                    GizaTheme {
                        ProvideSnackbarHost {
                            Box(modifier = Modifier.fillMaxSize()) {
                                StorageIntegrityErrorScreen(
                                    failure = StorageIntegrityFailure(kind = kind, detail = detail),
                                )
                            }
                        }
                    }
                }
                onNodeWithText(title).assertExists()
                onNodeWithText("Back up your app data directory", substring = true).assertExists()
                onNodeWithText(detail).assertExists()
                onNodeWithText("Opening profile…").assertDoesNotExist()
                onNodeWithText("Try again").assertDoesNotExist()
                onNodeWithContentDescription("Back").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `StorageIntegrityErrorRoute round-trips rollback diagnostic detail through navigation-compose`() {
        val detail =
            "Live MLS/FROST database state rollback or divergence detected: dbEpoch=642, platformEpoch=643"
        val route = StorageIntegrityErrorRoute(
            kind = StorageIntegrityFailureKind.STATE_ROLLBACK,
            detail = detail,
        )
        var arrived: StorageIntegrityErrorRoute? = null
        runDesktopComposeUiTest(width = 600, height = 900) {
            lateinit var controller: NavHostController
            setContent {
                GizaTheme {
                    ProvideSnackbarHost {
                        controller = rememberNavController()
                        NavHost(navController = controller, startDestination = StorageIntegrityRouteTestStart) {
                            composable<StorageIntegrityRouteTestStart> { Text("start") }
                            composable<StorageIntegrityErrorRoute> { entry ->
                                val parsed = entry.toRoute<StorageIntegrityErrorRoute>()
                                arrived = parsed
                                StorageIntegrityErrorScreen(
                                    failure = StorageIntegrityFailure(
                                        kind = parsed.failureKind,
                                        detail = parsed.detail,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            runOnUiThread { controller.navigate(route) }
            waitForIdle()
            onNodeWithText("Storage integrity check failed").assertExists()
            onNodeWithText(detail).assertExists()
        }
        assertNotNull(arrived)
        assertEquals(route, arrived)
    }
}
