package mobi.giza.compose.security

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStoreException
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okio.Buffer
import okio.Path
import okio.Path.Companion.toPath
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

internal const val JVM_KEYSTORE_FILE_NAME: String = "keystore.properties"
internal const val JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME: String = "keystore.properties.tmp"
internal const val JVM_KEYSTORE_DURABLE_TEMP_FILE_NAME: String = "keystore.properties.durable.tmp"
internal const val JVM_KEYSTORE_LOCK_FILE_NAME: String = "keystore.properties.lock"
internal const val JVM_MIGRATION_ANCHOR_FILE_NAME: String = "aux-db-migration.anchor"
internal const val JVM_MIGRATION_ANCHOR_TEMP_FILE_NAME: String = "aux-db-migration.anchor.tmp"

internal const val WINDOWS_DURABLE_REPLACE_FLAGS: Int =
    WinBase.MOVEFILE_REPLACE_EXISTING or WinBase.MOVEFILE_WRITE_THROUGH

private const val ANCHOR_VERSION: Byte = 1
private const val ANCHOR_HMAC_DOMAIN: String = "giza-db-anchor-v1"
private const val ANCHOR_HMAC_KEY_BYTES: Int = 32
private const val ANCHOR_TAG_BYTES: Int = 32
private const val ANCHOR_MAX_IV_BYTES: Int = 64
private const val ANCHOR_MAX_CIPHERTEXT_BYTES: Int = 65536
private val ANCHOR_ID_REGEX = Regex("^[0-9a-f]{32}$")

private const val KEYSTORE_STORE_VERSION: String = "1"
private const val KEYSTORE_KEY_BYTES: Int = 32
private const val KEYSTORE_IV_BYTES: Int = 16
private const val KEYSTORE_SALT_BYTES: Int = 16
private const val KEYSTORE_GCM_TAG_BITS: Int = 128
private const val KEYSTORE_ARGON2_MEMORY_KIB: Int = 65536
private const val KEYSTORE_ARGON2_ITERATIONS: Int = 3
private const val KEYSTORE_ARGON2_PARALLELISM: Int = 1
private val KEYSTORE_SUPPORTED_KEYS: List<String> = listOf(
    KeyStoreNames.KEY_NO_AUTH,
    KeyStoreNames.KEY_FOR_PINCODE_V1,
)

/**
 * Abstraction for crash-durable atomic same-directory file replacement so POSIX (`ATOMIC_MOVE` +
 * parent-dir `fsync`) and Windows (`MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)`)
 * can both fail closed and be unit-tested deterministically.
 */
internal interface DurableAtomicReplacer {
    fun replaceDurably(
        dirPath: java.nio.file.Path,
        tmpPath: java.nio.file.Path,
        targetPath: java.nio.file.Path,
    )
}

