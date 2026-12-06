package mobi.giza.compose.security

import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import mobi.giza.compose.extensions.toHex
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.SYSTEM

/**
 * Selects where the database's 32-byte at-rest encryption key (DEK) comes from.
 *
 * Production file-backed databases MUST use [PlatformKeyStore]. [EphemeralForInMemory] is
 * rejected by `SecureDeleteDriver` if opened on any file-backed SQLite path.
 */
sealed class DatabaseSecretKeySource {
    data class PlatformKeyStore(
        val directory: Path,
        val keyName: String = KeyStoreNames.KEY_NO_AUTH,
    ) : DatabaseSecretKeySource()

    data object EphemeralForInMemory : DatabaseSecretKeySource()

    /** Strictly for unit tests exercising file-backed Room migrations without unlocking a platform KeyStore. */
    internal data object EphemeralForTest : DatabaseSecretKeySource()
}

/**
 * Authenticated state stored inside `aux-db-dek.enc` so legacy plaintext migration is
 * crash-resumable on upgrade and disabled once complete.
 *
 * Anti-downgrade / rollback-resistance boundary by platform:
 * - **Android (`AndroidKeyStore`) & iOS (`Keychain` `ThisDeviceOnly`):** A DEK-bound completion
 *   anchor is stored outside the app directory in OS/hardware key storage, rejecting replayed
 *   `PENDING` key files even if the entire app directory is rolled back.
 * - **Desktop (JVM):** `JvmKeyStore` is passphrase/file-backed with no hardware TPM or OS keychain
 *   (see `JvmKeyStore` KDoc). On Desktop, `aux-db-migration.anchor` (Encrypt-then-MAC under
 *   `JvmKeyStore`), SQLite `PRAGMA application_id`, and single-transaction mixed-state detection
 *   fail closed against `PENDING` replay whenever any of those artifacts remains intact, but
 *   Desktop explicitly does **not** claim rollback resistance against an attacker with full
 *   filesystem rollback/deletion control over the entire app directory until an OS keychain
 *   replaces `JvmKeyStore`.
 */
enum class DatabaseSecretMigrationState(val code: Byte) {
    PENDING(0),
    COMPLETE(1),
    ;

    companion object {
        fun fromCode(code: Byte): DatabaseSecretMigrationState =
            entries.firstOrNull { it.code == code }
                ?: throw DatabaseSecretKeyException("Unsupported DEK migration state: ${code.toInt() and 0xff}")
    }
}

data class LoadedDatabaseDek(
    val dek: ByteArray,
    val migrationState: DatabaseSecretMigrationState,
) {
    override fun toString(): String = "LoadedDatabaseDek(migrationState=$migrationState, dek=<redacted>)"
}

/**
 * Platform-KeyStore-wrapped database Data Encryption Key (DEK) persisted in `aux-db-dek.enc`.
 *
 * Uses Encrypt-then-MAC (`keyStoreEncryption` + HMAC-SHA256 over the full header, IVs,
 * migration state, and both ciphertexts) following the same platform keystore boundary as
 * `HostKeySeedStore` and `RemoteSignerStore`:
 * - Android: Android KeyStore (`KeyStoreNames.KEY_NO_AUTH`)
 * - iOS: Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` + backup-excluded file)
 * - Desktop (JVM): `JvmKeyStore` (Argon2id passphrase-derived key + owner-only `0600` file)
 */
object DatabaseSecretKeyStore {
    const val FILE_NAME: String = "aux-db-dek.enc"
    const val TEMP_FILE_NAME: String = "aux-db-dek.enc.tmp"
    private const val VERSION: Byte = 1
    private const val HMAC_DOMAIN: String = "giza-db-dek-v1"
    private const val ANCHOR_DOMAIN: String = "giza-db-complete-anchor-v1"
    private const val HMAC_KEY_BYTES: Int = 32
    private const val TAG_BYTES: Int = 32
    private const val MAX_IV_BYTES: Int = 64
    private const val MAX_CIPHERTEXT_BYTES: Int = 4096

