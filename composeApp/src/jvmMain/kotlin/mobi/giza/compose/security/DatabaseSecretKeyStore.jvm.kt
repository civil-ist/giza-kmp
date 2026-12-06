package mobi.giza.compose.security

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import okio.Path

/**
 * In-process completion anchor set on Desktop (JVM).
 *
 * Combined with SQLite's `PRAGMA application_id` and the single-transaction mixed-state
 * rejection in `DatabaseSecretMigration`, this blocks replaying a saved `PENDING` key file
 * after migration completes. (Desktop `JvmKeyStore` is passphrase/file-backed without a
 * hardware TPM/keychain, as documented on `JvmKeyStore`.)
 */
private val jvmCompletedMigrationAnchors = ConcurrentHashMap.newKeySet<String>()

internal actual fun ensurePlatformKeyStorePersisted(keyName: String) = Unit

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
        Files.deleteIfExists(tmpPath)
        throw SecurityException("Refusing to overwrite symlinked database key file: $targetPath")
    }
    try {
        Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
    }
    fsyncDirectoryIfSupported(dirPath)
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

internal actual fun recordMigrationCompleteAnchor(anchorId: String, dir: Path) {
    jvmCompletedMigrationAnchors.add(anchorId)
}

internal actual fun isMigrationCompleteAnchored(anchorId: String, dir: Path): Boolean =
    jvmCompletedMigrationAnchors.contains(anchorId)

private fun fsyncDirectoryIfSupported(dirPath: java.nio.file.Path) {
    val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    try {
        FileChannel.open(dirPath, StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    } catch (err: IOException) {
        if (!isWindows) {
            throw err
        }
    }
}