internal object PosixDurableAtomicReplacer : DurableAtomicReplacer {
    override fun replaceDurably(
        dirPath: java.nio.file.Path,
        tmpPath: java.nio.file.Path,
        targetPath: java.nio.file.Path,
    ) {
        // Strictly atomic replacement only; never fall back to non-atomic move.
        Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // Parent directory fsync is mandatory on POSIX so the rename is crash-durable.
        FileChannel.open(dirPath, StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    }
}

internal class WindowsDurableAtomicReplacer(
    private val moveFileEx: (src: String, dst: String, flags: Int) -> Boolean = { src, dst, flags ->
        Kernel32.INSTANCE.MoveFileEx(src, dst, WinDef.DWORD(flags.toLong()))
    },
    private val getLastError: () -> Int = { Kernel32.INSTANCE.GetLastError() },
) : DurableAtomicReplacer {
    override fun replaceDurably(
        dirPath: java.nio.file.Path,
        tmpPath: java.nio.file.Path,
        targetPath: java.nio.file.Path,
    ) {
        val absTmp = tmpPath.toAbsolutePath().normalize()
        val absTarget = targetPath.toAbsolutePath().normalize()
        require(absTmp.parent == absTarget.parent) {
            "Durable Windows replacement requires source and target in the same directory"
        }
        val ok = moveFileEx(absTmp.toString(), absTarget.toString(), WINDOWS_DURABLE_REPLACE_FLAGS)
        if (!ok) {
            throw IOException(
                "Win32 MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH) failed " +
                    "(GetLastError=${getLastError()})",
            )
        }
    }
}

private fun defaultJvmDurableReplacer(): DurableAtomicReplacer {
    val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    return if (isWindows) WindowsDurableAtomicReplacer() else PosixDurableAtomicReplacer
}

internal var jvmDurableReplacerOverrideForTest: DurableAtomicReplacer? = null

internal var onBeforeKeystoreDurableReplaceForTest: (() -> Unit)? = null

private val jvmKeyStoreTempRandom = SecureRandom()
private val heldJvmKeyStoreLocks = mutableMapOf<java.nio.file.Path, Int>()

private fun uniqueDurableTempFileName(baseTempFileName: String): String {
    val suffixBytes = ByteArray(8).also(jvmKeyStoreTempRandom::nextBytes)
    val suffixHex = suffixBytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val pid = runCatching { ProcessHandle.current().pid() }.getOrDefault(0L)
    return "$baseTempFileName.$pid.$suffixHex"
}

private fun uniqueKeystoreDurableTempFileName(): String =
    uniqueDurableTempFileName(JVM_KEYSTORE_DURABLE_TEMP_FILE_NAME)

internal actual fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T =
    withJvmKeyStoreLock(dir, block)

internal actual fun sealDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray {
    val aadDigest = Digest.sha256().hash(aad)
    val payload = ByteArray(aadDigest.size + plaintext.size)
    try {
        aadDigest.copyInto(payload, destinationOffset = 0)
        plaintext.copyInto(payload, destinationOffset = aadDigest.size)
        val (iv, ciphertext) = keyStoreEncryption(keyName, payload)
        if (iv.size !in 1..ANCHOR_MAX_IV_BYTES) {
            throw DatabaseSecretKeyException("Unexpected JVM KeyStore IV length")
        }
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        iv.copyInto(out, destinationOffset = 1)
        ciphertext.copyInto(out, destinationOffset = 1 + iv.size)
        return out
    } finally {
        payload.fill(0)
    }
}

internal actual fun openDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray {
    if (sealed.size < 2) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    val ivLen = sealed[0].toInt() and 0xff
    if (ivLen !in 1..ANCHOR_MAX_IV_BYTES || sealed.size <= 1 + ivLen) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    val iv = sealed.copyOfRange(1, 1 + ivLen)
    val ciphertext = sealed.copyOfRange(1 + ivLen, sealed.size)
    val plain = try {
        keyStoreDecryption(keyName, iv, ciphertext)
    } catch (_: Exception) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    try {
        val expectedDigest = Digest.sha256().hash(aad)
        if (plain.size <= expectedDigest.size) {
            throw DatabaseSecretKeyException("Database key file authentication failed")
        }
        val storedDigest = plain.copyOfRange(0, expectedDigest.size)
        if (!constantTimeEqualsBytes(storedDigest, expectedDigest)) {
            throw DatabaseSecretKeyException("Database key file authentication failed")
        }
        return plain.copyOfRange(expectedDigest.size, plain.size)
    } finally {
        plain.fill(0)
    }
}

/**
 * Serializes desktop `keystore.properties` reads, bootstrap initialization, durable rewrites, and
 * `JvmKeyStore.unlock` across both threads in this JVM (`synchronized(JvmKeyStore)`) and distinct
 * desktop processes sharing [dir] (exclusive OS `FileChannel.lock()` on `keystore.properties.lock`).
 *
 * Acquiring `synchronized(JvmKeyStore)` before opening the lock channel prevents intra-JVM
 * `OverlappingFileLockException`, while `heldJvmKeyStoreLocks` supports reentrant calls on the
 * owning thread. Symlinked directories or lock files fail closed before any file open.
 */
private inline fun <T> withJvmKeyStoreLock(dir: Path, block: () -> T): T {
    val dirPath = File(dir.toString()).toPath()
    val lockPath = dirPath.resolve(JVM_KEYSTORE_LOCK_FILE_NAME)
    return synchronized(JvmKeyStore) {
        if (Files.isSymbolicLink(dirPath)) {
            throw SecurityException("Refusing to use symlinked database key directory: $dirPath")
        }
        if (Files.isSymbolicLink(lockPath)) {
            throw SecurityException("Refusing to use symlinked database key lock file: $lockPath")
        }
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw SecurityException("Database key lock path is not a regular file: $lockPath")
        }
        DesktopStoragePermissions.createPrivateDirectory(dirPath)
        val canonicalLockKey = dirPath.toRealPath().resolve(JVM_KEYSTORE_LOCK_FILE_NAME)
        val depth = heldJvmKeyStoreLocks[canonicalLockKey] ?: 0
        if (depth > 0) {
            heldJvmKeyStoreLocks[canonicalLockKey] = depth + 1
            try {
                return@synchronized block()
            } finally {
                heldJvmKeyStoreLocks[canonicalLockKey] = depth
            }
        }
        FileChannel.open(
            lockPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        ).use { channel ->
            if (Files.isSymbolicLink(lockPath) || !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SecurityException("Database key lock path is not a regular file: $lockPath")
            }
            DesktopStoragePermissions.ensurePrivateFile(lockPath, createIfMissing = false)
            channel.lock().use {
                heldJvmKeyStoreLocks[canonicalLockKey] = 1
                try {
                    block()
                } finally {
                    heldJvmKeyStoreLocks.remove(canonicalLockKey)
                }
            }
        }
    }
}

