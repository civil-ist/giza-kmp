package mobi.giza.compose.identity.remote

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import fr.acinq.phoenix.utils.AtomicFileWrite
import fr.acinq.phoenix.utils.extensions.DecryptionFailure
import fr.acinq.phoenix.utils.extensions.classifyDecryptionFailure
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

/** Transport backing an external Nostr signer identity. */
enum class RemoteSignerKind {
    /** Remote NIP-46 Nostr Connect signer over kind:24133 bunker relays (`bunker://` or QR). */
    NIP46,
    /** Same-device Android NIP-55 signer app (e.g., Amber) over ContentResolver / Intents. */
    NIP55,
}

/**
 * Everything this device needs to talk to an external Nostr signer (NIP-46 remote bunker or
 * Android NIP-55 signer app such as Amber) for one Nostr identity, plus its device-local
 * [hostKeySeed] for ChillDKG, NIP-4E inbox DKG, and confederation host keys.
 *
 * Separating transport credentials ([clientPrivateKey] / [signerPackageName]) from [hostKeySeed]
 * lets a user restore their explicit host-key backup after re-pairing or switching signer
 * transport. Without that backup, a fresh pairing is a new host identity by design.
 */
data class RemoteSignerConfig(
    /** The user's actual Nostr x-only public key (64 lowercase hex), returned by `get_public_key`. */
    val userPublicKey: HexKey,
    /** The remote signer's pubkey (64 lowercase hex), which may differ from [userPublicKey] for NIP-46. */
    val remoteSignerPublicKey: HexKey = userPublicKey,
    /** Bunker relay URLs used to exchange kind:24133 RPC events (required for [RemoteSignerKind.NIP46]). */
    val relays: List<String> = emptyList(),
    /** Ephemeral/local client keypair used for NIP-46 kind:24133 RPC (null for [RemoteSignerKind.NIP55]). */
    val clientPrivateKey: PrivateKey? = null,
    /** 32-byte device-local secret used to derive ChillDKG / Inbox / Confederation host keys. */
    val hostKeySeed: ByteArray,
    /** Optional pairing secret from a `bunker://` URI or `nostrconnect://` handshake. */
    val secret: String? = null,
    /** Signer transport kind; defaults to [RemoteSignerKind.NIP46] for backward compatibility. */
    val signerKind: RemoteSignerKind = RemoteSignerKind.NIP46,
    /** Android package name of the installed NIP-55 signer app (required for [RemoteSignerKind.NIP55]). */
    val signerPackageName: String? = null,
) {
    init {
        require(isValidPublicKey(userPublicKey)) { "userPublicKey must be a valid lowercase secp256k1 x-only public key" }
        require(hostKeySeed.size == 32) { "hostKeySeed must be 32 bytes" }
        when (signerKind) {
            RemoteSignerKind.NIP46 -> {
                require(isValidPublicKey(remoteSignerPublicKey)) { "remoteSignerPublicKey must be a valid lowercase secp256k1 x-only public key" }
                require(relays.isNotEmpty()) { "NIP-46 remote signer must have at least one relay" }
                require(clientPrivateKey != null && clientPrivateKey.isValid()) { "clientPrivateKey must be a valid secp256k1 private key" }
                require(signerPackageName == null) { "NIP-46 remote signer must not carry a NIP-55 package name" }
            }
            RemoteSignerKind.NIP55 -> {
                require(!signerPackageName.isNullOrBlank()) { "NIP-55 external signer requires a non-blank Android package name" }
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteSignerConfig) return false
        return userPublicKey == other.userPublicKey &&
            remoteSignerPublicKey == other.remoteSignerPublicKey &&
            relays == other.relays &&
            clientPrivateKey == other.clientPrivateKey &&
            hostKeySeed.contentEquals(other.hostKeySeed) &&
            secret == other.secret &&
            signerKind == other.signerKind &&
            signerPackageName == other.signerPackageName
    }

    override fun hashCode(): Int {
        var result = userPublicKey.hashCode()
        result = 31 * result + remoteSignerPublicKey.hashCode()
        result = 31 * result + relays.hashCode()
        result = 31 * result + (clientPrivateKey?.hashCode() ?: 0)
        result = 31 * result + hostKeySeed.contentHashCode()
        result = 31 * result + (secret?.hashCode() ?: 0)
        result = 31 * result + signerKind.hashCode()
        result = 31 * result + (signerPackageName?.hashCode() ?: 0)
        return result
    }

    /** Secrets must never reach a log. */
    override fun toString(): String = when (signerKind) {
        RemoteSignerKind.NIP46 ->
            "RemoteSignerConfig(kind=NIP46, user=$userPublicKey, remote=$remoteSignerPublicKey, relays=${relays.size}, keys=<redacted>)"
        RemoteSignerKind.NIP55 ->
            "RemoteSignerConfig(kind=NIP55, user=$userPublicKey, package=$signerPackageName, keys=<redacted>)"
    }

    companion object {
        fun nip55(
            userPublicKey: HexKey,
            signerPackageName: String,
            hostKeySeed: ByteArray,
        ): RemoteSignerConfig = RemoteSignerConfig(
            userPublicKey = userPublicKey.lowercase(),
            remoteSignerPublicKey = userPublicKey.lowercase(),
            relays = emptyList(),
            clientPrivateKey = null,
            hostKeySeed = hostKeySeed,
            secret = null,
            signerKind = RemoteSignerKind.NIP55,
            signerPackageName = signerPackageName.trim(),
        )

        internal fun isValidHex32(hex: String): Boolean =
            hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }

        internal fun isValidPublicKey(hex: String): Boolean =
            isValidHex32(hex) && runCatching {
                XonlyPublicKey(ByteVector32(hex)).publicKey.isValid()
            }.getOrDefault(false)
    }
}