    /**
     * Derives a non-secret 128-bit hex identifier bound to [dek] used to anchor permanent
     * `COMPLETE` migration completion in the platform KeyStore / Keychain.
     */
    internal fun computeMigrationAnchorId(dek: ByteArray): String =
        Digest.sha256().hmac(dek, ANCHOR_DOMAIN.encodeToByteArray(), 64).toHex().take(32)

    /**
     * Loads and authenticates an existing `aux-db-dek.enc`, returning `null` ONLY if the file
     * does not exist. Any corruption, symlink, HMAC failure, or locked/wrong platform KeyStore
     * fails closed with [DatabaseSecretKeyException] without modifying disk state.
     */
    fun loadExisting(
        dir: Path,
        keyName: String = KeyStoreNames.KEY_NO_AUTH,
    ): LoadedDatabaseDek? {
        return try {
            withDatabaseKeyDirectoryLock(dir) {
                val file = dir.resolve(FILE_NAME)
                val serialized = try {
                    verifyDatabaseKeyFileBeforeRead(file)
                    readDatabaseKeyFileNoFollow(file) ?: return@withDatabaseKeyDirectoryLock null
                } catch (err: DatabaseSecretKeyException) {
                    throw err
                } catch (err: Exception) {
                    throw DatabaseSecretKeyException("Failed to read database key file", err)
                }
                if (serialized.isEmpty()) {
                    throw DatabaseSecretKeyException("Database key file is empty")
                }

                try {
                    verifyPlatformKeyStoreBeforeRead(dir)
                    deserializeAndDecrypt(serialized, keyName)
                } catch (err: DatabaseSecretKeyException) {
                    throw err
                } catch (err: Exception) {
                    throw DatabaseSecretKeyException("Failed to decrypt database key file", err)
                }
            }
        } catch (err: DatabaseSecretKeyException) {
            throw err
        } catch (err: Exception) {
            throw DatabaseSecretKeyException("Failed to read database key file", err)
        }
    }

    /**
     * Wraps [dek] and [migrationState] under [keyName], verifies a KeyStore decrypt round-trip
     * BEFORE touching disk, writes `aux-db-dek.enc` crash-durably under
     * [withDatabaseKeyDirectoryLock] (no-follow per-write temp file, fsync, atomic rename, parent
     * directory fsync), and verifies no-follow read-back + decrypt round-trip.
     */
    fun write(
        dir: Path,
        dek: ByteArray,
        migrationState: DatabaseSecretMigrationState,
        keyName: String = KeyStoreNames.KEY_NO_AUTH,
    ) {
        require(dek.size == DatabaseSecretCipher.KEY_BYTES) {
            "Database DEK must be ${DatabaseSecretCipher.KEY_BYTES} bytes"
        }
        try {
            withDatabaseKeyDirectoryLock(dir) {
                val bytes = try {
                    ensurePlatformKeyStorePersisted(keyName, dir)
                    val serialized = encryptAndSerialize(dek, migrationState, keyName)
                    verifyRoundTrip(serialized, dek, migrationState, keyName)
                    serialized
                } catch (err: DatabaseSecretKeyException) {
                    throw err
                } catch (err: Exception) {
                    throw DatabaseSecretKeyException("Failed to wrap database key under platform KeyStore", err)
                }

                try {
                    hardenDatabaseKeyDirectory(dir)
                    if (!FileSystem.SYSTEM.exists(dir)) {
                        FileSystem.SYSTEM.createDirectories(dir)
                    }
                    hardenDatabaseKeyDirectory(dir)
                    val target = dir.resolve(FILE_NAME)
                    verifyDatabaseKeyFileBeforeRead(target)
                    verifyDatabaseKeyFileBeforeRead(dir.resolve(TEMP_FILE_NAME))
                    writeDatabaseKeyFileDurably(
                        dir = dir,
                        fileName = FILE_NAME,
                        temporaryFileName = uniqueTempFileName(TEMP_FILE_NAME),
                        bytes = bytes,
                    )
                    hardenDatabaseKeyFile(target)
                    val readBack = readDatabaseKeyFileNoFollow(target)
                        ?: throw DatabaseSecretKeyException("Database key file missing after durable write")
                    if (!readBack.contentEquals(bytes)) {
                        throw DatabaseSecretKeyException("Database key write verification failed")
                    }
                    verifyRoundTrip(readBack, dek, migrationState, keyName)
                } catch (err: DatabaseSecretKeyException) {
                    throw err
                } catch (err: Exception) {
                    throw DatabaseSecretKeyException("Failed to persist database key file", err)
                }
            }
        } catch (err: DatabaseSecretKeyException) {
            throw err
        } catch (err: Exception) {
            throw DatabaseSecretKeyException("Failed to persist database key file", err)
        }
    }

