package mobi.giza.compose.identity.remote

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import fr.acinq.phoenix.utils.AtomicFileWrite
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

class EncryptedHostKeySeeds(
    val iv: ByteArray,
    val ciphertext: ByteArray,
    val wrappedKeyIv: ByteArray,
    val wrappedKeyCiphertext: ByteArray,
    val authenticationTag: ByteArray,
) {
    fun decryptAndGetSeeds(): Map<HexKey, ByteArray> {
        val hmacKey = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, wrappedKeyIv, wrappedKeyCiphertext)
        require(hmacKey.size == HMAC_KEY_LENGTH) { "host key seeds HMAC key has the wrong length" }
        val expectedTag = authenticationCode(hmacKey, iv, ciphertext)
        require(tagsMatch(authenticationTag, expectedTag)) { "host key seeds authentication failed" }
        val payload = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, iv, ciphertext).decodeToString()
        val entries = json.decodeFromString<Map<String, String>>(payload)
        return entries.map { (publicKeyHex, hostKeySeedHex) ->
            require(RemoteSignerConfig.isValidPublicKey(publicKeyHex)) {
                "stored host key seed is not filed under a valid x-only public key"
            }
            require(RemoteSignerConfig.isValidHex32(hostKeySeedHex)) {
                "stored host key seed is not 32-byte lowercase hex"
            }
            publicKeyHex to hostKeySeedHex.hexToByteArray()
        }.toMap()
    }

    fun serialize(): ByteArray {
        require(iv.size == IV_LENGTH) { "cannot serialize host key seeds: payload iv not of the correct length" }
        require(wrappedKeyIv.size == IV_LENGTH) { "cannot serialize host key seeds: wrapped-key iv not of the correct length" }
        require(authenticationTag.size == TAG_LENGTH) { "cannot serialize host key seeds: tag not of the correct length" }
        val buffer = Buffer()
        buffer.writeByte(VERSION.toInt())
        buffer.write(iv)
        buffer.write(wrappedKeyIv)
        buffer.writeInt(ciphertext.size)
        buffer.writeInt(wrappedKeyCiphertext.size)
        buffer.write(ciphertext)
        buffer.write(wrappedKeyCiphertext)
        buffer.write(authenticationTag)
        return buffer.readByteArray()
    }

    override fun toString(): String = "EncryptedHostKeySeeds"

    companion object {
        const val VERSION: Byte = 1
        private const val IV_LENGTH = 16
        private const val HMAC_KEY_LENGTH = 32
        private const val HOST_KEY_SEED_LENGTH = 32
        private const val TAG_LENGTH = 32
        private const val HEADER_LENGTH = 1 + IV_LENGTH + IV_LENGTH + 4 + 4
        private val json = Json { ignoreUnknownKeys = true }

        private fun authenticationCode(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val authenticated = Buffer()
                .writeByte(VERSION.toInt())
                .write(iv)
                .write(ciphertext)
                .readByteArray()
            return Digest.sha256().hmac(key, authenticated, 64)
        }

        private fun tagsMatch(actual: ByteArray, expected: ByteArray): Boolean {
            if (actual.size != expected.size) return false
            var difference = 0
            for (index in actual.indices) {
                difference = difference or (actual[index].toInt() xor expected[index].toInt())
            }
            return difference == 0
        }

        fun deserialize(serialized: ByteArray): EncryptedHostKeySeeds {
            val stream = Buffer().write(serialized)
            val version = stream.readByte()
            require(version == VERSION) { "unhandled host key seeds file version=$version" }
            require(stream.size >= HEADER_LENGTH - 1 + TAG_LENGTH) { "host key seeds file is truncated" }
            val iv = stream.readByteArray(IV_LENGTH.toLong())
            val wrappedKeyIv = stream.readByteArray(IV_LENGTH.toLong())
            val ciphertextLength = stream.readInt()
            val wrappedKeyCiphertextLength = stream.readInt()
            require(ciphertextLength >= 0 && wrappedKeyCiphertextLength >= 0) {
                "host key seeds file has a negative ciphertext length"
            }
            require(stream.size == ciphertextLength.toLong() + wrappedKeyCiphertextLength + TAG_LENGTH) {
                "host key seeds file has inconsistent ciphertext lengths"
            }
            val ciphertext = stream.readByteArray(ciphertextLength.toLong())
            val wrappedKeyCiphertext = stream.readByteArray(wrappedKeyCiphertextLength.toLong())
            val authenticationTag = stream.readByteArray(TAG_LENGTH.toLong())
            return EncryptedHostKeySeeds(iv, ciphertext, wrappedKeyIv, wrappedKeyCiphertext, authenticationTag)
        }

        fun encrypt(seeds: Map<HexKey, ByteArray>): EncryptedHostKeySeeds {
            val entries = seeds.map { (publicKeyHex, hostKeySeed) ->
                require(RemoteSignerConfig.isValidPublicKey(publicKeyHex)) {
                    "host key seed must be filed under a valid lowercase x-only public key"
                }
                require(hostKeySeed.size == HOST_KEY_SEED_LENGTH) { "host key seed must be 32 bytes" }
                publicKeyHex to hostKeySeed.toHexKey()
            }.toMap()
            val payload = json.encodeToString(entries)
            val (iv, ciphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, payload.encodeToByteArray())
            val hmacKey = RandomInstance.bytes(HMAC_KEY_LENGTH)
            val (wrappedKeyIv, wrappedKeyCiphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, hmacKey)
            val authenticationTag = authenticationCode(hmacKey, iv, ciphertext)
            return EncryptedHostKeySeeds(iv, ciphertext, wrappedKeyIv, wrappedKeyCiphertext, authenticationTag)
        }
    }
}

