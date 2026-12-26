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
import mobi.giza.compose.HostLegacyNames

/**
 * Exclusive OS-level + intra-JVM advisory lock over a desktop profile's application directory.
 *
 * Acquired for the lifetime of a desktop app (`Main.kt`) or test UI driver (`DesktopUiDriverMain.kt`)
 * so two processes (or app + driver) cannot run concurrent MLS/SQLite/keystore writers against
 * the same profile directory.
 *
 * A host whose earlier releases locked the directory under another file name lists it in
 * [HostLegacyNames.desktopProfileLockFileNames], and every one of those is taken too: an older
 * release still running on the directory holds its own name, so the upgraded app fails as already
 * running, and an older release started second finds its name held.
 */
class DesktopProfileLock private constructor(
    val lockPath: Path,
    private val held: List<HeldLock>,
) : Closeable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        held.asReversed().forEach { it.release() }
    }

    private class HeldLock(
        val path: Path,
        private val channel: FileChannel,
        private val fileLock: FileLock,
    ) {
        fun release() {
            try {
                runCatching { fileLock.release() }
                runCatching { channel.close() }
            } finally {
                synchronized(heldLocks) {
                    heldLocks.remove(path)
                }
            }
        }
    }

    companion object {
        internal const val LOCK_FILE_NAME: String = ".giza-profile.lock"
        private val heldLocks = mutableSetOf<Path>()

        /**
         * Takes the library's lock and each of [legacy]'s lock file names in [appDir], or none of
         * them: an [IllegalStateException] if any one is held, by this JVM or another process.
         */
        fun acquire(appDir: File, legacy: HostLegacyNames = HostLegacyNames.NONE): DesktopProfileLock {
            val dirPath = appDir.toPath().toAbsolutePath().normalize()
            DesktopStoragePermissions.createPrivateDirectory(dirPath)
            val realDir = dirPath.toRealPath(LinkOption.NOFOLLOW_LINKS)
            val names = (listOf(LOCK_FILE_NAME) + legacy.desktopProfileLockFileNames).distinct()

            val held = mutableListOf<HeldLock>()
            try {
                for (name in names) {
                    held += lockOne(realDir.resolve(name))
                }
                return DesktopProfileLock(lockPath = held.first().path, held = held.toList())
            } catch (t: Throwable) {
                held.asReversed().forEach { it.release() }
                throw t
            }
        }

        private fun lockOne(lockPath: Path): HeldLock {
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
                return HeldLock(path = lockPath, channel = channel, fileLock = lock)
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
