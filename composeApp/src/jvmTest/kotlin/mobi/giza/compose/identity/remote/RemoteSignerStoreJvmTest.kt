package mobi.giza.compose.identity.remote

import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.PlatformContext
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * Encrypted round-trip, validation, and redaction invariants for `remote-signers.dat`.
 */
class RemoteSignerStoreJvmTest {

    private lateinit var storeDir: File
    private lateinit var appDir: File
    private lateinit var phoenixGlobal: PhoenixGlobal

    @BeforeTest
    fun setUp() {
        storeDir = Files.createTempDirectory("giza-remote-signer-store").toFile()
        appDir = Files.createTempDirectory("giza-remote-signer-app").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("correct horse battery staple".toCharArray(), storeDir)
        phoenixGlobal = PhoenixGlobal(PlatformContext(applicationDir = appDir))
    }

    @AfterTest
    fun tearDown() {
        JvmKeyStore.lock()
        storeDir.deleteRecursively()
        appDir.deleteRecursively()
    }

    private fun sampleConfig(secret: String? = "CaseSensitiveSecret42"): RemoteSignerConfig {
        val userKey = PrivateKey(RandomInstance.bytes(32))
        val remoteKey = PrivateKey(RandomInstance.bytes(32))
        val clientKey = PrivateKey(RandomInstance.bytes(32))
        return RemoteSignerConfig(
            userPublicKey = userKey.nostrPublicKeyHex(),
            remoteSignerPublicKey = remoteKey.nostrPublicKeyHex(),
            relays = listOf("wss://relay.twentyone.ist", "wss://relay.nsec.app"),
            clientPrivateKey = clientKey,
            hostKeySeed = RandomInstance.bytes(32),
            secret = secret,
        )
    }

    @Test
    fun `missing file reports FileNotFound and loadAndDecryptOrNull returns empty map`() {
        assertIs<DecryptRemoteSignersResult.Failure.FileNotFound>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))
        assertEquals(emptyMap(), RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal))
    }

    @Test
    fun `encrypted round-trip preserves all config fields including hostKeySeed and case-sensitive secret`() {
        val first = sampleConfig(secret = "MySecretAbC123")
        val second = sampleConfig(secret = null)
        val input = mapOf(
            first.userPublicKey to first,
            second.userPublicKey to second,
        )

        RemoteSignerStore.writeToDisk(phoenixGlobal, EncryptedRemoteSigners.encrypt(input))
        val result = assertIs<DecryptRemoteSignersResult.Success>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))

        assertEquals(input, result.configs)
    }

    @Test
    fun `toString never exposes clientPrivateKey, hostKeySeed, or pairing secret`() {
        val config = sampleConfig(secret = "SuperSecretToken999")
        val rendered = config.toString()

        assertFalse(rendered.contains(config.clientPrivateKey.value.toHex(), ignoreCase = true))
        assertFalse(rendered.contains(config.hostKeySeed.joinToString("") { "%02x".format(it) }, ignoreCase = true))
        assertFalse(rendered.contains("SuperSecretToken999"))
    }

    @Test
    fun `config rejects invalid keys, empty relays, and malformed hex`() {
        val valid = sampleConfig()
        assertFailsWith<IllegalArgumentException> {
            valid.copy(userPublicKey = "not-hex")
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(remoteSignerPublicKey = "1234")
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(relays = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(hostKeySeed = ByteArray(16))
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(clientPrivateKey = PrivateKey(ByteVector32.Zeroes))
        }
    }
}
