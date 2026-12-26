package mobi.giza.compose.identity.remote

import com.vitorpamplona.crypto.random.RandomInstance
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import okio.Path.Companion.toPath

class HostKeySeedStoreJvmTest {

    private lateinit var storeDir: File
    private lateinit var appDir: File
    private lateinit var phoenixGlobal: PhoenixGlobal

    @BeforeTest
    fun setUp() {
        storeDir = Files.createTempDirectory("giza-host-key-seed-store").toFile()
        appDir = Files.createTempDirectory("giza-host-key-seed-app").toFile()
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

    private fun sampleSeeds(count: Int = 1): Map<String, ByteArray> =
        List(count) { PrivateKey(RandomInstance.bytes(32)).nostrPublicKeyHex() to RandomInstance.bytes(32) }.toMap()

    private fun ByteArray.flipFirstBit() = clone().also { it[0] = (it[0].toInt() xor 1).toByte() }

    private fun assertSeedsEquals(expected: Map<String, ByteArray>, actual: Map<String, ByteArray>) {
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (publicKey, seed) -> assertContentEquals(seed, actual[publicKey]) }
    }

    @Test
    fun `absent file returns an empty map`() {
        assertEquals(emptyMap(), HostKeySeedStore.loadAndDecrypt(phoenixGlobal))
        assertEquals(emptyMap(), HostKeySeedStore.loadAndDecrypt(storeDir.absolutePath.toPath()))
    }

    @Test
    fun `encrypted round-trip preserves multiple seeds`() {
        val input = sampleSeeds(3)

        HostKeySeedStore.writeToDisk(phoenixGlobal, input)
        val restored = HostKeySeedStore.loadAndDecrypt(phoenixGlobal)

        assertSeedsEquals(input, restored)
    }

    @Test
    fun `corrupted version is rejected by store loading`() {
        val serialized = EncryptedHostKeySeeds.encrypt(sampleSeeds()).serialize()
        serialized[0] = (EncryptedHostKeySeeds.VERSION + 1).toByte()
        File(storeDir, "host-key-seeds.dat").writeBytes(serialized)

        val error = assertFailsWith<IllegalArgumentException> {
            HostKeySeedStore.loadAndDecrypt(storeDir.absolutePath.toPath())
        }

        assertEquals("unhandled host key seeds file version=2", error.message)
    }

    @Test
    fun `payload ciphertext tampering fails authentication before decryption`() {
        val encrypted = EncryptedHostKeySeeds.encrypt(sampleSeeds())
        val tampered = EncryptedHostKeySeeds(
            encrypted.iv,
            encrypted.ciphertext.flipFirstBit(),
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag,
        )

        val error = assertFailsWith<IllegalArgumentException> { tampered.decryptAndGetSeeds() }

        assertEquals("host key seeds authentication failed", error.message)
    }

    @Test
    fun `authentication tag tampering is rejected`() {
        val encrypted = EncryptedHostKeySeeds.encrypt(sampleSeeds())
        val tampered = EncryptedHostKeySeeds(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag.flipFirstBit(),
        )

        val error = assertFailsWith<IllegalArgumentException> { tampered.decryptAndGetSeeds() }

        assertEquals("host key seeds authentication failed", error.message)
    }

    @Test
    fun `wrapped HMAC key tampering is rejected`() {
        val encrypted = EncryptedHostKeySeeds.encrypt(sampleSeeds())
        val tamperedCiphertext = EncryptedHostKeySeeds(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv,
            encrypted.wrappedKeyCiphertext.flipFirstBit(),
            encrypted.authenticationTag,
        )
        val tamperedIv = EncryptedHostKeySeeds(
            encrypted.iv,
            encrypted.ciphertext,
            encrypted.wrappedKeyIv.flipFirstBit(),
            encrypted.wrappedKeyCiphertext,
            encrypted.authenticationTag,
        )

        assertFails { tamperedCiphertext.decryptAndGetSeeds() }
        assertFails { tamperedIv.decryptAndGetSeeds() }
    }

    @Test
    fun `invalid public keys and seed lengths are rejected`() {
        val validPublicKey = sampleSeeds().keys.single()
        val validSeed = RandomInstance.bytes(32)

        assertFailsWith<IllegalArgumentException> {
            EncryptedHostKeySeeds.encrypt(mapOf("not-a-public-key" to validSeed))
        }
        listOf(0, 1, 16, 31, 33, 64).forEach { size ->
            assertFailsWith<IllegalArgumentException> {
                EncryptedHostKeySeeds.encrypt(mapOf(validPublicKey to ByteArray(size)))
            }
        }
    }
}
