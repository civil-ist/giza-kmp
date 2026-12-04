package mobi.giza.compose.security

import co.touchlab.kermit.Logger
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/**
 * Enforces owner-only filesystem permissions on the desktop application directory,
 * SQLite database, WAL/SHM/journal sidecars, and sensitive local files.
 *
 * - On POSIX systems (Linux/macOS): enforces `0700` (`rwx------`) on directories and
 *   `0600` (`rw-------`) on files, overriding permissive process umasks such as `022`
 *   and repairing existing installations in place.
 * - On Windows (NTFS): replaces the ACL with a single owner-only ALLOW entry (with
 *   file/directory inheritance on directories).
 * - Symbolic links are never traversed or modified so an untrusted link cannot redirect
 *   permission changes outside the application directory.
 */
object DesktopStoragePermissions {
    private val logger = Logger.withTag("DesktopStoragePermissions")

    internal val DIR_POSIX_PERMS = PosixFilePermissions.fromString("rwx------")
    internal val FILE_POSIX_PERMS = PosixFilePermissions.fromString("rw-------")

    private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

    /**
     * Creates [appDir] with owner-only permissions if absent and repairs permissions on
     * [appDir] and all existing non-symlink subdirectories and files inside it.
     */
    fun prepareApplicationDirectory(appDir: File): File {
        val root = appDir.toPath()
        createPrivateDirectory(root)
        repairTree(root)
        return appDir
    }

    /**
     * Ensures [dbFile]'s parent directory is `0700`, pre-creates [dbFile] with `0600` if
     * it does not yet exist (so SQLite never opens a newly created file under umask `022`),
     * and hardens [dbFile] plus any existing SQLite sidecars (`-wal`, `-shm`, `-journal`).
     */
    fun hardenDatabaseFiles(dbFile: File) {
        val parent = dbFile.parentFile
        if (parent != null) {
            createPrivateDirectory(parent.toPath())
        }
        ensurePrivateFile(dbFile.toPath(), createIfMissing = true)
        for (suffix in SQLITE_SIDECAR_SUFFIXES) {
            val sidecar = File(dbFile.path + suffix).toPath()
            if (Files.exists(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                ensurePrivateFile(sidecar, createIfMissing = false)
            }
        }
    }

    internal fun createPrivateDirectory(dir: Path) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            val parent = dir.parent
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent)
            }
            if (supportsPosix(dir.parent ?: dir)) {
                try {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_POSIX_PERMS))
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; fall through to enforce permissions.
                }
            } else {
                Files.createDirectories(dir)
            }
        }
        applyOwnerOnlyPermissions(dir, isDirectory = true)
    }

    internal fun ensurePrivateFile(file: Path, createIfMissing: Boolean) {
        if (Files.isSymbolicLink(file)) return
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!createIfMissing) return
            if (supportsPosix(file.parent ?: file)) {
                try {
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(FILE_POSIX_PERMS))
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; fall through to enforce permissions.
                }
            } else {
                try {
                    Files.createFile(file)
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; fall through to enforce permissions.
                }
            }
        }
        applyOwnerOnlyPermissions(file, isDirectory = false)
    }

    private fun repairTree(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) return
        applyOwnerOnlyPermissions(root, isDirectory = true)
        val queue = ArrayDeque<Path>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val children = runCatching {
                Files.list(current).use { stream -> stream.toList() }
            }.getOrElse { err ->
                logger.w("Could not enumerate directory entries for permission hardening: ${err.message}")
                continue
            }
            for (child in children) {
                if (Files.isSymbolicLink(child)) continue
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    applyOwnerOnlyPermissions(child, isDirectory = true)
                    queue.add(child)
                } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    applyOwnerOnlyPermissions(child, isDirectory = false)
                }
            }
        }
    }

    internal fun applyOwnerOnlyPermissions(path: Path, isDirectory: Boolean) {
        if (Files.isSymbolicLink(path) || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return

        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (posixView != null) {
            val desired = if (isDirectory) DIR_POSIX_PERMS else FILE_POSIX_PERMS
            runCatching {
                if (posixView.readAttributes().permissions() != desired) {
                    posixView.setPermissions(desired)
                }
            }.onFailure { err ->
                logger.w("Failed to set POSIX permissions on ${path.fileName}: ${err.message}")
            }
            return
        }

        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (aclView != null) {
            runCatching {
                val owner = aclView.owner
                val builder = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(AclEntryPermission.values().toSet())
                if (isDirectory) {
                    builder.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                }
                val desiredAcl = listOf(builder.build())
                if (aclView.acl != desiredAcl) {
                    aclView.acl = desiredAcl
                }
            }.onFailure { err ->
                logger.w("Failed to set owner-only ACL on ${path.fileName}: ${err.message}")
            }
            return
        }

        // Fallback for uncommon filesystems lacking both POSIX and ACL views.
        val file = path.toFile()
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        if (isDirectory) {
            file.setExecutable(true, true)
        }
    }

    private fun supportsPosix(path: Path): Boolean = runCatching {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) != null
    }.getOrDefault(false)
}
