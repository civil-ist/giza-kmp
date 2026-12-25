package mobi.giza.compose.security

import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Exclusive OS-level + intra-JVM advisory lock over a desktop profile's application directory.
 *
 * Acquired for the lifetime of a desktop app (`Main.kt`) or test UI driver (`DesktopUiDriverMain.kt`)
 * so two processes (or app + driver) cannot run concurrent MLS/SQLite/keystore writers against
 * the same profile directory.
 */
internal class DesktopProfileLock private constructor(
    val lockPath: Path,
    private val canonicalLockPath: Path,
    private val channel: FileChannel,
    private val fileLock: FileLock,
) : Closeable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            runCatching { fileLock.release() }
            runCatching { channel.close() }
        } finally {
            synchronized(heldLocks) {
                heldLocks.remove(canonicalLockPath)
            }
        }
    }

    companion object {
        internal const val LOCK_FILE_NAME: String = ".giza-profile.lock"
        private val heldLocks = mutableSetOf<Path>()

        fun acquire(appDir: File): DesktopProfileLock {
            val dirPath = appDir.toPath().toAbsolutePath().normalize()
            DesktopStoragePermissions.createPrivateDirectory(dirPath)
            val realDir = dirPath.toRealPath(LinkOption.NOFOLLOW_LINKS)
            val lockPath = realDir.resolve(LOCK_FILE_NAME)

            if (Files.isSymbolicLink(lockPath)) {
                throw SecurityException("Refusing to use symlinked profile lock file: $lockPath")
            }
            if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw SecurityException("Profile lock path is not a regular file: $lockPath")
            }

            synchronized(heldLocks) {
                check(heldLocks.add(lockPath)) {
                    "Another desktop process of this app or UI driver in this JVM already holds profile lock: $lockPath"
                }
            }

            var channel: FileChannel? = null
            var lock: FileLock? = null
            try {
                channel = FileChannel.open(
                    lockPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                )
                if (Files.isSymbolicLink(lockPath) || !Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw SecurityException("Profile lock path is not a regular file: $lockPath")
                }
                DesktopStoragePermissions.ensurePrivateFile(lockPath, createIfMissing = false)
                lock = try {
                    channel.tryLock()
                } catch (e: OverlappingFileLockException) {
                    null
                }
                if (lock == null) {
                    throw IllegalStateException(
                        "Another desktop process of this app or UI driver already holds profile lock: $lockPath",
                    )
                }
                return DesktopProfileLock(
                    lockPath = lockPath,
                    canonicalLockPath = lockPath,
                    channel = channel,
                    fileLock = lock,
                )
            } catch (t: Throwable) {
                runCatching { lock?.release() }
                runCatching { channel?.close() }
                synchronized(heldLocks) {
                    heldLocks.remove(lockPath)
                }
                throw t
            }
        }
    }
}
