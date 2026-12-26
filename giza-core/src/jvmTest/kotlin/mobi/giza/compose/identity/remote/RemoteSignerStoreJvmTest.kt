package mobi.giza.compose.identity.remote

import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.utils.PlatformContext
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import okio.FileSystem
import okio.SYSTEM
import okio.buffer
import okio.use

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

    private fun ByteArray.flipFirstBit() = clone().also { it[0] = (it[0].toInt() xor 1).toByte() }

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

        val encrypted = EncryptedRemoteSigners.encrypt(input)
        assertEquals(EncryptedRemoteSigners.VERSION, encrypted.serialize()[0])
        RemoteSignerStore.writeToDisk(phoenixGlobal, encrypted)
        val result = assertIs<DecryptRemoteSignersResult.Success>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))

        assertEquals(input, result.configs)
    }

    @Test
    fun `version 1 migrates once and a later downgrade is rejected`() {
        val config = sampleConfig()
        val modern = EncryptedRemoteSigners.encrypt(mapOf(config.userPublicKey to config))
        val legacy = EncryptedRemoteSigners(
            modern.iv,
            modern.ciphertext,
            ByteArray(0),
            ByteArray(0),
            ByteArray(0),
            EncryptedRemoteSigners.LEGACY_VERSION,
        )
        val dir = SeedManager.getDatadir(phoenixGlobal.ctx)
        FileSystem.SYSTEM.createDirectories(dir)
        FileSystem.SYSTEM.sink(dir.resolve("remote-signers.dat")).buffer().use { it.write(legacy.serialize()) }

        val migrated = assertIs<DecryptRemoteSignersResult.Success>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))
        assertEquals(mapOf(config.userPublicKey to config), migrated.configs)
        val upgraded = FileSystem.SYSTEM.source(dir.resolve("remote-signers.dat")).buffer().use { it.readByteArray() }
        assertEquals(EncryptedRemoteSigners.VERSION, upgraded[0])

        // A crash-missing marker is repaired from authenticated v2 before v1 is allowed again.
        FileSystem.SYSTEM.delete(dir.resolve("remote-signers-v2.migrated"))
        assertIs<DecryptRemoteSignersResult.Success>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))
        assertEquals(true, FileSystem.SYSTEM.exists(dir.resolve("remote-signers-v2.migrated")))

        // Reintroducing v1 after the migration marker is an unauthenticated downgrade.
        FileSystem.SYSTEM.sink(dir.resolve("remote-signers.dat")).buffer().use { it.write(legacy.serialize()) }
        assertIs<DecryptRemoteSignersResult.Failure>(RemoteSignerStore.loadAndDecrypt(phoenixGlobal))
    }

    @Test
    fun `payload ciphertext tampering fails authentication before decryption`() {
        val encrypted = EncryptedRemoteSigners.encrypt(mapOf(sampleConfig().let { it.userPublicKey to it }))
        val tampered = EncryptedRemoteSigners(
            encrypted.iv,
            encrypted.ciphertext.flipFirstBit(),
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag,
        )

        val error = assertFailsWith<IllegalArgumentException> { tampered.decryptAndGetConfigs() }

        assertEquals("remote signers authentication failed", error.message)
    }

    @Test
    fun `authentication tag tampering is rejected`() {
        val encrypted = EncryptedRemoteSigners.encrypt(mapOf(sampleConfig().let { it.userPublicKey to it }))
        val tampered = EncryptedRemoteSigners(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag.flipFirstBit(),
        )

        val error = assertFailsWith<IllegalArgumentException> { tampered.decryptAndGetConfigs() }

        assertEquals("remote signers authentication failed", error.message)
    }

    @Test
    fun `wrapped key tampering is rejected`() {
        val encrypted = EncryptedRemoteSigners.encrypt(mapOf(sampleConfig().let { it.userPublicKey to it }))
        val tamperedCiphertext = EncryptedRemoteSigners(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext.flipFirstBit(),
            encrypted.authenticationTag,
        )
        val tamperedIv = EncryptedRemoteSigners(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv.flipFirstBit(),
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag,
        )

        assertFails { tamperedCiphertext.decryptAndGetConfigs() }
        assertFails { tamperedIv.decryptAndGetConfigs() }
    }

    @Test
    fun `toString never exposes clientPrivateKey, hostKeySeed, or pairing secret`() {
        val config = sampleConfig(secret = "SuperSecretToken999")
        val rendered = config.toString()

        val clientPriv = requireNotNull(config.clientPrivateKey)
        assertFalse(rendered.contains(clientPriv.value.toHex(), ignoreCase = true))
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
        val offCurve = "07".padStart(64, '0')
        assertFalse(RemoteSignerConfig.isValidPublicKey(offCurve))
        assertFailsWith<IllegalArgumentException> {
            valid.copy(userPublicKey = offCurve)
        }
        assertFailsWith<IllegalArgumentException> {
            valid.copy(remoteSignerPublicKey = offCurve)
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