    private fun uniqueTempFileName(baseTempFileName: String): String {
        val suffix = RandomInstance.bytes(8).toHex()
        return "$baseTempFileName.$suffix"
    }

    private fun verifyRoundTrip(
        serialized: ByteArray,
        expectedDek: ByteArray,
        expectedState: DatabaseSecretMigrationState,
        keyName: String,
    ) {
        val loaded = deserializeAndDecrypt(serialized, keyName)
        try {
            if (!constantTimeEquals(loaded.dek, expectedDek) || loaded.migrationState != expectedState) {
                throw DatabaseSecretKeyException("Platform KeyStore round-trip verification failed")
            }
        } finally {
            loaded.dek.fill(0)
        }
    }

    /** Explicit destructive helper for recovery flows that wipe encrypted local storage. */
    fun deleteForRecovery(dir: Path) {
        withDatabaseKeyDirectoryLock(dir) {
            val file = dir.resolve(FILE_NAME)
            val tmp = dir.resolve(TEMP_FILE_NAME)
            if (FileSystem.SYSTEM.exists(file)) {
                FileSystem.SYSTEM.delete(file)
            }
            if (FileSystem.SYSTEM.exists(tmp)) {
                FileSystem.SYSTEM.delete(tmp)
            }
        }
    }

    internal fun encryptAndSerialize(
        dek: ByteArray,
        migrationState: DatabaseSecretMigrationState,
        keyName: String,
    ): ByteArray {
        val hmacKey = RandomInstance.bytes(HMAC_KEY_BYTES)
        try {
            val (iv, dekCiphertext) = keyStoreEncryption(keyName, dek)
            val (wrappedHmacIv, wrappedHmacCiphertext) = keyStoreEncryption(keyName, hmacKey)
            require(iv.size in 1..MAX_IV_BYTES) { "Unexpected KeyStore IV length" }
            require(wrappedHmacIv.size in 1..MAX_IV_BYTES) { "Unexpected wrapped HMAC IV length" }
            val body = Buffer()
                .writeByte(VERSION.toInt())
                .writeByte(migrationState.code.toInt())
                .writeByte(iv.size)
                .writeByte(wrappedHmacIv.size)
                .write(iv)
                .write(wrappedHmacIv)
                .writeInt(dekCiphertext.size)
                .writeInt(wrappedHmacCiphertext.size)
                .write(dekCiphertext)
                .write(wrappedHmacCiphertext)
                .readByteArray()
            val tag = computeTag(hmacKey, body)
            return Buffer()
                .write(body)
                .write(tag)
                .readByteArray()
        } finally {
            hmacKey.fill(0)
        }
    }

