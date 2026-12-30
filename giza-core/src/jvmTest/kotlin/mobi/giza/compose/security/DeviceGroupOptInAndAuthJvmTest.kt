package mobi.giza.compose.security

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.DeviceGroupOptInStore
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DeviceGroupOptInAndAuthJvmTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun optInStoreDefaultsOffIsolatesProfilesAndFailsClosedOnCorruptJson() {
        val dir = tempFolder.newFolder("optin")
        val okioDir = dir.absolutePath.toPath()
        val store = DeviceGroupOptInStore(okioDir)

        assertTrue(store.loadOptedInPublicKeys().isEmpty())
        assertFalse(store.isOptedIn("a".repeat(64)))

        store.setOptedIn("A".repeat(64), enabled = true)
        assertTrue(store.isOptedIn("a".repeat(64)))
        assertFalse(store.isOptedIn("b".repeat(64)))

        // Persists across restart and remains isolated
        val reloaded = DeviceGroupOptInStore(okioDir)
        assertTrue(reloaded.isOptedIn("a".repeat(64)))
        assertFalse(reloaded.isOptedIn("b".repeat(64)))

        reloaded.clearOptIn("a".repeat(64))
        assertFalse(reloaded.isOptedIn("a".repeat(64)))

        // Corrupt JSON fails closed to off/empty
        File(dir, "device-group-opt-in.json").writeText("{not-json")
        val corruptReload = DeviceGroupOptInStore(okioDir)
        assertTrue(corruptReload.loadOptedInPublicKeys().isEmpty())
    }

    @Test
    fun deviceGroupsAllowLocalAndRemoteSignersAndExcludeReadOnlyIdentities() {
        fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
            tempFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
        }
        val key = KeyPair()
        val priv = PrivateKey(ByteVector32(checkNotNull(key.privKey)))
        val pubHex = key.pubKey.toHexKey()

        val localIdentity = Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(prefs("u1")),
            internalPrefs = InternalPrefs(prefs("i1")),
        )
        assertTrue(localIdentity.supportsDeviceGroups)

        val readOnly = Identity.readOnly(
            id = priv.publicKey().xOnly().toWalletId(),
            nostrPublicKey = pubHex,
            userPrefs = UserPrefs(prefs("u2")),
            internalPrefs = InternalPrefs(prefs("i2")),
        )
        assertFalse(readOnly.supportsDeviceGroups)

        val remote = Identity.remoteSigner(
            id = priv.publicKey().xOnly().toWalletId(),
            config = RemoteSignerConfig(
                userPublicKey = pubHex,
                remoteSignerPublicKey = pubHex,
                relays = listOf("wss://relay.invalid"),
                clientPrivateKey = priv,
                hostKeySeed = ByteArray(32) { 1 },
            ),
            signer = NostrSignerInternal(key),
            userPrefs = UserPrefs(prefs("u3")),
            internalPrefs = InternalPrefs(prefs("i3")),
        )
        assertTrue(remote.supportsDeviceGroups)
        assertFalse(remote.hasLocalSecret)
        assertTrue(remote.hostKeySeed != null)
    }

    @Test
    fun guardedAuthorizerFailsClosedOnAccountSwitchBackgroundCancelAndFailure() = runBlocking {
        var activeAccount: String? = "a".repeat(64)
        var foreground = true
        val request = LocalAuthorizationRequest(
            action = LocalAuthorizationAction.START_LINKING,
            accountPublicKey = "a".repeat(64),
            title = "Confirm",
            subtitle = "Confirm link",
        )

        val okAuthorizer = GuardedLocalDeviceAuthorizer(
            delegate = object : LocalDeviceAuthorizer {
                override suspend fun authorize(request: LocalAuthorizationRequest) = LocalAuthorizationResult.Authorized
            },
            currentAccountPublicKey = { activeAccount },
            isForeground = { foreground },
        )
        assertEquals(LocalAuthorizationResult.Authorized, okAuthorizer.authorize(request))

        // Account switched mid-prompt must return ContextChanged even if delegate returned Authorized
        val switchedMidPrompt = GuardedLocalDeviceAuthorizer(
            delegate = object : LocalDeviceAuthorizer {
                override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                    activeAccount = "b".repeat(64)
                    return LocalAuthorizationResult.Authorized
                }
            },
            currentAccountPublicKey = { activeAccount },
            isForeground = { foreground },
        )
        assertEquals(LocalAuthorizationResult.ContextChanged, switchedMidPrompt.authorize(request))

        // Backgrounded before or during prompt fails closed with ContextChanged
        activeAccount = "a".repeat(64)
        foreground = false
        assertEquals(LocalAuthorizationResult.ContextChanged, okAuthorizer.authorize(request))

        foreground = true
        val backgroundedMidPrompt = GuardedLocalDeviceAuthorizer(
            delegate = object : LocalDeviceAuthorizer {
                override suspend fun authorize(request: LocalAuthorizationRequest): LocalAuthorizationResult {
                    foreground = false
                    return LocalAuthorizationResult.Authorized
                }
            },
            currentAccountPublicKey = { activeAccount },
            isForeground = { foreground },
        )
        assertEquals(LocalAuthorizationResult.ContextChanged, backgroundedMidPrompt.authorize(request))

        // Cancelled & Unavailable propagate
        foreground = true
        val cancelAuthorizer = GuardedLocalDeviceAuthorizer(
            delegate = object : LocalDeviceAuthorizer {
                override suspend fun authorize(request: LocalAuthorizationRequest) = LocalAuthorizationResult.Cancelled
            },
            currentAccountPublicKey = { activeAccount },
            isForeground = { foreground },
        )
        assertEquals(LocalAuthorizationResult.Cancelled, cancelAuthorizer.authorize(request))
    }

    @Test
    fun desktopKeyStoreBootstrapVerifyPassphraseVerifiesWithoutMutatingStore() {
        JvmKeyStore.lock()
        try {
            val dir = tempFolder.newFolder("desktop-keystore")
            val pass = "correct-horse-battery".toCharArray()
            DesktopKeyStoreBootstrap.unlockDurably(pass, dir)

            val storeFile = File(dir, JVM_KEYSTORE_FILE_NAME)
            val originalBytes = storeFile.readBytes()

            assertTrue(DesktopKeyStoreBootstrap.verifyPassphrase("correct-horse-battery".toCharArray(), dir))
            assertFalse(DesktopKeyStoreBootstrap.verifyPassphrase("wrong-passphrase".toCharArray(), dir))
            assertFalse(DesktopKeyStoreBootstrap.verifyPassphrase(CharArray(0), dir))
            assertFalse(DesktopKeyStoreBootstrap.verifyPassphrase("correct-horse-battery".toCharArray(), tempFolder.newFolder("missing")))

            assertTrue(originalBytes.contentEquals(storeFile.readBytes()))
        } finally {
            JvmKeyStore.lock()
        }
    }
}