/**
 * Encrypted and authenticated at-rest envelope for `remote-signers.dat`:
 *
 * ```
 * byte 0                  VERSION = 2
 * bytes 1..16             payload IV
 * bytes 17..32            wrapped-HMAC-key IV
 * bytes 33..36            payload ciphertext length
 * bytes 37..40            wrapped-HMAC-key ciphertext length
 * bytes 41..              payload ciphertext, wrapped-key ciphertext, 32-byte HMAC tag
 * ```
 *
 * The raw HMAC-SHA256 tag covers VERSION, payload IV and payload ciphertext. A legacy v1
 * file is migrated once; a marker then rejects any later unauthenticated downgrade.
 */
class EncryptedRemoteSigners(
    val iv: ByteArray,
    val ciphertext: ByteArray,
    val wrappedKeyIv: ByteArray,
    val wrappedKeyCiphertext: ByteArray,
    val authenticationTag: ByteArray,
    val version: Byte = VERSION,
) {

    fun decryptAndGetConfigs(): Map<HexKey, RemoteSignerConfig> {
        if (version == VERSION) {
            val hmacKey = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, wrappedKeyIv, wrappedKeyCiphertext)
            require(hmacKey.size == HMAC_KEY_LENGTH) { "remote signers HMAC key has the wrong length" }
            val expectedTag = authenticationCode(hmacKey, iv, ciphertext)
            require(tagsMatch(authenticationTag, expectedTag)) { "remote signers authentication failed" }
        }
        val payload = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, iv, ciphertext).decodeToString()
        val entries = json.decodeFromString<Map<String, Entry>>(payload)
        return entries.map { (publicKeyHex, entry) ->
            require(RemoteSignerConfig.isValidPublicKey(publicKeyHex)) {
                "stored remote signer is not filed under a valid x-only public key"
            }
            require(RemoteSignerConfig.isValidHex32(entry.hostKeySeed)) {
                "stored hostKeySeed is not 32-byte lowercase hex"
            }
            val kind = runCatching { RemoteSignerKind.valueOf(entry.signerKind) }
                .getOrElse { throw IllegalArgumentException("unknown remote signer kind=${entry.signerKind}") }
            when (kind) {
                RemoteSignerKind.NIP46 -> {
                    val remotePub = entry.remoteSignerPublicKey
                        ?: throw IllegalArgumentException("stored NIP-46 signer missing remoteSignerPublicKey")
                    require(RemoteSignerConfig.isValidPublicKey(remotePub)) {
                        "stored remoteSignerPublicKey is not a valid x-only public key"
                    }
                    val normalizedRelays = entry.relays
                        .map { it.trim() }
                        .filter { RelayUrlNormalizer.normalizeOrNull(it) != null }
                        .distinct()
                    require(normalizedRelays.isNotEmpty()) { "stored remote signer has no valid relays" }
                    val clientKeyHex = entry.clientPrivateKey
                        ?: throw IllegalArgumentException("stored NIP-46 signer missing clientPrivateKey")
                    val clientKey = PrivateKey.fromHex(clientKeyHex)
                    require(clientKey.isValid()) { "stored NIP-46 client key is not a valid secp256k1 secret" }
                    publicKeyHex to RemoteSignerConfig(
                        userPublicKey = publicKeyHex,
                        remoteSignerPublicKey = remotePub,
                        relays = normalizedRelays,
                        clientPrivateKey = clientKey,
                        hostKeySeed = entry.hostKeySeed.hexToByteArray(),
                        secret = entry.secret,
                        signerKind = RemoteSignerKind.NIP46,
                        signerPackageName = null,
                    )
                }
                RemoteSignerKind.NIP55 -> {
                    val pkg = entry.signerPackageName?.trim()
                    require(!pkg.isNullOrEmpty()) { "stored NIP-55 signer missing signerPackageName" }
                    publicKeyHex to RemoteSignerConfig.nip55(
                        userPublicKey = publicKeyHex,
                        signerPackageName = pkg,
                        hostKeySeed = entry.hostKeySeed.hexToByteArray(),
                    )
                }
            }
        }.toMap()
    }

    fun serialize(): ByteArray {
        require(iv.size == IV_LENGTH) { "cannot serialize remote signers: payload iv not of the correct length" }
        val buffer = Buffer()
        buffer.writeByte(version.toInt())
        buffer.write(iv)
        if (version == LEGACY_VERSION) {
            buffer.write(ciphertext)
            return buffer.readByteArray()
        }
        require(version == VERSION) { "cannot serialize unknown remote signers version=$version" }
        require(wrappedKeyIv.size == IV_LENGTH) { "cannot serialize remote signers: wrapped-key iv not of the correct length" }
        require(authenticationTag.size == TAG_LENGTH) { "cannot serialize remote signers: tag not of the correct length" }
        buffer.write(wrappedKeyIv)
        buffer.writeInt(ciphertext.size)
        buffer.writeInt(wrappedKeyCiphertext.size)
        buffer.write(ciphertext)
        buffer.write(wrappedKeyCiphertext)
        buffer.write(authenticationTag)
        return buffer.readByteArray()
    }

    override fun toString(): String = "EncryptedRemoteSigners"

    @Serializable
    private data class Entry(
        val remoteSignerPublicKey: String? = null,
        val relays: List<String> = emptyList(),
        val clientPrivateKey: String? = null,
        val hostKeySeed: String,
        val secret: String? = null,
        val signerKind: String = RemoteSignerKind.NIP46.name,
        val signerPackageName: String? = null,
    )

    companion object {
        const val VERSION: Byte = 2
        const val LEGACY_VERSION: Byte = 1
        private const val IV_LENGTH = 16
        private const val HMAC_KEY_LENGTH = 32
        private const val TAG_LENGTH = 32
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

        fun deserialize(serialized: ByteArray): EncryptedRemoteSigners {
            val stream = Buffer().write(serialized)
            val version = stream.readByte()
            require(version == VERSION || version == LEGACY_VERSION) { "unhandled remote signers file version=$version" }
            require(stream.size >= IV_LENGTH) { "remote signers file is truncated" }
            val iv = stream.readByteArray(IV_LENGTH.toLong())
            if (version == LEGACY_VERSION) {
                return EncryptedRemoteSigners(
                    iv = iv,
                    ciphertext = stream.readByteArray(),
                    wrappedKeyIv = ByteArray(0),
                    wrappedKeyCiphertext = ByteArray(0),
                    authenticationTag = ByteArray(0),
                    version = LEGACY_VERSION,
                )
            }
            require(stream.size >= IV_LENGTH + 4 + 4 + TAG_LENGTH) { "remote signers file is truncated" }
            val wrappedKeyIv = stream.readByteArray(IV_LENGTH.toLong())
            val ciphertextLength = stream.readInt()
            val wrappedKeyCiphertextLength = stream.readInt()
            require(ciphertextLength >= 0 && wrappedKeyCiphertextLength >= 0) {
                "remote signers file has a negative ciphertext length"
            }
            require(stream.size == ciphertextLength.toLong() + wrappedKeyCiphertextLength + TAG_LENGTH) {
                "remote signers file has inconsistent ciphertext lengths"
            }
            val ciphertext = stream.readByteArray(ciphertextLength.toLong())
            val wrappedKeyCiphertext = stream.readByteArray(wrappedKeyCiphertextLength.toLong())
            val authenticationTag = stream.readByteArray(TAG_LENGTH.toLong())
            return EncryptedRemoteSigners(iv, ciphertext, wrappedKeyIv, wrappedKeyCiphertext, authenticationTag)
        }

        fun encrypt(configs: Map<HexKey, RemoteSignerConfig>): EncryptedRemoteSigners {
            val entries = configs.mapValues { (_, config) ->
                Entry(
                    remoteSignerPublicKey = config.remoteSignerPublicKey,
                    relays = config.relays,
                    clientPrivateKey = config.clientPrivateKey?.value?.toHex(),
                    hostKeySeed = config.hostKeySeed.toHexKey(),
                    secret = config.secret,
                    signerKind = config.signerKind.name,
                    signerPackageName = config.signerPackageName,
                )
            }
            val payload = json.encodeToString(entries)
            val (iv, ciphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, payload.encodeToByteArray())
            val hmacKey = RandomInstance.bytes(HMAC_KEY_LENGTH)
            val (wrappedKeyIv, wrappedKeyCiphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, hmacKey)
            val authenticationTag = authenticationCode(hmacKey, iv, ciphertext)
            return EncryptedRemoteSigners(iv, ciphertext, wrappedKeyIv, wrappedKeyCiphertext, authenticationTag)
        }
    }
}