    internal fun deserializeAndDecrypt(
        serialized: ByteArray,
        keyName: String,
    ): LoadedDatabaseDek {
        if (serialized.size < 4 + 8 + TAG_BYTES) {
            throw DatabaseSecretKeyException("Database key file is truncated")
        }
        val body = serialized.copyOfRange(0, serialized.size - TAG_BYTES)
        val providedTag = serialized.copyOfRange(serialized.size - TAG_BYTES, serialized.size)
        val stream = Buffer().write(body)
        val version = stream.readByte()
        if (version != VERSION) {
            throw DatabaseSecretKeyException("Unsupported database key file version=${version.toInt() and 0xff}")
        }
        val migrationState = DatabaseSecretMigrationState.fromCode(stream.readByte())
        val ivLen = stream.readByte().toInt() and 0xff
        val wrappedHmacIvLen = stream.readByte().toInt() and 0xff
        if (ivLen !in 1..MAX_IV_BYTES || wrappedHmacIvLen !in 1..MAX_IV_BYTES) {
            throw DatabaseSecretKeyException("Invalid IV length in database key file")
        }
        if (stream.size < ivLen.toLong() + wrappedHmacIvLen + 8L) {
            throw DatabaseSecretKeyException("Database key file header is truncated")
        }
        val iv = stream.readByteArray(ivLen.toLong())
        val wrappedHmacIv = stream.readByteArray(wrappedHmacIvLen.toLong())
        val dekCiphertextLen = stream.readInt()
        val wrappedHmacCiphertextLen = stream.readInt()
        if (
            dekCiphertextLen !in 1..MAX_CIPHERTEXT_BYTES ||
            wrappedHmacCiphertextLen !in 1..MAX_CIPHERTEXT_BYTES ||
            stream.size != dekCiphertextLen.toLong() + wrappedHmacCiphertextLen.toLong()
        ) {
            throw DatabaseSecretKeyException("Database key file has inconsistent ciphertext lengths")
        }
        val dekCiphertext = stream.readByteArray(dekCiphertextLen.toLong())
        val wrappedHmacCiphertext = stream.readByteArray(wrappedHmacCiphertextLen.toLong())

        val hmacKey = keyStoreDecryption(keyName, wrappedHmacIv, wrappedHmacCiphertext)
        try {
            if (hmacKey.size != HMAC_KEY_BYTES) {
                throw DatabaseSecretKeyException("Unwrapped database HMAC key has invalid length")
            }
            val expectedTag = computeTag(hmacKey, body)
            if (!constantTimeEquals(providedTag, expectedTag)) {
                throw DatabaseSecretKeyException("Database key file authentication failed")
            }
        } finally {
            hmacKey.fill(0)
        }

        val dek = keyStoreDecryption(keyName, iv, dekCiphertext)
        if (dek.size != DatabaseSecretCipher.KEY_BYTES) {
            dek.fill(0)
            throw DatabaseSecretKeyException("Unwrapped database DEK has invalid length")
        }
        return LoadedDatabaseDek(dek = dek, migrationState = migrationState)
    }

    private fun computeTag(hmacKey: ByteArray, body: ByteArray): ByteArray {
        val authenticated = Buffer()
            .writeUtf8(HMAC_DOMAIN)
            .write(body)
            .readByteArray()
        return Digest.sha256().hmac(hmacKey, authenticated, 64)
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}

internal expect fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T

internal expect fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path)

internal expect fun verifyPlatformKeyStoreBeforeRead(dir: Path)

internal expect fun hardenDatabaseKeyDirectory(dir: Path)

internal expect fun verifyDatabaseKeyFileBeforeRead(file: Path)

internal expect fun readDatabaseKeyFileNoFollow(file: Path): ByteArray?

internal expect fun writeDatabaseKeyFileDurably(
    dir: Path,
    fileName: String,
    temporaryFileName: String,
    bytes: ByteArray,
)

internal expect fun hardenDatabaseKeyFile(file: Path)

internal expect fun recordMigrationCompleteAnchor(anchorId: String, dir: Path, keyName: String)

internal expect fun isMigrationCompleteAnchored(anchorId: String, dir: Path, keyName: String): Boolean
