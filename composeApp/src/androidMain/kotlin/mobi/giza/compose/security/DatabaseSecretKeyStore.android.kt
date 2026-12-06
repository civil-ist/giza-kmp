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
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import javax.crypto.KeyGenerator
import okio.Path

private const val ANDROID_KEY_STORE = "AndroidKeyStore"
private const val COMPLETE_ANCHOR_ALIAS_PREFIX = "giza_db_complete_"

internal actual fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T = block()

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
    if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
    }
}
