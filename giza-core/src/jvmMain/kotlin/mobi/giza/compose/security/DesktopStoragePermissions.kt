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
 * - Fails closed (`SecurityException`) if the application root, database file, or any
 *   SQLite sidecar is a symbolic link, or if owner-only permissions cannot be applied and
 *   verified. Unrelated child symlinks inside the tree are skipped without following them
 *   so an untrusted link cannot redirect permission changes outside the directory.
 */
object DesktopStoragePermissions {
    private val logger = Logger.withTag("DesktopStoragePermissions")

    internal val DIR_POSIX_PERMS = PosixFilePermissions.fromString("rwx------")
    internal val FILE_POSIX_PERMS = PosixFilePermissions.fromString("rw-------")

    private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

    /** Test hook to simulate permission enforcement failure on hosts without root/custom FS. */
    internal var permissionEnforcerOverrideForTest: ((Path, Boolean) -> Unit)? = null

    /**
     * Creates [appDir] with owner-only permissions if absent and repairs permissions on
     * [appDir] and all existing non-symlink subdirectories and files inside it.
     *
     * Throws [SecurityException] if [appDir] is a symlink, not a regular directory, or
     * owner-only permissions cannot be applied and verified.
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
     *
     * Throws [SecurityException] if [dbFile], its parent directory, or any SQLite sidecar
     * is a symlink, not the expected regular file/directory type, or cannot be restricted
     * to owner-only permissions.
     */
    fun hardenDatabaseFiles(dbFile: File) {
        val parent = dbFile.parentFile
        if (parent != null) {
            createPrivateDirectory(parent.toPath())
        }
        ensurePrivateFile(dbFile.toPath(), createIfMissing = true)
        for (suffix in SQLITE_SIDECAR_SUFFIXES) {
            val sidecar = File(dbFile.path + suffix).toPath()
            if (Files.isSymbolicLink(sidecar)) {
                throw SecurityException("Refusing to use symlinked SQLite sidecar: $sidecar")
            }
            if (Files.exists(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    ensurePrivateFile(sidecar, createIfMissing = false)
                } catch (err: SecurityException) {
                    // SQLite can unlink transient sidecars (e.g. -journal) concurrently between
                    // existence check and hardening; ignore only if the sidecar vanished cleanly.
                    if (Files.isSymbolicLink(sidecar) || Files.exists(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                        throw err
                    }
                }
            }
        }
    }

    internal fun createPrivateDirectory(dir: Path) {
        if (Files.isSymbolicLink(dir)) {
            throw SecurityException("Refusing to use symlinked private directory: $dir")
        }
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            val parent = dir.parent
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent)
            }
            if (supportsPosix(dir.parent ?: dir)) {
                try {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_POSIX_PERMS))
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; re-validate type and enforce permissions below.
                }
            } else {
                Files.createDirectories(dir)
            }
        }
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("Private directory path is not a regular directory: $dir")
        }
        applyOwnerOnlyPermissions(dir, isDirectory = true)
    }

    internal fun ensurePrivateFile(file: Path, createIfMissing: Boolean) {
        if (Files.isSymbolicLink(file)) {
            throw SecurityException("Refusing to use symlinked private file: $file")
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!createIfMissing) return
            if (supportsPosix(file.parent ?: file)) {
                try {
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(FILE_POSIX_PERMS))
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; re-validate type and enforce permissions below.
                }
            } else {
                try {
                    Files.createFile(file)
                } catch (_: FileAlreadyExistsException) {
                    // Concurrent creation; re-validate type and enforce permissions below.
                }
            }
        }
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("Private file path is not a regular file: $file")
        }
        applyOwnerOnlyPermissions(file, isDirectory = false)
    }

    private fun repairTree(root: Path) {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("Refusing to repair non-directory or symlinked root: $root")
        }
        applyOwnerOnlyPermissions(root, isDirectory = true)
        val queue = ArrayDeque<Path>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val children = try {
                Files.list(current).use { stream -> stream.toList() }
            } catch (err: Exception) {
                throw SecurityException(
                    "Failed to enumerate directory entries for permission hardening (${current.fileName}): ${err.message}",
                    err,
                )
            }
            for (child in children) {
                // Skip unrelated child symlinks without traversing or altering their targets.
                if (Files.isSymbolicLink(child)) continue
                try {
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                        applyOwnerOnlyPermissions(child, isDirectory = true)
                        queue.add(child)
                    } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                        applyOwnerOnlyPermissions(child, isDirectory = false)
                    }
                } catch (err: SecurityException) {
                    // Tolerate only a non-symlink child that vanished concurrently between listing and chmod.
                    if (Files.isSymbolicLink(child) || Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                        throw err
                    }
                }
            }
        }
    }

    internal fun applyOwnerOnlyPermissions(path: Path, isDirectory: Boolean) {
        if (Files.isSymbolicLink(path)) {
            throw SecurityException("Refusing to set permissions on symlink: $path")
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("Target path disappeared before permission hardening: $path")
        }
        permissionEnforcerOverrideForTest?.let { override ->
            override(path, isDirectory)
            return
        }

        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (posixView != null) {
            val desired = if (isDirectory) DIR_POSIX_PERMS else FILE_POSIX_PERMS
            try {
                if (posixView.readAttributes().permissions() != desired) {
                    posixView.setPermissions(desired)
                }
                val verified = posixView.readAttributes().permissions()
                if (verified != desired) {
                    throw SecurityException(
                        "POSIX permissions on ${path.fileName} did not converge to owner-only ($verified != $desired)"
                    )
                }
            } catch (err: SecurityException) {
                logger.w("Failed to verify POSIX permissions on ${path.fileName}: ${err.message}")
                throw err
            } catch (err: Exception) {
                logger.w("Failed to set POSIX permissions on ${path.fileName}: ${err.message}")
                throw SecurityException("Failed to enforce POSIX permissions on ${path.fileName}: ${err.message}", err)
            }
            return
        }

        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (aclView != null) {
            try {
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
                val verifiedAcl = aclView.acl
                if (verifiedAcl.isEmpty() || verifiedAcl.any { it.principal() != owner }) {
                    throw SecurityException("Owner-only ACL verification failed on ${path.fileName}")
                }
            } catch (err: SecurityException) {
                logger.w("Failed to verify owner-only ACL on ${path.fileName}: ${err.message}")
                throw err
            } catch (err: Exception) {
                logger.w("Failed to set owner-only ACL on ${path.fileName}: ${err.message}")
                throw SecurityException("Failed to enforce owner-only ACL on ${path.fileName}: ${err.message}", err)
            }
            return
        }

        // Fallback for uncommon filesystems lacking both POSIX and ACL views: fail closed if any call fails.
        enforceFallbackFilePermissions(path.toFile(), isDirectory)
    }

    internal fun enforceFallbackFilePermissions(file: File, isDirectory: Boolean) {
        val cleared = file.setReadable(false, false) &&
            file.setWritable(false, false) &&
            file.setExecutable(false, false)
        val granted = file.setReadable(true, true) &&
            file.setWritable(true, true) &&
            (!isDirectory || file.setExecutable(true, true))
        if (!cleared || !granted) {
            throw SecurityException("Failed to enforce fallback owner-only permissions on ${file.name}")
        }
    }

    private fun supportsPosix(path: Path): Boolean = runCatching {
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) != null
    }.getOrDefault(false)
}
