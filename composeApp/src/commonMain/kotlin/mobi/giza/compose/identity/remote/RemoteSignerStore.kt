package mobi.giza.compose.identity.remote

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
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

/**
 * Everything this device needs to talk to a NIP-46 remote signer (such as Amber) for one
 * Nostr identity, plus its device-local [hostKeySeed] for ChillDKG, NIP-4E inbox DKG, and
 * confederation host keys.
 *
 * Separating [clientPrivateKey] (the NIP-46 transport key) from [hostKeySeed] ensures that
 * re-pairing or rotating the bunker connection never invalidates existing threshold-group
 * host keys.
 */
data class RemoteSignerConfig(
    /** The user's actual Nostr x-only public key (64 lowercase hex), returned by `get_public_key`. */
    val userPublicKey: HexKey,
    /** The remote signer's pubkey (64 lowercase hex), which may differ from [userPublicKey]. */
    val remoteSignerPublicKey: HexKey,
    /** Bunker relay URLs used to exchange kind:24133 RPC events with the remote signer. */
    val relays: List<String>,
    /** Ephemeral/local client keypair used to encrypt and sign kind:24133 RPC requests. */
    val clientPrivateKey: PrivateKey,
    /** 32-byte device-local secret used to derive ChillDKG / Inbox / Confederation host keys. */
    val hostKeySeed: ByteArray,
    /** Optional pairing secret from a `bunker://` URI or `nostrconnect://` handshake. */
    val secret: String? = null,
) {
    init {
        require(isValidHex32(userPublicKey)) { "userPublicKey must be 64 lowercase hex chars" }
        require(isValidHex32(remoteSignerPublicKey)) { "remoteSignerPublicKey must be 64 lowercase hex chars" }
        require(relays.isNotEmpty()) { "remote signer must have at least one relay" }
        require(clientPrivateKey.isValid()) { "clientPrivateKey must be a valid secp256k1 private key" }
        require(hostKeySeed.size == 32) { "hostKeySeed must be 32 bytes" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteSignerConfig) return false
        return userPublicKey == other.userPublicKey &&
            remoteSignerPublicKey == other.remoteSignerPublicKey &&
            relays == other.relays &&
            clientPrivateKey == other.clientPrivateKey &&
            hostKeySeed.contentEquals(other.hostKeySeed) &&
            secret == other.secret
    }

    override fun hashCode(): Int {
        var result = userPublicKey.hashCode()
        result = 31 * result + remoteSignerPublicKey.hashCode()
        result = 31 * result + relays.hashCode()
        result = 31 * result + clientPrivateKey.hashCode()
        result = 31 * result + hostKeySeed.contentHashCode()
        result = 31 * result + (secret?.hashCode() ?: 0)
        return result
    }

    /** Secrets must never reach a log. */
    override fun toString(): String =
        "RemoteSignerConfig(user=$userPublicKey, remote=$remoteSignerPublicKey, relays=${relays.size}, keys=<redacted>)"

    companion object {
        internal fun isValidHex32(hex: String): Boolean =
            hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

/**
 * Encrypted at-rest envelope for `remote-signers.dat`, matching `EncryptedNostrCredentials`:
 *
 * ```
 * byte 0        VERSION = 1
 * bytes 1..16   iv
 * bytes 17..    AES ciphertext under KeyStoreNames.KEY_NO_AUTH
 * ```
 *
 * Kept as a sibling file rather than extending `nostr-credentials.dat` inside the
 * `lightning-kmp-app` submodule so that older builds keep reading `nostr-credentials.dat`
 * untouched and the NIP-46 feature stays self-contained in `composeApp`.
 */
class EncryptedRemoteSigners(val iv: ByteArray, val ciphertext: ByteArray) {

    fun decryptAndGetConfigs(): Map<HexKey, RemoteSignerConfig> {
        val payload = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, iv, ciphertext).decodeToString()
        val entries = json.decodeFromString<Map<String, Entry>>(payload)
        return entries.map { (publicKeyHex, entry) ->
            require(RemoteSignerConfig.isValidHex32(publicKeyHex)) {
                "stored remote signer is not filed under an x-only public key"
            }
            require(XonlyPublicKey(ByteVector32(publicKeyHex)).publicKey.isValid()) {
                "stored remote signer user public key is not a point on the curve"
            }
            require(RemoteSignerConfig.isValidHex32(entry.remoteSignerPublicKey)) {
                "stored remoteSignerPublicKey is not an x-only public key"
            }
            require(XonlyPublicKey(ByteVector32(entry.remoteSignerPublicKey)).publicKey.isValid()) {
                "stored remoteSignerPublicKey is not a point on the curve"
            }
            val normalizedRelays = entry.relays
                .map { it.trim() }
                .filter { RelayUrlNormalizer.normalizeOrNull(it) != null }
                .distinct()
            require(normalizedRelays.isNotEmpty()) { "stored remote signer has no valid relays" }
            val clientKey = PrivateKey.fromHex(entry.clientPrivateKey)
            require(clientKey.isValid()) { "stored NIP-46 client key is not a valid secp256k1 secret" }
            require(RemoteSignerConfig.isValidHex32(entry.hostKeySeed)) {
                "stored hostKeySeed is not 32-byte lowercase hex"
            }
            publicKeyHex to RemoteSignerConfig(
                userPublicKey = publicKeyHex,
                remoteSignerPublicKey = entry.remoteSignerPublicKey,
                relays = normalizedRelays,
                clientPrivateKey = clientKey,
                hostKeySeed = entry.hostKeySeed.hexToByteArray(),
                secret = entry.secret,
            )
        }.toMap()
    }

    fun serialize(): ByteArray {
        require(iv.size == IV_LENGTH) { "cannot serialize remote signers: iv not of the correct length" }
        val buffer = Buffer()
        buffer.writeByte(VERSION.toInt())
        buffer.write(iv)
        buffer.write(ciphertext)
        return buffer.readByteArray()
    }

    override fun toString(): String = "EncryptedRemoteSigners"

    @Serializable
    private data class Entry(
        val remoteSignerPublicKey: String,
        val relays: List<String>,
        val clientPrivateKey: String,
        val hostKeySeed: String,
        val secret: String? = null,
    )

    companion object {
        const val VERSION: Byte = 1
        private const val IV_LENGTH = 16
        private val json = Json { ignoreUnknownKeys = true }

        fun deserialize(serialized: ByteArray): EncryptedRemoteSigners {
            val stream = Buffer().write(serialized)
            val version = stream.readByte()
            require(version == VERSION) { "unhandled remote signers file version=$version" }
            require(stream.size >= IV_LENGTH) { "remote signers file is truncated" }
            val iv = stream.readByteArray(IV_LENGTH.toLong())
            val ciphertext = stream.readByteArray()
            return EncryptedRemoteSigners(iv, ciphertext)
        }

        fun encrypt(configs: Map<HexKey, RemoteSignerConfig>): EncryptedRemoteSigners {
            val entries = configs.mapValues { (_, config) ->
                Entry(
                    remoteSignerPublicKey = config.remoteSignerPublicKey,
                    relays = config.relays,
                    clientPrivateKey = config.clientPrivateKey.value.toHex(),
                    hostKeySeed = config.hostKeySeed.toHexKey(),
                    secret = config.secret,
                )
            }
            val payload = json.encodeToString(entries)
            val (iv, ciphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, payload.encodeToByteArray())
            return EncryptedRemoteSigners(iv, ciphertext)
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
            DecryptRemoteSignersResult.Success(
                EncryptedRemoteSigners.deserialize(serialized).decryptAndGetConfigs()
            )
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
    }

    class WriteErrorCheckDontMatch : RuntimeException("failed to write remote signers to disk: temporary file does not match")
    class UnreadableRemoteSigners(msg: String) : RuntimeException(msg)
}
