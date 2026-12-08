package mobi.giza.compose.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okio.Path

private const val ANDROID_KEY_STORE = "AndroidKeyStore"
private const val COMPLETE_ANCHOR_ALIAS_PREFIX = "giza_db_complete_"
private const val ANDROID_GCM_DEK_ALIAS_PREFIX = "giza_db_dek_gcm_"
private const val ANDROID_KEY_LOCK_FILE_NAME = "aux-db-key.lock"
private const val ANDROID_GCM_TAG_BITS = 128
private const val ANDROID_MAX_GCM_IV_BYTES = 64

private val androidKeyDirLockGuard = Any()
private val heldAndroidKeyDirLocks = mutableMapOf<java.nio.file.Path, Int>()

/**
 * Serializes `aux-db-dek.enc` reads/writes/migrations across both threads in this process
 * (`synchronized(androidKeyDirLockGuard)`) and concurrent processes sharing [dir] via an exclusive
 * OS `FileChannel.lock()` on `aux-db-key.lock` (Cond-2). Reentrant on the owning thread and
 * fail-closed on symlinked directories or lock files.
 */
internal actual fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T {
    val dirPath = File(dir.toString()).toPath()
    val lockPath = dirPath.resolve(ANDROID_KEY_LOCK_FILE_NAME)
    return synchronized(androidKeyDirLockGuard) {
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
        hardenDatabaseKeyDirectory(dir)
        val canonicalLockKey = dirPath.toRealPath().resolve(ANDROID_KEY_LOCK_FILE_NAME)
        val depth = heldAndroidKeyDirLocks[canonicalLockKey] ?: 0
        if (depth > 0) {
            heldAndroidKeyDirLocks[canonicalLockKey] = depth + 1
            try {
                return@synchronized block()
            } finally {
                heldAndroidKeyDirLocks[canonicalLockKey] = depth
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
            applyPosixPermissionsIfSupported(lockPath, "rw-------")
            channel.lock().use {
                heldAndroidKeyDirLocks[canonicalLockKey] = 1
                try {
                    block()
                } finally {
                    heldAndroidKeyDirLocks.remove(canonicalLockKey)
                }
            }
        }
    }
}

internal actual fun sealDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray {
    try {
        val secretKey = getOrCreateAndroidGcmKey(ANDROID_GCM_DEK_ALIAS_PREFIX + keyName, createIfMissing = true)
        return encryptWithAndroidGcmKey(secretKey, aad, plaintext)
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to seal database DEK with AndroidKeyStore AES-GCM", err)
    }
}

internal actual fun openDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray {
    try {
        val secretKey = getOrCreateAndroidGcmKey(ANDROID_GCM_DEK_ALIAS_PREFIX + keyName, createIfMissing = false)
        return decryptWithAndroidGcmKey(secretKey, aad, sealed)
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (_: Exception) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
}

internal fun encryptWithAndroidGcmKey(
    secretKey: SecretKey,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey)
    cipher.updateAAD(aad)
    val ciphertext = cipher.doFinal(plaintext)
    val iv = cipher.iv
    if (iv == null || iv.size !in 1..ANDROID_MAX_GCM_IV_BYTES) {
        throw DatabaseSecretKeyException("Unexpected AES-GCM IV length")
    }
    val out = ByteArray(1 + iv.size + ciphertext.size)
    out[0] = iv.size.toByte()
    iv.copyInto(out, destinationOffset = 1)
    ciphertext.copyInto(out, destinationOffset = 1 + iv.size)
    return out
}

internal fun decryptWithAndroidGcmKey(
    secretKey: SecretKey,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray {
    if (sealed.size < 2) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    val ivLen = sealed[0].toInt() and 0xff
    if (ivLen !in 1..ANDROID_MAX_GCM_IV_BYTES || sealed.size <= 1 + ivLen) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    val iv = sealed.copyOfRange(1, 1 + ivLen)
    val ciphertext = sealed.copyOfRange(1 + ivLen, sealed.size)
    return try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(ANDROID_GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        cipher.doFinal(ciphertext)
    } catch (_: Exception) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
}

private fun getOrCreateAndroidGcmKey(alias: String, createIfMissing: Boolean): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    val existing = keyStore.getKey(alias, null) as? SecretKey
    if (existing != null) return existing
    if (!createIfMissing) {
        throw DatabaseSecretKeyException("AndroidKeyStore AES-GCM database wrapping key is missing")
    }
    val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
    val spec = KeyGenParameterSpec.Builder(
        alias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build()
    keyGenerator.init(spec)
    return keyGenerator.generateKey()
}

internal actual fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path) = Unit

internal actual fun verifyPlatformKeyStoreBeforeRead(dir: Path) = Unit

internal actual fun hardenDatabaseKeyDirectory(dir: Path) {
    val nioDir = File(dir.toString()).toPath()
    if (Files.isSymbolicLink(nioDir)) {
        throw SecurityException("Refusing to use symlinked database key directory: $nioDir")
    }
    if (!Files.exists(nioDir, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(nioDir)
    }
    if (!Files.isDirectory(nioDir, LinkOption.NOFOLLOW_LINKS)) {
        throw SecurityException("Database key directory path is not a directory: $nioDir")
    }
    applyPosixPermissionsIfSupported(nioDir, "rwx------")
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
        applyPosixPermissionsIfSupported(nioPath, "rw-------")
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

    hardenDatabaseKeyDirectory(dir)
    var replaced = false
    try {
        FileChannel.open(
            tmpPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        ).use { channel ->
            applyPosixPermissionsIfSupported(tmpPath, "rw-------")
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
        }

        if (Files.isSymbolicLink(targetPath)) {
            throw SecurityException("Refusing to overwrite symlinked database key file: $targetPath")
        }
        // Strictly atomic replacement only; never fall back to non-atomic move.
        Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        FileChannel.open(dirPath, StandardOpenOption.READ).use { dirChannel ->
            dirChannel.force(true)
        }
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
    if (parent != null && Files.isSymbolicLink(parent)) {
        throw SecurityException("Refusing to use symlinked database key directory: $parent")
    }
    applyPosixPermissionsIfSupported(nioPath, "rw-------")
}

internal actual fun recordMigrationCompleteAnchor(anchorId: String, dir: Path, keyName: String) {
    try {
        val alias = COMPLETE_ANCHOR_ALIAS_PREFIX + anchorId
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        if (keyStore.containsAlias(alias)) return
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        keyGenerator.generateKey()
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to record migration completion anchor in AndroidKeyStore", err)
    }
}

internal actual fun isMigrationCompleteAnchored(anchorId: String, dir: Path, keyName: String): Boolean =
    try {
        val alias = COMPLETE_ANCHOR_ALIAS_PREFIX + anchorId
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        keyStore.containsAlias(alias)
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to query migration completion anchor in AndroidKeyStore", err)
    }

private fun applyPosixPermissionsIfSupported(path: java.nio.file.Path, mode: String) {
    val posixView = Files.getFileAttributeView(
        path,
        PosixFileAttributeView::class.java,
        LinkOption.NOFOLLOW_LINKS,
    ) ?: return
    posixView.setPermissions(PosixFilePermissions.fromString(mode))
}
