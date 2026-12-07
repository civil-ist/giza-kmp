package mobi.giza.bridge

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class IdentityQuarantineJournal(
    @SerialName("target_owner_pubkey") val targetOwnerPubkey: String,
    @SerialName("previous_owner_tag") val previousOwnerTag: String,
    @SerialName("quarantine_dir_name") val quarantineDirName: String,
    val files: List<String>,
)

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
            fsyncDirectoryStrict(dir)
            onDirSynced?.invoke(dir)
        } catch (err: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw err
        }
    }

    private const val QUARANTINE_JOURNAL_NAME = ".identity-quarantine-journal.json"
    private val journalJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    internal var onDirectoryFsyncedForTest: ((Path) -> Unit)? = null
    internal var directoryFsyncImplForTest: ((Path) -> Unit)? = null

    /**
     * Crash-resumable multi-file identity quarantine:
     *  1. Persist and `fsync` a durable rotation journal BEFORE moving the first file.
     *  2. Move every listed regular file that still exists in [stateDir] into
     *     `quarantined-identities/<quarantineDirName>/` and `fsync` directories after each move.
     *  3. Delete and `fsync` the journal ONLY after every listed file has been moved out of
     *     [stateDir].
     *
     * Calling [resumeQuarantineIfPresent] at startup before loading or migrating any store files
     * completes any rotation interrupted by a crash at any prefix of the move list.
     */
    private fun isQuarantinableEntry(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.isSymbolicLink(path)) {
            throw IllegalStateException("Refusing to quarantine symbolic link: $path")
        }
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    }

    internal fun quarantineFilesCrashSafe(
        stateDir: Path,
        targetOwnerPubkey: String,
        previousOwnerTag: String,
        files: List<Path>,
        onProgressForTest: ((stage: String, movedCount: Int) -> Unit)? = null,
    ): Path? {
        val fileNames = files.mapNotNull { it.fileName?.toString() }.distinct()
        val hasAnyExisting = fileNames.any { name ->
            val p = stateDir.resolve(name).normalize()
            p.parent == stateDir.normalize() && isQuarantinableEntry(p)
        }
        if (!hasAnyExisting) return null

        val safeTag = previousOwnerTag
            .lowercase()
            .replace(Regex("[^a-z0-9_-]"), "")
            .ifBlank { "unknown" }
            .take(32)
        val quarantineRoot = stateDir.resolve("quarantined-identities")
        Files.createDirectories(quarantineRoot)
        runCatching {
            Files.setPosixFilePermissions(quarantineRoot, PosixFilePermissions.fromString("rwx------"))
        }
        val baseName = "$safeTag-${System.currentTimeMillis()}"
        var dirName = baseName
        var suffix = 1
        while (Files.exists(quarantineRoot.resolve(dirName))) {
            dirName = "$baseName-$suffix"
            suffix += 1
        }

        val journal = IdentityQuarantineJournal(
            targetOwnerPubkey = targetOwnerPubkey.lowercase(),
            previousOwnerTag = safeTag,
            quarantineDirName = dirName,
            files = fileNames,
        )
        val journalPath = stateDir.resolve(QUARANTINE_JOURNAL_NAME)
        atomicWriteDurable(
            dir = stateDir,
            target = journalPath,
            tmpPrefix = ".identity-quarantine-journal.",
            content = journalJson.encodeToString(journal),
        )
        onProgressForTest?.invoke("__journal__", 0)
        return executeAndClearQuarantineJournal(stateDir, journal, onProgressForTest)
    }

    internal fun resumeQuarantineIfPresent(
        stateDir: Path,
        onProgressForTest: ((stage: String, movedCount: Int) -> Unit)? = null,
    ): Path? {
        val journalPath = stateDir.resolve(QUARANTINE_JOURNAL_NAME)
        if (!Files.exists(journalPath)) return null
        if (!Files.isRegularFile(journalPath)) {
            throw IllegalStateException("Identity quarantine journal is not a regular file: $journalPath")
        }
        val journal = journalJson.decodeFromString<IdentityQuarantineJournal>(Files.readString(journalPath))
        return executeAndClearQuarantineJournal(stateDir, journal, onProgressForTest)
    }

    private fun executeAndClearQuarantineJournal(
        stateDir: Path,
        journal: IdentityQuarantineJournal,
        onProgressForTest: ((stage: String, movedCount: Int) -> Unit)?,
    ): Path {
        val quarantineRoot = stateDir.resolve("quarantined-identities")
        Files.createDirectories(quarantineRoot)
        runCatching {
            Files.setPosixFilePermissions(quarantineRoot, PosixFilePermissions.fromString("rwx------"))
        }
        val quarantineDir = quarantineRoot.resolve(journal.quarantineDirName).normalize()
        require(quarantineDir.parent == quarantineRoot) {
            "Invalid quarantine directory name: ${journal.quarantineDirName}"
        }
        Files.createDirectories(quarantineDir)
        runCatching {
            Files.setPosixFilePermissions(quarantineDir, PosixFilePermissions.fromString("rwx------"))
        }
        // Persist directory entries for `quarantined-identities/` and `quarantineDir` BEFORE
        // the first rename so a power failure after moving a file can never remove the source
        // from `stateDir` while losing `quarantineDir` from `quarantineRoot`.
        fsyncDirectoryStrict(stateDir)
        fsyncDirectoryStrict(quarantineRoot)
        fsyncDirectoryStrict(quarantineDir)
        var moved = 0
        for (fileName in journal.files) {
            val source = stateDir.resolve(fileName).normalize()
            if (source.parent != stateDir.normalize()) continue
            if (!isQuarantinableEntry(source)) continue
            val destination = quarantineDir.resolve(fileName)
            try {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            moved += 1
            fsyncDirectoryStrict(quarantineDir)
            fsyncDirectoryStrict(stateDir)
            onProgressForTest?.invoke(fileName, moved)
        }
        fsyncDirectoryStrict(quarantineRoot)
        Files.deleteIfExists(stateDir.resolve(QUARANTINE_JOURNAL_NAME))
        fsyncDirectoryStrict(stateDir)
        return quarantineDir
    }

    /**
     * Strictly fsyncs [dir] on POSIX filesystems so callers never clear recovery/compaction
     * bookkeeping after a failed directory open or `force(true)`. Non-POSIX filesystems (such as
     * Windows) skip without invoking [onDirectoryFsyncedForTest].
     */
    internal fun fsyncDirectoryStrict(dir: Path) {
        val testImpl = directoryFsyncImplForTest
        if (testImpl != null) {
            testImpl.invoke(dir)
            onDirectoryFsyncedForTest?.invoke(dir)
            return
        }
        val supportsPosix = runCatching {
            dir.fileSystem.supportedFileAttributeViews().contains("posix")
        }.getOrDefault(false)
        try {
            FileChannel.open(dir, StandardOpenOption.READ).use { dirChannel ->
                dirChannel.force(true)
            }
            onDirectoryFsyncedForTest?.invoke(dir)
        } catch (err: UnsupportedOperationException) {
            if (supportsPosix) throw err
        } catch (err: AccessDeniedException) {
            if (supportsPosix) throw err
        }
    }

    internal fun fsyncDirectoryBestEffort(dir: Path) {
        runCatching {
            fsyncDirectoryStrict(dir)
        }
    }
}