sealed class DecryptRemoteSignersResult {
    data class Success(val configs: Map<HexKey, RemoteSignerConfig>) : DecryptRemoteSignersResult()

    sealed class Failure : DecryptRemoteSignersResult() {
        data object FileNotFound : Failure()
        data object FileUnreadable : Failure()
        data object SerializationError : Failure()
        data class KeyStoreFailure(val cause: Throwable) : Failure()
        data class DecryptionError(val cause: Throwable) : Failure()
    }
}

/**
 * Reads and writes `remote-signers.dat` beside `nostr-credentials.dat` in
 * [SeedManager.getDatadir], using the same keystore key and verified atomic move.
 */
object RemoteSignerStore {
    private const val FILE_NAME = "remote-signers.dat"
    private const val TEMPORARY_FILE_NAME = "temporary_remote_signers.dat"
    private const val MIGRATION_MARKER_FILE_NAME = "remote-signers-v2.migrated"
    private val log = Logger.withTag("RemoteSignerStore")

    fun loadAndDecrypt(phoenixGlobal: PhoenixGlobal): DecryptRemoteSignersResult =
        loadAndDecrypt(SeedManager.getDatadir(phoenixGlobal.ctx))

    fun loadAndDecryptOrNull(phoenixGlobal: PhoenixGlobal): Map<HexKey, RemoteSignerConfig>? =
        when (val result = loadAndDecrypt(phoenixGlobal)) {
            is DecryptRemoteSignersResult.Success -> result.configs
            is DecryptRemoteSignersResult.Failure.FileNotFound -> emptyMap()
            is DecryptRemoteSignersResult.Failure -> null
        }

