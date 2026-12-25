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
    COMPLETE_V2(2),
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
    val formatVersion: Int = DatabaseSecretKeyStore.VERSION_V2.toInt(),
) {
    override fun toString(): String =
        "LoadedDatabaseDek(migrationState=$migrationState, formatVersion=$formatVersion, dek=<redacted>)"
}

/**
 * Platform-KeyStore-wrapped database Data Encryption Key (DEK) persisted in `aux-db-dek.enc`.
 *
 * Writes AEAD-native **v2** envelopes on all platforms (with backward-compatible read & uniform
 * error handling for legacy v1 files, which auto-upgrade to v2 on open):
 * - Android: dedicated Android KeyStore AES-256-GCM alias (`giza_db_dek_gcm_<keyName>`) with AAD
 * - iOS: dedicated Keychain `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` 32-byte KEK +
 *   XChaCha20-Poly1305 with AAD (zero AES-CBC)
 * - Desktop (JVM): `JvmKeyStore` AES-256-GCM with AAD-digest binding + owner-only `0600` file
 */
object DatabaseSecretKeyStore {
    const val FILE_NAME: String = "aux-db-dek.enc"
    const val TEMP_FILE_NAME: String = "aux-db-dek.enc.tmp"
    internal const val VERSION_V1: Byte = 1
    internal const val VERSION_V2: Byte = 2
    private const val HMAC_DOMAIN_V1: String = "giza-db-dek-v1"
    private const val AEAD_DOMAIN_V2: String = "giza-db-dek-v2"
    private const val ANCHOR_DOMAIN: String = "giza-db-complete-anchor-v1"
    private const val ANCHOR_DOMAIN_V2: String = "giza-db-complete-anchor-v2"
    private const val ANCHOR_DOMAIN_STATE_EPOCH_V2: String = "giza-db-state-epoch-v2-anchor-v1"
    private const val ANCHOR_DOMAIN_GROUP_DM_SECRETS: String = "giza-db-group-dm-secret-complete-anchor-v1"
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
     * Derives a non-secret 128-bit hex identifier bound to [dek] used to anchor permanent
     * v2 (`GZE2` / v57+) security-upgrade completion in the platform KeyStore / Keychain so
     * resetting SQLite `application_id` or replaying a pre-v57 `COMPLETE` key file can never
     * re-enable the one-time `GZE1 -> GZE2` compatibility migration.
     */
    internal fun computeV2MigrationAnchorId(dek: ByteArray): String =
        Digest.sha256().hmac(dek, ANCHOR_DOMAIN_V2.encodeToByteArray(), 64).toHex().take(32)

    /**
     * Derives a non-secret 128-bit hex identifier bound to [dek] used to anchor permanent
     * upgrade of `DatabaseStateEpoch.stateMac` to v2 (which binds the canonical digest of all
     * `FrostSigningSession` state MACs to the monotonic epoch, H2 residual) in the platform
     * KeyStore / Keychain so replaying a v1 epoch-only MAC can never bypass FROST replay checks.
     */
    internal fun computeStateEpochV2AnchorId(dek: ByteArray): String =
        Digest.sha256().hmac(dek, ANCHOR_DOMAIN_STATE_EPOCH_V2.encodeToByteArray(), 64).toHex().take(32)

