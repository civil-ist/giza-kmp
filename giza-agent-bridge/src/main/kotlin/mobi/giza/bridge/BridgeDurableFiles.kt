package mobi.giza.bridge

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Crash-durable, mode-0600 atomic file persistence for bridge MLS sender ratchets, group states,
 * and FROST key shares.
 *
 * Enforces the durability contract required by `MlsGroupStateStore.saveSenderRatchet`:
 *  1. Write UTF-8 bytes to a unique `0600` temporary file inside [dir].
 *  2. `fsync` (`FileChannel.force(true)`) the temporary file before replacing [target].
 *  3. Atomically rename `tmp -> target`.
 *  4. `fsync` the containing directory [dir] so the directory entry update is durable across
 *     crash/power loss where supported by the OS/filesystem.
 */
internal object BridgeDurableFiles {
    internal fun atomicWriteDurable(
        dir: Path,
        target: Path,
        tmpPrefix: String,
        content: String,
        onFileSynced: ((Path) -> Unit)? = null,
        onDirSynced: ((Path) -> Unit)? = null,
    ) {
        Files.createDirectories(dir)
        runCatching {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
        val tmp = Files.createTempFile(dir, tmpPrefix, ".tmp")
        try {
            runCatching {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            }
            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    ch.write(buffer)
                }
                ch.force(true)
            }
            onFileSynced?.invoke(tmp)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            fsyncDirectoryBestEffort(dir)
            onDirSynced?.invoke(dir)
        } catch (err: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw err
        }
    }

    private fun fsyncDirectoryBestEffort(dir: Path) {
        // Directory FileChannel.open(READ) + force(true) is supported on Linux/Unix POSIX
        // filesystems and makes the atomic rename crash-durable; Windows/non-POSIX targets
        // throw UnsupportedOperationException / AccessDeniedException.
        runCatching {
            FileChannel.open(dir, StandardOpenOption.READ).use { dirChannel ->
                dirChannel.force(true)
            }
        }
    }
}