/**
 * Crash-durable, symlink-safe desktop entry point for unlocking `JvmKeyStore`.
 *
 * Pinned `JvmKeyStore.writeStore` creates `keystore.properties.tmp` via `outputStream()` and moves
 * it with plain `Files.move(REPLACE_EXISTING)` (no `NOFOLLOW_LINKS`, `0600`, `fsync`, `ATOMIC_MOVE`,
 * parent-dir `fsync`, or Win32 `MOVEFILE_WRITE_THROUGH`). By holding [withJvmKeyStoreLock] across
 * the full read -> initialize -> durable replace -> `JvmKeyStore.unlock` sequence and
 * pre-initializing `keystore.properties` (salt + wrapped `KEY_NO_AUTH` and `KEY_FOR_PINCODE_V1`
 * entries) via [writeDatabaseKeyFileDurably] BEFORE calling `JvmKeyStore.unlock(passphrase, appDir)`:
 * - `keystore.properties`, its lock file, and its temp paths are verified non-symlinks before any file open.
 * - Concurrent desktop processes sharing `appDir` serialize on the OS file lock and re-read
 *   `keystore.properties` after acquiring it, preventing split-brain salt/DEK overwrites.
 * - First-use salt AND data-key writes both go exclusively through our no-follow, mode-`0600`,
 *   per-write-temp-path, crash-durable atomic replacement path, so upstream `JvmKeyStore.writeStore` /
 *   `keystore.properties.tmp` is never touched on desktop startup or key creation.
 */
object DesktopKeyStoreBootstrap {
    private val secureRandom = SecureRandom()

