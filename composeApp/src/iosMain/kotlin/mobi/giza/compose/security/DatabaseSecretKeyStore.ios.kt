package mobi.giza.compose.security

import com.vitorpamplona.crypto.chacha.XChaCha20Poly1305
import com.vitorpamplona.crypto.random.RandomInstance
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import platform.Foundation.NSRecursiveLock
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.F_FULLFSYNC
import platform.posix.LOCK_EX
import platform.posix.LOCK_UN
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_NOFOLLOW
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.chmod
import platform.posix.close
import platform.posix.errno
import platform.posix.fchmod
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.lstat
import platform.posix.open
import platform.posix.read
import platform.posix.rename
import platform.posix.stat
import platform.posix.unlink
import platform.posix.write

private const val COMPLETE_ANCHOR_ACCOUNT_PREFIX = "giza_db_complete_"
private const val IOS_AEAD_KEK_ACCOUNT_PREFIX = "giza_db_dek_kek_v2_"
private const val IOS_KEY_LOCK_FILE_NAME = "aux-db-key.lock"
private const val IOS_XCHACHA_NONCE_BYTES = 24
private const val IOS_XCHACHA_TAG_BYTES = 16

private val iosKeyDirProcessLock = NSRecursiveLock()
private val iosHeldKeyDirLocks = mutableMapOf<String, Int>()