    /** Completion anchor for the GZE2 -> GZE3 Group DM rumor/partial encryption generation. */
    internal fun computeGroupDmSecretMigrationAnchorId(dek: ByteArray): String =
        Digest.sha256().hmac(dek, ANCHOR_DOMAIN_GROUP_DM_SECRETS.encodeToByteArray(), 64).toHex().take(32)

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
                    deserializeAndDecrypt(serialized, keyName, dir)
                } catch (err: DatabaseSecretKeyException) {
                    throw err
                } catch (_: Exception) {
                    throw DatabaseSecretKeyException("Database key file authentication failed")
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
                    val serialized = encryptAndSerialize(dek, migrationState, keyName, dir)
                    verifyRoundTrip(serialized, dek, migrationState, keyName, dir)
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
                    verifyRoundTrip(readBack, dek, migrationState, keyName, dir)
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
        dir: Path,
    ) {
        val loaded = deserializeAndDecrypt(serialized, keyName, dir)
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

    /** Serializes a new AEAD-native v2 `aux-db-dek.enc` envelope. */
    internal fun encryptAndSerialize(
        dek: ByteArray,
        migrationState: DatabaseSecretMigrationState,
        keyName: String,
        dir: Path,
    ): ByteArray {
        val header = byteArrayOf(VERSION_V2, migrationState.code)
        val aad = buildV2Aad(header)
        val sealed = sealDatabaseDekAead(keyName, dir, aad, dek)
        require(sealed.size in 1..MAX_CIPHERTEXT_BYTES) { "Unexpected AEAD DEK payload length" }
        return Buffer()
            .write(header)
            .writeInt(sealed.size)
            .write(sealed)
            .readByteArray()
    }

    /** Legacy v1 serializer retained strictly for backward-compatibility upgrade tests. */
    internal fun encryptAndSerializeLegacyV1ForTest(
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
                .writeByte(VERSION_V1.toInt())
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
            val tag = computeTagV1(hmacKey, body)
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
        dir: Path,
    ): LoadedDatabaseDek {
        if (serialized.isEmpty()) {
            throw DatabaseSecretKeyException("Database key file is empty")
        }
        return when (val version = serialized[0]) {
            VERSION_V2 -> deserializeAndDecryptV2(serialized, keyName, dir)
            VERSION_V1 -> deserializeAndDecryptV1(serialized, keyName)
            else -> throw DatabaseSecretKeyException(
                "Unsupported database key file version=${version.toInt() and 0xff}",
            )
        }
    }

    private fun deserializeAndDecryptV2(
        serialized: ByteArray,
        keyName: String,
        dir: Path,
    ): LoadedDatabaseDek {
        if (serialized.size < 2 + 4 + 1) {
            throw DatabaseSecretKeyException("Database key file is truncated")
        }
        val stream = Buffer().write(serialized)
        val version = stream.readByte()
        if (version != VERSION_V2) {
            throw DatabaseSecretKeyException("Unsupported database key file version=${version.toInt() and 0xff}")
        }
        val stateCode = stream.readByte()
        val migrationState = DatabaseSecretMigrationState.fromCode(stateCode)
        val sealedLen = stream.readInt()
        if (sealedLen !in 1..MAX_CIPHERTEXT_BYTES || stream.size != sealedLen.toLong()) {
            throw DatabaseSecretKeyException("Database key file has inconsistent ciphertext lengths")
        }
        val sealed = stream.readByteArray(sealedLen.toLong())
        val aad = buildV2Aad(byteArrayOf(version, stateCode))
        val dek = try {
            openDatabaseDekAead(keyName, dir, aad, sealed)
        } catch (err: DatabaseSecretKeyException) {
            throw err
        } catch (_: Exception) {
            throw DatabaseSecretKeyException("Database key file authentication failed")
        }
        if (dek.size != DatabaseSecretCipher.KEY_BYTES) {
            dek.fill(0)
            throw DatabaseSecretKeyException("Unwrapped database DEK has invalid length")
        }
        return LoadedDatabaseDek(
            dek = dek,
            migrationState = migrationState,
            formatVersion = VERSION_V2.toInt(),
        )
    }

    private fun deserializeAndDecryptV1(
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
        if (version != VERSION_V1) {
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

        // Uniform authentication failure across legacy v1 decrypt/padding/HMAC errors so no
        // padding-vs-MAC distinction can be observed by a caller (Cond-1).
        val dek = try {
            val hmacKey = keyStoreDecryption(keyName, wrappedHmacIv, wrappedHmacCiphertext)
            try {
                if (hmacKey.size != HMAC_KEY_BYTES) {
                    throw DatabaseSecretKeyException("Database key file authentication failed")
                }
                val expectedTag = computeTagV1(hmacKey, body)
                if (!constantTimeEquals(providedTag, expectedTag)) {
                    throw DatabaseSecretKeyException("Database key file authentication failed")
                }
            } finally {
                hmacKey.fill(0)
            }
            val plain = keyStoreDecryption(keyName, iv, dekCiphertext)
            if (plain.size != DatabaseSecretCipher.KEY_BYTES) {
                plain.fill(0)
                throw DatabaseSecretKeyException("Database key file authentication failed")
            }
            plain
        } catch (_: Exception) {
            throw DatabaseSecretKeyException("Database key file authentication failed")
        }
        return LoadedDatabaseDek(
            dek = dek,
            migrationState = migrationState,
            formatVersion = VERSION_V1.toInt(),
        )
    }

    private fun buildV2Aad(header: ByteArray): ByteArray =
        Buffer()
            .writeUtf8(AEAD_DOMAIN_V2)
            .write(header)
            .readByteArray()

    private fun computeTagV1(hmacKey: ByteArray, body: ByteArray): ByteArray {
        val authenticated = Buffer()
            .writeUtf8(HMAC_DOMAIN_V1)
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

internal expect fun sealDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray

internal expect fun openDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray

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