    fun unlockDurably(passphrase: CharArray, appDir: File) {
        require(passphrase.isNotEmpty()) { "passphrase must not be empty" }
        val dir = appDir.absolutePath.toPath()
        withJvmKeyStoreLock(dir) {
            verifyJvmKeyStorePathsLocked(dir)

            val storePath = dir.resolve(JVM_KEYSTORE_FILE_NAME)
            // Always read keystore.properties AFTER acquiring the cross-process OS file lock.
            val existingBytes = readDatabaseKeyFileNoFollow(storePath)
            val props = Properties()
            if (existingBytes != null) {
                if (existingBytes.isEmpty()) {
                    throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME is empty")
                }
                ByteArrayInputStream(existingBytes).use { props.load(it) }
            }

            check(props.getProperty("salt") != null || props.keys.none { "$it".startsWith("key.") }) {
                "key store at $storePath has key material but no salt; refusing to overwrite it"
            }

            for (name in KEYSTORE_SUPPORTED_KEYS) {
                val hasIv = props.containsKey("key.$name.iv")
                val hasWrapped = props.containsKey("key.$name.wrapped")
                val ivBlank = props.getProperty("key.$name.iv").isNullOrBlank()
                val wrappedBlank = props.getProperty("key.$name.wrapped").isNullOrBlank()
                if ((hasIv || hasWrapped) && (ivBlank || wrappedBlank)) {
                    throw DatabaseSecretKeyException(
                        "$JVM_KEYSTORE_FILE_NAME has incomplete or blank wrapped-key entry for $name; refusing to overwrite it",
                    )
                }
            }

            var modified = false
            val saltBytes = props.getProperty("salt")
                ?.let { Base64.getDecoder().decode(it) }
                ?: ByteArray(KEYSTORE_SALT_BYTES).also { freshSalt ->
                    secureRandom.nextBytes(freshSalt)
                    props.setProperty("version", KEYSTORE_STORE_VERSION)
                    props.setProperty("kdf", "argon2id")
                    props.setProperty("argon2.memoryKiB", KEYSTORE_ARGON2_MEMORY_KIB.toString())
                    props.setProperty("argon2.iterations", KEYSTORE_ARGON2_ITERATIONS.toString())
                    props.setProperty("argon2.parallelism", KEYSTORE_ARGON2_PARALLELISM.toString())
                    props.setProperty("salt", Base64.getEncoder().encodeToString(freshSalt))
                    modified = true
                }

            val missingKeys = KEYSTORE_SUPPORTED_KEYS.filter { name ->
                !props.containsKey("key.$name.iv") && !props.containsKey("key.$name.wrapped")
            }

            if (missingKeys.isNotEmpty()) {
                val kek = deriveJvmKek(passphrase, saltBytes, props)
                try {
                    // If the store already has any wrapped key, verify the passphrase unwraps it
                    // before adding missing keys so a wrong passphrase never writes mismatched key
                    // material into keystore.properties.
                    val existingKey = KEYSTORE_SUPPORTED_KEYS.firstOrNull { name ->
                        !props.getProperty("key.$name.iv").isNullOrBlank() &&
                            !props.getProperty("key.$name.wrapped").isNullOrBlank()
                    }
                    if (existingKey != null) {
                        val existingIv = Base64.getDecoder().decode(props.getProperty("key.$existingKey.iv"))
                        val existingWrapped = Base64.getDecoder().decode(props.getProperty("key.$existingKey.wrapped"))
                        val unwrapped = try {
                            aesGcmCipher(Cipher.DECRYPT_MODE, kek, existingIv).doFinal(existingWrapped)
                        } catch (err: AEADBadTagException) {
                            throw KeyStoreException("wrong passphrase, or the key store is corrupt").initCause(err) as KeyStoreException
                        }
                        unwrapped.fill(0)
                    }

                    for (keyName in missingKeys) {
                        val dek = ByteArray(KEYSTORE_KEY_BYTES).also(secureRandom::nextBytes)
                        val iv = ByteArray(KEYSTORE_IV_BYTES).also(secureRandom::nextBytes)
                        try {
                            val wrapped = aesGcmCipher(Cipher.ENCRYPT_MODE, kek, iv).doFinal(dek)
                            props.setProperty("key.$keyName.iv", Base64.getEncoder().encodeToString(iv))
                            props.setProperty("key.$keyName.wrapped", Base64.getEncoder().encodeToString(wrapped))
                            modified = true
                        } finally {
                            dek.fill(0)
                        }
                    }
                } finally {
                    kek.fill(0)
                }
            }

            if (modified) {
                val out = ByteArrayOutputStream()
                props.store(out, "phoenix jvm key store -- see JvmKeyStore.kt")
                val serialized = out.toByteArray()
                writeDatabaseKeyFileDurably(
                    dir = dir,
                    fileName = JVM_KEYSTORE_FILE_NAME,
                    temporaryFileName = uniqueKeystoreDurableTempFileName(),
                    bytes = serialized,
                )
                hardenDatabaseKeyFile(storePath)
                val readBack = readDatabaseKeyFileNoFollow(storePath)
                    ?: throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME missing after durable bootstrap")
                if (!readBack.contentEquals(serialized)) {
                    throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME durable bootstrap verification failed")
                }
            }

            // Salt (and both supported keys) are now durably on disk, so JvmKeyStore.unlock only
            // reads keystore.properties and never touches keystore.properties.tmp.
            JvmKeyStore.unlock(passphrase, appDir)
        }
    }

    /**
     * Verifies [passphrase] against the persisted `keystore.properties` in [appDir] without
     * mutating disk state or calling [JvmKeyStore.unlock]. Fails closed (`false`) if the store is
     * missing, malformed, has no wrapped key, or authentication fails.
     */
    fun verifyPassphrase(passphrase: CharArray, appDir: File): Boolean {
        if (passphrase.isEmpty()) return false
        val dir = appDir.absolutePath.toPath()
        return try {
            withJvmKeyStoreLock(dir) {
                verifyJvmKeyStorePathsLocked(dir)
                val storePath = dir.resolve(JVM_KEYSTORE_FILE_NAME)
                val existingBytes = readDatabaseKeyFileNoFollow(storePath) ?: return@withJvmKeyStoreLock false
                if (existingBytes.isEmpty()) return@withJvmKeyStoreLock false
                val props = Properties()
                ByteArrayInputStream(existingBytes).use { props.load(it) }
                val saltEncoded = props.getProperty("salt")?.takeIf { it.isNotBlank() }
                    ?: return@withJvmKeyStoreLock false
                val saltBytes = Base64.getDecoder().decode(saltEncoded)
                val existingKey = KEYSTORE_SUPPORTED_KEYS.firstOrNull { name ->
                    !props.getProperty("key.$name.iv").isNullOrBlank() &&
                        !props.getProperty("key.$name.wrapped").isNullOrBlank()
                } ?: return@withJvmKeyStoreLock false
                val existingIv = Base64.getDecoder().decode(props.getProperty("key.$existingKey.iv"))
                val existingWrapped = Base64.getDecoder().decode(props.getProperty("key.$existingKey.wrapped"))
                val kek = deriveJvmKek(passphrase, saltBytes, props)
                var unwrapped: ByteArray? = null
                try {
                    unwrapped = aesGcmCipher(Cipher.DECRYPT_MODE, kek, existingIv).doFinal(existingWrapped)
                    true
                } catch (_: AEADBadTagException) {
                    false
                } finally {
                    kek.fill(0)
                    unwrapped?.fill(0)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun deriveJvmKek(passphrase: CharArray, salt: ByteArray, props: Properties): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(props.getProperty("argon2.memoryKiB")?.toInt() ?: KEYSTORE_ARGON2_MEMORY_KIB)
            .withIterations(props.getProperty("argon2.iterations")?.toInt() ?: KEYSTORE_ARGON2_ITERATIONS)
            .withParallelism(props.getProperty("argon2.parallelism")?.toInt() ?: KEYSTORE_ARGON2_PARALLELISM)
            .build()
        val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))
        val passBytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
        try {
            return ByteArray(KEYSTORE_KEY_BYTES).also { out ->
                Argon2BytesGenerator().apply { init(params) }.generateBytes(passBytes, out)
            }
        } finally {
            passBytes.fill(0)
        }
    }

    private fun aesGcmCipher(mode: Int, key: ByteArray, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(KEYSTORE_GCM_TAG_BITS, iv))
        }
}