/**
 * Serializes `aux-db-dek.enc` reads/writes/migrations across both threads in this process
 * (`NSRecursiveLock`) and concurrent processes/extensions sharing [dir] via an exclusive OS
 * `flock(LOCK_EX)` on `aux-db-key.lock` opened with `O_NOFOLLOW` and excluded from backups (Cond-2).
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T {
    val dirPath = dir.toString()
    val lockPath = dir.resolve(IOS_KEY_LOCK_FILE_NAME).toString()
    iosKeyDirProcessLock.lock()
    try {
        assertNotSymlink(dirPath, expectedType = S_IFDIR, allowMissing = true)
        if (lstatModeOrNull(dirPath) == null) {
            FileSystem.SYSTEM.createDirectories(dir)
        }
        hardenDatabaseKeyDirectory(dir)
        assertNotSymlink(lockPath, expectedType = S_IFREG, allowMissing = true)

        val canonicalKey = dir.normalized().toString()
        val depth = iosHeldKeyDirLocks[canonicalKey] ?: 0
        if (depth > 0) {
            iosHeldKeyDirLocks[canonicalKey] = depth + 1
            try {
                return block()
            } finally {
                iosHeldKeyDirLocks[canonicalKey] = depth
            }
        }

        val fd = open(lockPath, O_RDWR or O_CREAT or O_NOFOLLOW, 0x180)
        if (fd < 0) {
            throw DatabaseSecretKeyException(
                "Failed to open iOS database key lock file without following symlinks (errno=$errno)",
            )
        }
        try {
            val fileType = memScoped {
                val st = alloc<stat>()
                if (fstat(fd, st.ptr) != 0) {
                    throw DatabaseSecretKeyException("Failed to fstat iOS database key lock file (errno=$errno)")
                }
                st.st_mode.toInt() and S_IFMT
            }
            if (fileType != S_IFREG) {
                throw DatabaseSecretKeyException("iOS database key lock path is not a regular file")
            }
            fchmod(fd, 0x180.convert())
            IosStorageHardening.excludeFromBackupAndProtect(lockPath)
            while (flock(fd, LOCK_EX) != 0) {
                if (errno == EINTR) continue
                throw DatabaseSecretKeyException("Failed to acquire iOS database key directory flock (errno=$errno)")
            }
            iosHeldKeyDirLocks[canonicalKey] = 1
            try {
                return block()
            } finally {
                iosHeldKeyDirLocks.remove(canonicalKey)
                flock(fd, LOCK_UN)
            }
        } finally {
            close(fd)
        }
    } finally {
        iosKeyDirProcessLock.unlock()
    }
}

internal fun sealDatabaseDekWithKek(
    kek: ByteArray,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray {
    val nonce = RandomInstance.bytes(IOS_XCHACHA_NONCE_BYTES)
    val ciphertext = XChaCha20Poly1305.encrypt(
        plaintext = plaintext,
        ad = aad,
        nonce = nonce,
        key = kek,
    )
    val out = ByteArray(nonce.size + ciphertext.size)
    nonce.copyInto(out, destinationOffset = 0)
    ciphertext.copyInto(out, destinationOffset = nonce.size)
    return out
}

internal fun openDatabaseDekWithKek(
    kek: ByteArray,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray {
    if (sealed.size < IOS_XCHACHA_NONCE_BYTES + IOS_XCHACHA_TAG_BYTES + 1) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
    val nonce = sealed.copyOfRange(0, IOS_XCHACHA_NONCE_BYTES)
    val ciphertext = sealed.copyOfRange(IOS_XCHACHA_NONCE_BYTES, sealed.size)
    return try {
        XChaCha20Poly1305.decrypt(
            ciphertextWithTag = ciphertext,
            ad = aad,
            nonce = nonce,
            key = kek,
        )
    } catch (_: Exception) {
        throw DatabaseSecretKeyException("Database key file authentication failed")
    }
}

internal actual fun sealDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    plaintext: ByteArray,
): ByteArray {
    val kek = IosStorageHardening.getOrCreateDeviceOnlyKek(IOS_AEAD_KEK_ACCOUNT_PREFIX + keyName)
    return try {
        sealDatabaseDekWithKek(kek = kek, aad = aad, plaintext = plaintext)
    } finally {
        kek.fill(0)
    }
}

internal actual fun openDatabaseDekAead(
    keyName: String,
    dir: Path,
    aad: ByteArray,
    sealed: ByteArray,
): ByteArray {
    val kek = IosStorageHardening.loadDeviceOnlyKekOrNull(IOS_AEAD_KEK_ACCOUNT_PREFIX + keyName)
        ?: throw DatabaseSecretKeyException("iOS Keychain AEAD database wrapping key is missing")
    return try {
        openDatabaseDekWithKek(kek = kek, aad = aad, sealed = sealed)
    } finally {
        kek.fill(0)
    }
}

internal actual fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path) {
    IosStorageHardening.ensureKeychainKeyPersisted(keyName)
}

internal actual fun verifyPlatformKeyStoreBeforeRead(dir: Path) = Unit

@OptIn(ExperimentalForeignApi::class)
internal actual fun hardenDatabaseKeyDirectory(dir: Path) {
    val dirPath = dir.toString()
    assertNotSymlink(dirPath, expectedType = S_IFDIR, allowMissing = true)
    if (lstatModeOrNull(dirPath) != null) {
        chmod(dirPath, 0x1C0.convert())
        IosStorageHardening.excludeFromBackupAndProtect(dirPath)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun verifyDatabaseKeyFileBeforeRead(file: Path) {
    val filePath = file.toString()
    val parentPath = file.parent?.toString()
    if (parentPath != null) {
        assertNotSymlink(parentPath, expectedType = S_IFDIR, allowMissing = true)
    }
    assertNotSymlink(filePath, expectedType = S_IFREG, allowMissing = true)
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun readDatabaseKeyFileNoFollow(file: Path): ByteArray? {
    val filePath = file.toString()
    verifyDatabaseKeyFileBeforeRead(file)
    val fd = open(filePath, O_RDONLY or O_NOFOLLOW)
    if (fd < 0) {
        if (errno == ENOENT) return null
        throw DatabaseSecretKeyException("Failed to open database key file without following symlinks (errno=$errno)")
    }
    try {
        val fileSize = memScoped {
            val st = alloc<stat>()
            if (fstat(fd, st.ptr) != 0) {
                throw DatabaseSecretKeyException("Failed to fstat database key file (errno=$errno)")
            }
            val fileType = st.st_mode.toInt() and S_IFMT
            if (fileType != S_IFREG) {
                throw DatabaseSecretKeyException("Database key path is not a regular file")
            }
            val size = st.st_size
            if (size < 0 || size > Int.MAX_VALUE) {
                throw DatabaseSecretKeyException("Database key file size is invalid")
            }
            size.toInt()
        }
        val out = ByteArray(fileSize)
        var offset = 0
        if (fileSize > 0) {
            out.usePinned { pinned ->
                while (offset < fileSize) {
                    val n = read(fd, pinned.addressOf(offset), (fileSize - offset).convert())
                    if (n < 0) {
                        if (errno == EINTR) continue
                        throw DatabaseSecretKeyException("Failed to read database key file (errno=$errno)")
                    }
                    if (n == 0L) break
                    offset += n.toInt()
                }
            }
        }
        return if (offset == fileSize) out else out.copyOf(offset)
    } finally {
        close(fd)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun writeDatabaseKeyFileDurably(
    dir: Path,
    fileName: String,
    temporaryFileName: String,
    bytes: ByteArray,
) {
    val dirPath = dir.toString()
    val targetPath = dir.resolve(fileName).toString()
    val tmpPath = dir.resolve(temporaryFileName).toString()

    assertNotSymlink(dirPath, expectedType = S_IFDIR, allowMissing = false)
    assertNotSymlink(targetPath, expectedType = S_IFREG, allowMissing = true)
    assertNotSymlink(tmpPath, expectedType = S_IFREG, allowMissing = true)

    val fd = open(tmpPath, O_WRONLY or O_CREAT or O_TRUNC or O_NOFOLLOW, 0x180)
    if (fd < 0) {
        throw DatabaseSecretKeyException("Failed to open temp database key file without following symlinks (errno=$errno)")
    }
    var writeSucceeded = false
    try {
        fchmod(fd, 0x180.convert())
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
                    if (written < 0) {
                        if (errno == EINTR) continue
                        throw DatabaseSecretKeyException("Failed to write temp database key file (errno=$errno)")
                    }
                    offset += written.toInt()
                }
            }
        }
        fullFsyncOrThrow(fd, "temp database key file")
        writeSucceeded = true
    } finally {
        close(fd)
        if (!writeSucceeded) {
            unlink(tmpPath)
        }
    }

    var renamed = false
    try {
        IosStorageHardening.excludeFromBackupAndProtect(tmpPath)
        assertNotSymlink(targetPath, expectedType = S_IFREG, allowMissing = true)
        if (rename(tmpPath, targetPath) != 0) {
            throw DatabaseSecretKeyException("Failed to atomically rename database key file (errno=$errno)")
        }
        renamed = true
    } finally {
        if (!renamed) {
            unlink(tmpPath)
        }
    }

    val dirFd = open(dirPath, O_RDONLY or O_DIRECTORY or O_NOFOLLOW)
    if (dirFd < 0) {
        throw DatabaseSecretKeyException("Failed to open database key directory for fsync (errno=$errno)")
    }
    try {
        fullFsyncOrThrow(dirFd, "database key directory")
    } finally {
        close(dirFd)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun hardenDatabaseKeyFile(file: Path) {
    val filePath = file.toString()
    assertNotSymlink(filePath, expectedType = S_IFREG, allowMissing = false)
    chmod(filePath, 0x180.convert())
    IosStorageHardening.excludeFromBackupAndProtect(filePath)
}

internal actual fun recordMigrationCompleteAnchor(anchorId: String, dir: Path, keyName: String) {
    IosStorageHardening.recordDeviceOnlyAnchor(COMPLETE_ANCHOR_ACCOUNT_PREFIX + anchorId)
}

internal actual fun isMigrationCompleteAnchored(anchorId: String, dir: Path, keyName: String): Boolean =
    IosStorageHardening.isDeviceOnlyAnchorPresent(COMPLETE_ANCHOR_ACCOUNT_PREFIX + anchorId)

@OptIn(ExperimentalForeignApi::class)
private fun lstatModeOrNull(path: String): Int? = memScoped {
    val st = alloc<stat>()
    if (lstat(path, st.ptr) == 0) {
        st.st_mode.toInt()
    } else if (errno == ENOENT) {
        null
    } else {
        throw DatabaseSecretKeyException("Failed to lstat database key path (errno=$errno)")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun assertNotSymlink(path: String, expectedType: Int, allowMissing: Boolean) {
    val mode = lstatModeOrNull(path)
    if (mode == null) {
        if (!allowMissing) {
            throw DatabaseSecretKeyException("Required database key path does not exist")
        }
        return
    }
    val fileType = mode and S_IFMT
    if (fileType == S_IFLNK) {
        throw DatabaseSecretKeyException("Refusing to follow symlinked database key path")
    }
    if (fileType != expectedType) {
        throw DatabaseSecretKeyException("Database key path has unexpected file type")
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun fullFsyncOrThrow(fd: Int, label: String) {
    if (fcntl(fd, F_FULLFSYNC) == 0) return
    if (fsync(fd) == 0) return
    throw DatabaseSecretKeyException("Failed to fsync $label (errno=$errno)")
}
