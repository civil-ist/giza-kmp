package mobi.giza.compose.database.builder

import mobi.giza.compose.security.DatabaseSecretKeyStore

/**
 * Crash-safe migration of a SQLite database (`aux.db`), its sidecars (`-wal`, `-shm`,
 * `-journal`), and its sibling encrypted DEK file (`aux-db-dek.enc`) from a legacy path
 * into a dedicated protected subdirectory.
 *
 * Ordering invariant:
 * 1. Companion files (`-wal`, `-shm`, `-journal`, and `aux-db-dek.enc`) are moved **before**
 *    the main database file (`aux.db`).
 * 2. Moving `aux.db` is the atomic commit point:
 *    - If the process crashes after moving any subset of companion files (before `aux.db` moves),
 *      `legacyDbPath` still exists and `newDbPath` does not. On restart, migration resumes,
 *      keeps already-moved companion files at the destination, moves any remaining ones,
 *      and finally moves `aux.db` — preserving every committed WAL/journal page and the DEK.
 *    - If a move fails mid-migration (even after resuming from an earlier crash), all companion
 *      files present at the destination are rolled back to the legacy directory. If a critical
 *      companion (`-wal`, `-journal`, or `aux-db-dek.enc`) cannot be rolled back, migration fails
 *      closed with [IllegalStateException] rather than opening `legacyDbPath` without its WAL,
 *      journal, or DEK.
 *    - If `newDbPath` already exists while `legacyDbPath` is absent, any orphaned legacy companion
 *      missing at the destination is swept into place before SQLite opens `newDbPath`.
 */
internal object DatabaseDirectoryMigration {
    internal val SIDECAR_SUFFIXES: List<String> = listOf("-wal", "-shm", "-journal")
    private val CRITICAL_SIDECAR_SUFFIXES: Set<String> = setOf("-wal", "-journal")

    interface FileOps {
        fun exists(path: String): Boolean
        fun move(srcPath: String, dstPath: String): Boolean
    }

    private data class CompanionFile(
        val label: String,
        val legacyPath: String,
        val newPath: String,
        val critical: Boolean,
    )

    private fun companionFiles(legacyDbPath: String, newDbPath: String): List<CompanionFile> {
        val sidecars = SIDECAR_SUFFIXES.map { suffix ->
            CompanionFile(
                label = "SQLite sidecar $suffix",
                legacyPath = legacyDbPath + suffix,
                newPath = newDbPath + suffix,
                critical = suffix in CRITICAL_SIDECAR_SUFFIXES,
            )
        }
        val dekFile = CompanionFile(
            label = DatabaseSecretKeyStore.FILE_NAME,
            legacyPath = siblingPath(legacyDbPath, DatabaseSecretKeyStore.FILE_NAME),
            newPath = siblingPath(newDbPath, DatabaseSecretKeyStore.FILE_NAME),
            critical = true,
        )
        return sidecars + dekFile
    }

    private fun siblingPath(dbPath: String, siblingFileName: String): String {
        val idx = maxOf(dbPath.lastIndexOf('/'), dbPath.lastIndexOf('\\'))
        return if (idx >= 0) dbPath.substring(0, idx + 1) + siblingFileName else siblingFileName
    }

    /**
     * Migrates [legacyDbPath] (and its sidecars + `aux-db-dek.enc`) to [newDbPath] if needed and
     * returns the database path that is safe to open.
     */
    fun migrateLegacyDatabaseIfNeeded(
        legacyDbPath: String,
        newDbPath: String,
        ops: FileOps,
        onWarning: (String) -> Unit = {},
    ): String {
        val newExists = ops.exists(newDbPath)
        val legacyExists = ops.exists(legacyDbPath)
        val companions = companionFiles(legacyDbPath, newDbPath)

        // Crash recovery / sweep: if the main DB is already at newDbPath and legacyDbPath is gone,
        // move any orphaned legacy companion (sidecar or DEK) missing at destination before SQLite opens it.
        if (newExists && !legacyExists) {
            for (companion in companions) {
                if (ops.exists(companion.legacyPath) && !ops.exists(companion.newPath)) {
                    if (!ops.move(companion.legacyPath, companion.newPath)) {
                        onWarning("Failed to recover orphaned legacy ${companion.label}")
                        if (companion.critical) {
                            throw IllegalStateException(
                                "Cannot open migrated database while legacy ${companion.label} could not be moved"
                            )
                        }
                    }
                }
            }
            return newDbPath
        }

        if (newExists || !legacyExists) {
            return newDbPath
        }

        // Migrate companion files FIRST, then the main DB file LAST (atomic commit point).
        var migrationFailed = false
        for (companion in companions) {
            if (!ops.exists(companion.legacyPath)) {
                // Either the file never existed or was already moved in a prior crashed attempt.
                continue
            }
            if (ops.exists(companion.newPath)) {
                onWarning("Refusing to overwrite existing destination ${companion.label} during migration")
                migrationFailed = true
                break
            }
            if (!ops.move(companion.legacyPath, companion.newPath)) {
                migrationFailed = true
                break
            }
        }

        if (!migrationFailed && !ops.move(legacyDbPath, newDbPath)) {
            migrationFailed = true
        }

        if (migrationFailed) {
            onWarning("Failed to migrate legacy database files; rolling back to legacy path")
            var criticalRollbackFailed = false
            for (companion in companions.asReversed()) {
                if (ops.exists(companion.newPath) && !ops.exists(companion.legacyPath)) {
                    if (!ops.move(companion.newPath, companion.legacyPath) && companion.critical) {
                        criticalRollbackFailed = true
                    }
                }
            }
            if (criticalRollbackFailed) {
                throw IllegalStateException(
                    "Database migration failed and could not roll back critical database companion files"
                )
            }
            return legacyDbPath
        }

        return newDbPath
    }
}