private fun verifyJvmKeyStorePathsLocked(dir: Path) {
    hardenDatabaseKeyDirectory(dir)
    verifyDatabaseKeyFileBeforeRead(dir.resolve(JVM_KEYSTORE_FILE_NAME))
    verifyDatabaseKeyFileBeforeRead(dir.resolve(JVM_KEYSTORE_UPSTREAM_TEMP_FILE_NAME))
    verifyDatabaseKeyFileBeforeRead(dir.resolve(JVM_KEYSTORE_DURABLE_TEMP_FILE_NAME))
    verifyDatabaseKeyFileBeforeRead(dir.resolve(JVM_KEYSTORE_LOCK_FILE_NAME))
}

internal actual fun verifyPlatformKeyStoreBeforeRead(dir: Path) {
    try {
        withJvmKeyStoreLock(dir) {
            verifyJvmKeyStorePathsLocked(dir)
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("JVM wrapping-key store validation failed", err)
    }
}

/**
 * Hardens and crash-durably persists `JvmKeyStore`'s `keystore.properties` wrapping-key file
 * under [withJvmKeyStoreLock] (`synchronized(JvmKeyStore)` + exclusive OS `FileChannel.lock()`)
 * BEFORE any dependent `aux-db-dek.enc`, `aux-db-migration.anchor`, or encrypted SQLite commit.
 *
 * Holding both the in-process monitor and cross-process OS lock across probe -> snapshot ->
 * durable replace serializes against concurrent `JvmKeyStore` key creations (e.g.
 * `KEY_FOR_PINCODE_V1`) and concurrent desktop processes so no update can be lost.
 */
internal actual fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path) {
    try {
        withJvmKeyStoreLock(dir) {
            verifyJvmKeyStorePathsLocked(dir)
            val storePath = dir.resolve(JVM_KEYSTORE_FILE_NAME)

            val probe = byteArrayOf(0x5A, 0x3C, 0x1E, 0x7F)
            val (probeIv, probeCiphertext) = keyStoreEncryption(keyName, probe)
            val preDecrypted = keyStoreDecryption(keyName, probeIv, probeCiphertext)
            if (!constantTimeEqualsBytes(preDecrypted, probe)) {
                throw DatabaseSecretKeyException("JVM wrapping key probe round-trip verification failed")
            }

            val storeBytes = readDatabaseKeyFileNoFollow(storePath)
                ?: throw DatabaseSecretKeyException(
                    "Expected $JVM_KEYSTORE_FILE_NAME in database key directory before persisting DEK",
                )
            if (storeBytes.isEmpty()) {
                throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME is empty")
            }
            val props = Properties().apply {
                ByteArrayInputStream(storeBytes).use { load(it) }
            }
            if (
                props.getProperty("salt").isNullOrBlank() ||
                props.getProperty("key.$keyName.iv").isNullOrBlank() ||
                props.getProperty("key.$keyName.wrapped").isNullOrBlank()
            ) {
                throw DatabaseSecretKeyException(
                    "$JVM_KEYSTORE_FILE_NAME is missing required salt or wrapped key entry for $keyName",
                )
            }

            onBeforeKeystoreDurableReplaceForTest?.invoke()

            writeDatabaseKeyFileDurably(
                dir = dir,
                fileName = JVM_KEYSTORE_FILE_NAME,
                temporaryFileName = uniqueKeystoreDurableTempFileName(),
                bytes = storeBytes,
            )
            hardenDatabaseKeyFile(storePath)
            val readBack = readDatabaseKeyFileNoFollow(storePath)
                ?: throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME missing after durable write")
            if (!readBack.contentEquals(storeBytes)) {
                throw DatabaseSecretKeyException("$JVM_KEYSTORE_FILE_NAME durable write verification failed")
            }
            val postDecrypted = keyStoreDecryption(keyName, probeIv, probeCiphertext)
            if (!constantTimeEqualsBytes(postDecrypted, probe)) {
                throw DatabaseSecretKeyException("JVM wrapping key post-durable-write verification failed")
            }
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to durably persist JVM wrapping-key store", err)
    }
}

internal actual fun hardenDatabaseKeyDirectory(dir: Path) {
    val nioDir = File(dir.toString()).toPath()
    if (Files.isSymbolicLink(nioDir)) {
        throw SecurityException("Refusing to use symlinked database key directory: $nioDir")
    }
    DesktopStoragePermissions.createPrivateDirectory(nioDir)
}

internal actual fun verifyDatabaseKeyFileBeforeRead(file: Path) {
    val nioPath = File(file.toString()).toPath()
    if (Files.isSymbolicLink(nioPath)) {
        throw SecurityException("Refusing to use symlinked database key file: $nioPath")
    }
    val parent = nioPath.parent
    if (parent != null && Files.isSymbolicLink(parent)) {
        throw SecurityException("Refusing to use symlinked database key directory: $parent")
    }
    if (Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) {
        if (!Files.isRegularFile(nioPath, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("Database key path is not a regular file: $nioPath")
        }
        DesktopStoragePermissions.ensurePrivateFile(nioPath, createIfMissing = false)
    }
}

internal actual fun readDatabaseKeyFileNoFollow(file: Path): ByteArray? {
    val nioPath = File(file.toString()).toPath()
    verifyDatabaseKeyFileBeforeRead(file)
    if (!Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) return null
    return try {
        FileChannel.open(nioPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            if (!Files.isRegularFile(nioPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SecurityException("Database key path is not a regular file: $nioPath")
            }
            val size = channel.size()
            if (size > Int.MAX_VALUE) {
                throw DatabaseSecretKeyException("Database key file exceeds maximum size")
            }
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer)
                if (read < 0) break
            }
            buffer.array().copyOf(buffer.position())
        }
    } catch (_: NoSuchFileException) {
        null
    }
}

internal actual fun writeDatabaseKeyFileDurably(
    dir: Path,
    fileName: String,
    temporaryFileName: String,
    bytes: ByteArray,
) {
    val dirPath = File(dir.toString()).toPath()
    val targetPath = dirPath.resolve(fileName)
    val tmpPath = dirPath.resolve(temporaryFileName)

    if (Files.isSymbolicLink(dirPath)) {
        throw SecurityException("Refusing to write into symlinked database key directory: $dirPath")
    }
    if (Files.isSymbolicLink(targetPath)) {
        throw SecurityException("Refusing to overwrite symlinked database key file: $targetPath")
    }
    if (Files.isSymbolicLink(tmpPath)) {
        throw SecurityException("Refusing to follow symlinked database key temp file: $tmpPath")
    }

    DesktopStoragePermissions.createPrivateDirectory(dirPath)
    var replaced = false
    try {
        FileChannel.open(
            tmpPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        ).use { channel ->
            DesktopStoragePermissions.ensurePrivateFile(tmpPath, createIfMissing = false)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }

        if (Files.isSymbolicLink(targetPath)) {
            throw SecurityException("Refusing to overwrite symlinked database key file: $targetPath")
        }
        val replacer = jvmDurableReplacerOverrideForTest ?: defaultJvmDurableReplacer()
        replacer.replaceDurably(dirPath, tmpPath, targetPath)
        replaced = true
    } finally {
        if (!replaced) {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }
}

internal actual fun hardenDatabaseKeyFile(file: Path) {
    val nioPath = File(file.toString()).toPath()
    if (Files.isSymbolicLink(nioPath)) {
        throw SecurityException("Refusing to harden symlinked database key file: $nioPath")
    }
    val parent = nioPath.parent
    if (parent != null) {
        if (Files.isSymbolicLink(parent)) {
            throw SecurityException("Refusing to use symlinked database key directory: $parent")
        }
        DesktopStoragePermissions.createPrivateDirectory(parent)
    }
    DesktopStoragePermissions.ensurePrivateFile(nioPath, createIfMissing = false)
}

/**
 * Persists [anchorId] into an Encrypt-then-MAC (`JvmKeyStore` + HMAC-SHA256), crash-durable,
 * mode-0600 file (`aux-db-migration.anchor`) with zero in-memory cache.
 *
 * Narrowed Desktop (JVM) threat-model contract:
 * Because `JvmKeyStore` is file/passphrase-backed with no hardware TPM or OS keychain, this
 * anchor enforces fail-closed rejection of `PENDING` replay across cold restarts whenever
 * `aux-db-migration.anchor` (or SQLite `PRAGMA application_id`, or any encrypted row) remains
 * intact, and fails closed on tampering, symlink redirection, or wrong passphrase. It explicitly
 * does **not** guarantee rollback resistance against an attacker with full filesystem control who
 * deletes/reverts `aux-db-migration.anchor` AND clears `PRAGMA application_id` AND wipes all
 * encrypted rows; full-directory rollback resistance on Desktop requires a future OS keychain
 * backend.
 */
internal actual fun recordMigrationCompleteAnchor(anchorId: String, dir: Path, keyName: String) {
    require(ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid migration anchor id format" }
    try {
        withJvmKeyStoreLock(dir) {
            ensurePlatformKeyStorePersisted(keyName, dir)
            val existing = readAnchoredSetOrEmpty(dir, keyName)
            if (anchorId in existing) return@withJvmKeyStoreLock
            val updated = (existing + anchorId).sorted()
            val payload = updated.joinToString("\n").encodeToByteArray()
            val serialized = encryptAndSerializeAnchorSet(payload, keyName)
            val preCheck = deserializeAndDecryptAnchorSet(serialized, keyName)
            if (anchorId !in preCheck) {
                throw DatabaseSecretKeyException("JVM migration anchor pre-write round-trip failed")
            }
            hardenDatabaseKeyDirectory(dir)
            val target = dir.resolve(JVM_MIGRATION_ANCHOR_FILE_NAME)
            verifyDatabaseKeyFileBeforeRead(target)
            verifyDatabaseKeyFileBeforeRead(dir.resolve(JVM_MIGRATION_ANCHOR_TEMP_FILE_NAME))
            writeDatabaseKeyFileDurably(
                dir = dir,
                fileName = JVM_MIGRATION_ANCHOR_FILE_NAME,
                temporaryFileName = uniqueDurableTempFileName(JVM_MIGRATION_ANCHOR_TEMP_FILE_NAME),
                bytes = serialized,
            )
            hardenDatabaseKeyFile(target)
            val readBack = readDatabaseKeyFileNoFollow(target)
                ?: throw DatabaseSecretKeyException("JVM migration anchor missing after durable write")
            if (!readBack.contentEquals(serialized)) {
                throw DatabaseSecretKeyException("JVM migration anchor write verification failed")
            }
            val postCheck = deserializeAndDecryptAnchorSet(readBack, keyName)
            if (anchorId !in postCheck) {
                throw DatabaseSecretKeyException("JVM migration anchor post-write round-trip failed")
            }
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to persist JVM migration completion anchor", err)
    }
}

internal actual fun isMigrationCompleteAnchored(anchorId: String, dir: Path, keyName: String): Boolean {
    require(ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid migration anchor id format" }
    return try {
        withJvmKeyStoreLock(dir) {
            anchorId in readAnchoredSetOrEmpty(dir, keyName)
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to verify JVM migration completion anchor", err)
    }
}

private fun readAnchoredSetOrEmpty(dir: Path, keyName: String): Set<String> {
    verifyPlatformKeyStoreBeforeRead(dir)
    val file = dir.resolve(JVM_MIGRATION_ANCHOR_FILE_NAME)
    val serialized = readDatabaseKeyFileNoFollow(file) ?: return emptySet()
    if (serialized.isEmpty()) {
        throw DatabaseSecretKeyException("JVM migration completion anchor file is empty")
    }
    return deserializeAndDecryptAnchorSet(serialized, keyName)
}

private fun encryptAndSerializeAnchorSet(payload: ByteArray, keyName: String): ByteArray {
    val hmacKey = RandomInstance.bytes(ANCHOR_HMAC_KEY_BYTES)
    try {
        val (iv, payloadCiphertext) = keyStoreEncryption(keyName, payload)
        val (wrappedHmacIv, wrappedHmacCiphertext) = keyStoreEncryption(keyName, hmacKey)
        require(iv.size in 1..ANCHOR_MAX_IV_BYTES) { "Unexpected anchor IV length" }
        require(wrappedHmacIv.size in 1..ANCHOR_MAX_IV_BYTES) { "Unexpected anchor HMAC IV length" }
        val body = Buffer()
            .writeByte(ANCHOR_VERSION.toInt())
            .writeByte(iv.size)
            .writeByte(wrappedHmacIv.size)
            .write(iv)
            .write(wrappedHmacIv)
            .writeInt(payloadCiphertext.size)
            .writeInt(wrappedHmacCiphertext.size)
            .write(payloadCiphertext)
            .write(wrappedHmacCiphertext)
            .readByteArray()
        val tag = computeAnchorTag(hmacKey, body)
        return Buffer()
            .write(body)
            .write(tag)
            .readByteArray()
    } finally {
        hmacKey.fill(0)
    }
}

private fun deserializeAndDecryptAnchorSet(serialized: ByteArray, keyName: String): Set<String> {
    if (serialized.size < 3 + 8 + ANCHOR_TAG_BYTES) {
        throw DatabaseSecretKeyException("JVM migration completion anchor file is truncated")
    }
    val body = serialized.copyOfRange(0, serialized.size - ANCHOR_TAG_BYTES)
    val providedTag = serialized.copyOfRange(serialized.size - ANCHOR_TAG_BYTES, serialized.size)
    val stream = Buffer().write(body)
    val version = stream.readByte()
    if (version != ANCHOR_VERSION) {
        throw DatabaseSecretKeyException("Unsupported JVM migration anchor version=${version.toInt() and 0xff}")
    }
    val ivLen = stream.readByte().toInt() and 0xff
    val wrappedHmacIvLen = stream.readByte().toInt() and 0xff
    if (ivLen !in 1..ANCHOR_MAX_IV_BYTES || wrappedHmacIvLen !in 1..ANCHOR_MAX_IV_BYTES) {
        throw DatabaseSecretKeyException("Invalid IV length in JVM migration anchor")
    }
    if (stream.size < ivLen.toLong() + wrappedHmacIvLen + 8L) {
        throw DatabaseSecretKeyException("JVM migration anchor header is truncated")
    }
    val iv = stream.readByteArray(ivLen.toLong())
    val wrappedHmacIv = stream.readByteArray(wrappedHmacIvLen.toLong())
    val payloadLen = stream.readInt()
    val wrappedHmacLen = stream.readInt()
    if (
        payloadLen !in 1..ANCHOR_MAX_CIPHERTEXT_BYTES ||
        wrappedHmacLen !in 1..ANCHOR_MAX_CIPHERTEXT_BYTES ||
        stream.size != payloadLen.toLong() + wrappedHmacLen.toLong()
    ) {
        throw DatabaseSecretKeyException("JVM migration anchor has inconsistent ciphertext lengths")
    }
    val payloadCiphertext = stream.readByteArray(payloadLen.toLong())
    val wrappedHmacCiphertext = stream.readByteArray(wrappedHmacLen.toLong())

    val hmacKey = keyStoreDecryption(keyName, wrappedHmacIv, wrappedHmacCiphertext)
    try {
        if (hmacKey.size != ANCHOR_HMAC_KEY_BYTES) {
            throw DatabaseSecretKeyException("Unwrapped JVM migration anchor HMAC key has invalid length")
        }
        val expectedTag = computeAnchorTag(hmacKey, body)
        if (!constantTimeEqualsBytes(providedTag, expectedTag)) {
            throw DatabaseSecretKeyException("JVM migration completion anchor authentication failed")
        }
    } finally {
        hmacKey.fill(0)
    }

    val plain = keyStoreDecryption(keyName, iv, payloadCiphertext)
    val lines = plain.decodeToString().lineSequence().filter { it.isNotEmpty() }.toList()
    if (lines.isEmpty() || lines.any { !ANCHOR_ID_REGEX.matches(it) }) {
        throw DatabaseSecretKeyException("JVM migration completion anchor payload is corrupt")
    }
    return lines.toSet()
}

private fun computeAnchorTag(hmacKey: ByteArray, body: ByteArray): ByteArray {
    val authenticated = Buffer()
        .writeUtf8(ANCHOR_HMAC_DOMAIN)
        .write(body)
        .readByteArray()
    return Digest.sha256().hmac(hmacKey, authenticated, 64)
}

private fun constantTimeEqualsBytes(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) {
        diff = diff or (a[i].toInt() xor b[i].toInt())
    }
    return diff == 0
}
