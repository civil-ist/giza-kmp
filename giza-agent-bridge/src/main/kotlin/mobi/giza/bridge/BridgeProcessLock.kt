package mobi.giza.bridge

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

class BridgeProcessLockException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Exclusive OS + intra-JVM advisory lock backed by `FileChannel.tryLock()`.
 *
 * The kernel releases the underlying `fcntl` / `flock` lease immediately on normal [close], process
 * exit, or `SIGKILL`, while an intra-JVM canonical-path registry prevents a second in-process owner
 * from tripping `OverlappingFileLockException`. Lock files are intentionally never deleted on
 * [close] so a concurrent opener can never race into locking a newly created inode while the old
 * inode is still unlinking on POSIX.
 */
internal class BridgeProcessLock private constructor(
    private val canonicalPath: Path,
    private val channel: FileChannel,
    private val fileLock: FileLock,
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(heldLocks) {
            try {
                runCatching { fileLock.release() }
                runCatching { channel.close() }
            } finally {
                heldLocks.remove(canonicalPath)
            }
        }
    }

    companion object {
        private val heldLocks = HashSet<Path>()

        internal fun tryAcquire(
            lockPath: Path,
            ownerLabel: String,
            rejectSymlinkParent: Boolean,
        ): BridgeProcessLock {
            val absLock = lockPath.toAbsolutePath().normalize()
            val parent = absLock.parent
                ?: throw IllegalArgumentException("$ownerLabel lock path has no parent: $lockPath")

            if (Files.isSymbolicLink(absLock)) {
                throw SecurityException("Refusing to use symlinked $ownerLabel lock file: $absLock")
            }
            if (Files.exists(absLock, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(absLock, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw SecurityException("$ownerLabel lock path is not a regular file: $absLock")
            }

            if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                if (rejectSymlinkParent && Files.isSymbolicLink(parent)) {
                    throw SecurityException("Refusing to acquire $ownerLabel lock inside symlinked directory: $parent")
                }
                if (!Files.isDirectory(parent)) {
                    throw SecurityException("$ownerLabel lock parent is not a directory: $parent")
                }
            } else {
                Files.createDirectories(parent)
                if (rejectSymlinkParent) {
                    runCatching {
                        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
                    }
                }
            }

            val canonicalKey = parent.toRealPath().resolve(absLock.fileName)
            synchronized(heldLocks) {
                if (canonicalKey in heldLocks) {
                    throw BridgeProcessLockException(
                        "$ownerLabel lock already held in this process: $canonicalKey",
                    )
                }
                if (Files.isSymbolicLink(canonicalKey)) {
                    throw SecurityException("Refusing to use symlinked $ownerLabel lock file: $canonicalKey")
                }
                if (Files.exists(canonicalKey, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(canonicalKey, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw SecurityException("$ownerLabel lock path is not a regular file: $canonicalKey")
                }

                val channel = FileChannel.open(
                    canonicalKey,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                )
                var acquiredLock: FileLock? = null
                try {
                    if (Files.isSymbolicLink(canonicalKey) ||
                        !Files.isRegularFile(canonicalKey, LinkOption.NOFOLLOW_LINKS)
                    ) {
                        throw SecurityException("$ownerLabel lock path is not a regular file: $canonicalKey")
                    }
                    runCatching {
                        Files.setPosixFilePermissions(canonicalKey, PosixFilePermissions.fromString("rw-------"))
                    }
                    acquiredLock = try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (acquiredLock == null) {
                        throw BridgeProcessLockException(
                            "$ownerLabel lock already held by another process: $canonicalKey",
                        )
                    }
                    runCatching {
                        val pidBytes = "${ProcessHandle.current().pid()}\n".toByteArray(StandardCharsets.UTF_8)
                        channel.truncate(0)
                        channel.position(0)
                        val buf = ByteBuffer.wrap(pidBytes)
                        while (buf.hasRemaining()) {
                            channel.write(buf)
                        }
                        channel.force(false)
                    }
                    heldLocks.add(canonicalKey)
                    return BridgeProcessLock(
                        canonicalPath = canonicalKey,
                        channel = channel,
                        fileLock = acquiredLock,
                    )
                } catch (t: Throwable) {
                    runCatching { acquiredLock?.release() }
                    runCatching { channel.close() }
                    throw t
                }
            }
        }
    }
}