    fun writeToDisk(phoenixGlobal: PhoenixGlobal, encrypted: EncryptedRemoteSigners) =
        writeToDir(SeedManager.getDatadir(phoenixGlobal.ctx), encrypted)

    internal fun loadAndDecrypt(dir: Path): DecryptRemoteSignersResult {
        val serialized = try {
            readFile(dir.resolve(FILE_NAME)) ?: return DecryptRemoteSignersResult.Failure.FileNotFound
        } catch (e: Exception) {
            log.e("couldn't read remote signers file", e)
            return DecryptRemoteSignersResult.Failure.FileUnreadable
        }

        return try {
            val encrypted = EncryptedRemoteSigners.deserialize(serialized)
            if (encrypted.version == EncryptedRemoteSigners.LEGACY_VERSION &&
                FileSystem.SYSTEM.exists(dir.resolve(MIGRATION_MARKER_FILE_NAME))
            ) {
                throw UnreadableRemoteSigners("unauthenticated remote signers downgrade")
            }
            val configs = encrypted.decryptAndGetConfigs()
            if (encrypted.version == EncryptedRemoteSigners.LEGACY_VERSION) {
                // Migrate once, then reject any later unauthenticated v1 downgrade. The host
                // seed and transport config survive the upgrade instead of stranding the profile.
                writeToDir(dir, EncryptedRemoteSigners.encrypt(configs))
            } else {
                // Also repairs a crash or failed write between the v2 move and marker creation.
                markMigrated(dir)
            }
            DecryptRemoteSignersResult.Success(configs)
        } catch (e: Exception) {
            when (classifyDecryptionFailure(e)) {
                DecryptionFailure.Serialization -> {
                    log.e("failed to deserialize remote signers: ${e::class.simpleName}")
                    DecryptRemoteSignersResult.Failure.SerializationError
                }
                DecryptionFailure.KeyStore -> {
                    log.e("failed to decrypt remote signers (keystore)", e)
                    DecryptRemoteSignersResult.Failure.KeyStoreFailure(e)
                }
                DecryptionFailure.Other -> {
                    log.e("failed to decrypt remote signers", e)
                    DecryptRemoteSignersResult.Failure.DecryptionError(e)
                }
            }
        }
    }