object HostKeySeedStore {
    private const val FILE_NAME = "host-key-seeds.dat"
    private const val TEMPORARY_FILE_NAME = "temporary_host_key_seeds.dat"
    private val log = Logger.withTag("HostKeySeedStore")

    fun loadAndDecrypt(phoenixGlobal: PhoenixGlobal): Map<HexKey, ByteArray> =
        loadAndDecrypt(SeedManager.getDatadir(phoenixGlobal.ctx))

    fun writeToDisk(phoenixGlobal: PhoenixGlobal, seeds: Map<HexKey, ByteArray>) =
        writeToDir(SeedManager.getDatadir(phoenixGlobal.ctx), seeds)

    internal fun loadAndDecrypt(dir: Path): Map<HexKey, ByteArray> {
        val serialized = try {
            readFile(dir.resolve(FILE_NAME)) ?: return emptyMap()
        } catch (e: Exception) {
            log.e("couldn't read host key seeds file: ${e::class.simpleName}")
            throw e
        }

        return try {
            EncryptedHostKeySeeds.deserialize(serialized).decryptAndGetSeeds()
        } catch (e: Exception) {
            log.e("failed to decrypt host key seeds: ${e::class.simpleName}")
            throw e
        }
    }

    private fun readFile(file: Path): ByteArray? {
        if (!FileSystem.SYSTEM.exists(file)) return null
        val metadata = FileSystem.SYSTEM.metadataOrNull(file) ?: throw UnreadableHostKeySeeds("file is unreadable")
        if (metadata.isRegularFile != true) throw UnreadableHostKeySeeds("not a file")
        return FileSystem.SYSTEM.source(file).buffer().use { source ->
            source.readByteArray().also {
                if (it.isEmpty()) throw UnreadableHostKeySeeds("empty file")
            }
        }
    }

    internal fun writeToDir(dir: Path, seeds: Map<HexKey, ByteArray>) {
        val bytes = EncryptedHostKeySeeds.encrypt(seeds).serialize()
        AtomicFileWrite.writeVerified(
            dir = dir,
            fileName = FILE_NAME,
            temporaryFileName = TEMPORARY_FILE_NAME,
            bytes = bytes,
            check = { readBack -> readBack.contentEquals(bytes) },
            onMismatch = { WriteErrorCheckDontMatch() },
        )
    }

    class WriteErrorCheckDontMatch : RuntimeException("failed to write host key seeds to disk: temporary file does not match")
    class UnreadableHostKeySeeds(msg: String) : RuntimeException(msg)
}
