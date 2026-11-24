package mobi.giza.compose.ui.view.model

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.client.INostrClient
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip46RemoteSigner.signer.NostrSignerRemote
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.PlatformContext
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.identity.toWalletId
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SovereignRemoteLifecycleJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var phoenixGlobal: PhoenixGlobal

    @BeforeTest
    fun setUp() {
        JvmKeyStore.lock()
        JvmKeyStore.unlock("correct horse battery staple".toCharArray(), temporaryFolder.newFolder())
        phoenixGlobal = PhoenixGlobal(PlatformContext(applicationDir = temporaryFolder.newFolder()))
    }

    @AfterTest
    fun tearDown() {
        JvmKeyStore.lock()
    }

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun remoteIdentity(calls: MutableList<String>): Identity {
        val userKey = PrivateKey(ByteVector32("05".repeat(32)))
        val clientKey = PrivateKey(ByteVector32("06".repeat(32)))
        val client = Proxy.newProxyInstance(
            INostrClient::class.java.classLoader,
            arrayOf(INostrClient::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "subscribe", "unsubscribe" -> {
                    calls += method.name
                    null
                }
                "isActive" -> true
                "toString" -> "RecordingClient"
                else -> if (method.returnType == java.lang.Boolean.TYPE) false else null
            }
        } as INostrClient
        val signer = NostrSignerRemote(
            signer = NostrSignerInternal(KeyPair(privKey = clientKey.value.toByteArray())),
            remotePubkey = userKey.nostrPublicKeyHex(),
            relays = setOf(RelayUrlNormalizer.normalizeOrNull("wss://relay.example")!!),
            client = client,
            permissions = RemoteSignerPool.DEFAULT_PERMISSIONS,
            secret = null,
            clientMetadata = RemoteSignerPool.CLIENT_METADATA,
        ).apply { bindUserPubkey(userKey.nostrPublicKeyHex()) }
        val config = RemoteSignerConfig(
            userPublicKey = userKey.nostrPublicKeyHex(),
            remoteSignerPublicKey = userKey.nostrPublicKeyHex(),
            relays = listOf("wss://relay.example"),
            clientPrivateKey = clientKey,
            hostKeySeed = ByteArray(32) { 0x07 },
        )
        return Identity.remoteSigner(
            id = userKey.publicKey().xOnly().toWalletId(),
            config = config,
            signer = signer,
            userPrefs = UserPrefs(prefsStore("user")),
            internalPrefs = InternalPrefs(prefsStore("internal")),
        )
    }

    @Test
    fun `recreation and clearing close old subscriptions without opening duplicates`() {
        val firstCalls = mutableListOf<String>()
        val identity = remoteIdentity(firstCalls)
        firstCalls.clear()
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val store = ViewModelStore()
        val first = SovereignWalletViewModel(phoenixGlobal, activeIdentity)
        store.put("first", first)

        first.setActiveIdentity(identity)
        assertEquals(listOf("subscribe"), firstCalls)

        val recreated = SovereignWalletViewModel(phoenixGlobal, activeIdentity)
        assertEquals(listOf("subscribe", "unsubscribe"), firstCalls)
        assertNull(activeIdentity.value)

        val recreatedCalls = mutableListOf<String>()
        val recreatedIdentity = remoteIdentity(recreatedCalls)
        recreatedCalls.clear()
        recreated.setActiveIdentity(recreatedIdentity)
        store.put("recreated", recreated)
        assertEquals(listOf("subscribe"), recreatedCalls)

        store.clear()
        assertEquals(listOf("subscribe", "unsubscribe"), firstCalls)
        assertEquals(listOf("subscribe", "unsubscribe"), recreatedCalls)
        assertNull(activeIdentity.value)
    }
}
