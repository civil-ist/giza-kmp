package mobi.giza.compose.database.builder

/**
 * Crash-safe migration of a SQLite database (`aux.db`) and its sidecars (`-wal`, `-shm`,
 * `-journal`) from a legacy path into a dedicated protected subdirectory.
 *
 * Ordering invariant:
 * 1. Sidecars (`-wal`, `-shm`, `-journal`) are moved **before** the main database file (`aux.db`).
 * 2. Moving `aux.db` is the atomic commit point:
 *    - If the process crashes after moving any subset of sidecars (before `aux.db` moves),
 *      `legacyDbPath` still exists and `newDbPath` does not. On restart, migration resumes,
 *      keeps already-moved sidecars at `newDbPath + suffix`, moves any remaining sidecars,
 *      and finally moves `aux.db` — preserving every committed WAL/journal page.
 *    - If a move fails mid-migration (even after resuming from an earlier crash), all sidecars
 *      present at `newDbPath + suffix` are rolled back to `legacyDbPath + suffix`. If a critical
 *      sidecar (`-wal` or `-journal`) cannot be rolled back, migration fails closed with
 *      [IllegalStateException] rather than opening `legacyDbPath` without its WAL/journal.
 *    - If `newDbPath` already exists while `legacyDbPath` is absent, any orphaned legacy sidecar
 *      missing at `newDbPath + suffix` is swept into place before SQLite opens `newDbPath`.
 */
internal object DatabaseDirectoryMigration {
    internal val SIDECAR_SUFFIXES: List<String> = listOf("-wal", "-shm", "-journal")
    private val CRITICAL_SIDECAR_SUFFIXES: Set<String> = setOf("-wal", "-journal")

    interface FileOps {
        fun exists(path: String): Boolean
        fun move(srcPath: String, dstPath: String): Boolean
    }

    /**
     * Migrates [legacyDbPath] (and its sidecars) to [newDbPath] if needed and returns the
     * database path that is safe to open.
     */
    fun migrateLegacyDatabaseIfNeeded(
        legacyDbPath: String,
        newDbPath: String,
        ops: FileOps,
        onWarning: (String) -> Unit = {},
    ): String {
        val newExists = ops.exists(newDbPath)
        val legacyExists = ops.exists(legacyDbPath)

        // Crash recovery / sweep: if the main DB is already at newDbPath and legacyDbPath is gone,
        // move any orphaned legacy sidecar that is missing at newDbPath before SQLite opens it.
        if (newExists && !legacyExists) {
            for (suffix in SIDECAR_SUFFIXES) {
                val src = legacyDbPath + suffix
                val dst = newDbPath + suffix
                if (ops.exists(src) && !ops.exists(dst)) {
                    if (!ops.move(src, dst)) {
                        onWarning("Failed to recover orphaned legacy SQLite sidecar $suffix")
                        if (suffix in CRITICAL_SIDECAR_SUFFIXES) {
                            throw IllegalStateException(
                                "Cannot open migrated database while legacy sidecar $suffix could not be moved"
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

        // Migrate sidecars FIRST, then the main DB file LAST (atomic commit point).
        var migrationFailed = false
        for (suffix in SIDECAR_SUFFIXES) {
            val src = legacyDbPath + suffix
            val dst = newDbPath + suffix
            if (!ops.exists(src)) {
                // Either the sidecar never existed or was already moved in a prior crashed attempt.
                continue
            }
            if (ops.exists(dst)) {
                onWarning("Refusing to overwrite existing destination SQLite sidecar $suffix during migration")
                migrationFailed = true
                break
            }
            if (!ops.move(src, dst)) {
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
            for (suffix in SIDECAR_SUFFIXES.asReversed()) {
                val src = legacyDbPath + suffix
                val dst = newDbPath + suffix
                if (ops.exists(dst) && !ops.exists(src)) {
                    if (!ops.move(dst, src) && suffix in CRITICAL_SIDECAR_SUFFIXES) {
                        criticalRollbackFailed = true
                    }
                }
            }
            if (criticalRollbackFailed) {
                throw IllegalStateException(
                    "Database migration failed and could not roll back critical SQLite sidecars"
                )
            }
            return legacyDbPath
        }

        return newDbPath
    }
}