    private fun readFile(file: Path): ByteArray? {
        if (!FileSystem.SYSTEM.exists(file)) return null
        val metadata = FileSystem.SYSTEM.metadataOrNull(file) ?: throw UnreadableRemoteSigners("file is unreadable")
        if (metadata.isRegularFile != true) throw UnreadableRemoteSigners("not a file")
        return FileSystem.SYSTEM.source(file).buffer().use { source ->
            source.readByteArray().also {
                if (it.isEmpty()) throw UnreadableRemoteSigners("empty file")
            }
        }
    }

    private fun markMigrated(dir: Path) {
        val marker = dir.resolve(MIGRATION_MARKER_FILE_NAME)
        if (!FileSystem.SYSTEM.exists(marker)) {
            FileSystem.SYSTEM.sink(marker).buffer().use { it.writeUtf8("2\n") }
        }
    }

    internal fun writeToDir(dir: Path, encrypted: EncryptedRemoteSigners) {
        val bytes = encrypted.serialize()
        AtomicFileWrite.writeVerified(
            dir = dir,
            fileName = FILE_NAME,
            temporaryFileName = TEMPORARY_FILE_NAME,
            bytes = bytes,
            check = { readBack -> readBack.contentEquals(bytes) },
            onMismatch = { WriteErrorCheckDontMatch() },
        )
        markMigrated(dir)
    }

    class WriteErrorCheckDontMatch : RuntimeException("failed to write remote signers to disk: temporary file does not match")
    class UnreadableRemoteSigners(msg: String) : RuntimeException(msg)
}
