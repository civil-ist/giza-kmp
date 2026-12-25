package mobi.giza.compose.database.builder

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL

/**
 * Opens every connection with `PRAGMA secure_delete = ON` (and, for file-backed databases, enforces
 * `PRAGMA synchronous = FULL`), so:
 *
 * 1. **Deleted secret zeroing (`secure_delete = ON`):** Content SQLite frees -- a row deleted, a
 *    column overwritten with something shorter -- is zeroed in the page rather than left there
 *    until the space happens to be reused.
 *
 *    The secret this is for is a FROST share. `DkgSession.secretShare` sits in `aux.db`, and
 *    rotating a group's shares (docs/frost-share-refresh.md) ends with this device deleting the old
 *    one. Without this, that delete is a promise the file does not keep: the old share stays in a
 *    free block of the page, readable by anything that gets the file.
 *
 *    It is not encryption at rest (see `DatabaseSecretCipherHolder` / `DatabaseSecretMigration`).
 *    It only makes sure that what this app deletes is gone from the database file; it says nothing
 *    about what was copied out of it before. See [mobi.giza.compose.database.GizaDatabase.scrubFreedPages]
 *    for the write-ahead log, which keeps old page images of its own.
 *
 * 2. **Power-loss epoch durability (`PRAGMA synchronous = FULL` on file-backed DBs):**
 *    Room 3's `BaseRoomConnectionManager.configureSynchronousFlag` defaults WAL-mode connections to
 *    `PRAGMA synchronous = NORMAL` (`1`) *after* `SQLiteDriver.open()` returns. Under `NORMAL` in
 *    WAL mode, SQLite `COMMIT` writes frames to `-wal` without calling `fsync()`, leaving them in
 *    the OS page cache until a checkpoint. Meanwhile, `DatabaseStateRollbackGuard` durably
 *    `fsync()`s the out-of-DB monotonic anchor (`aux-db-state-epoch.anchor` on Desktop, or OS
 *    Keychain/AndroidKeyStore) in `commitPlatformStateEpochAdvance(C+1)` immediately after SQLite
 *    `COMMIT` returns. On an abrupt OS reboot or power loss between `COMMIT` and WAL checkpoint,
 *    `aux.db` can revert to `dbEpoch = C` while the external anchor is already steady-state
 *    `platformEpoch = C+1`, tripping `DatabaseStateRollbackException` on next launch.
 *
 *    Enforcing `PRAGMA synchronous = FULL` (`2`) ensures SQLite calls `fsync()` on the WAL during
 *    every `COMMIT` before returning, preserving the invariant that `dbEpoch = C+1` is durable on
 *    disk before `C` is retired in external platform storage. (`FULL` is used rather than `EXTRA`
 *    (`3`) because in WAL mode SQLite treats `EXTRA` identically to `FULL`; `EXTRA` only adds
 *    directory syncs for rollback-journal unlinks in `DELETE` journal mode.)
 *
 * Both pragmas are per connection, and Room keeps a pool of them whose connections are each
 * reconfigured via `configureSynchronousFlag`, which is why `open()` sets both initially AND
 * [HardeningSQLiteConnection] clamps any subsequent `PRAGMA synchronous` downgrade on file-backed
 * connections back to `FULL`.
 */
class SecureDeleteDriver(
    private val delegate: SQLiteDriver,
    private val onOpenPolicyCheck: ((isFileBacked: Boolean) -> Unit)? = null,
) : SQLiteDriver {
    override val hasConnectionPool: Boolean get() = delegate.hasConnectionPool

    override fun open(fileName: String): SQLiteConnection {
        val isFileBacked = fileName.isNotBlank() && fileName != ":memory:"
        onOpenPolicyCheck?.invoke(isFileBacked)
        val connection = delegate.open(fileName)
        try {
            connection.execSQL("PRAGMA secure_delete = ON")
            if (isFileBacked) {
                connection.execSQL("PRAGMA synchronous = FULL")
                hardenDatabaseFilesAfterOpen(fileName)
            }
        } catch (t: Throwable) {
            connection.close()
            throw t
        }
        return if (isFileBacked) {
            HardeningSQLiteConnection(connection, fileName)
        } else {
            connection
        }
    }
}

/**
 * Wraps a file-backed [SQLiteConnection] so:
 * 1. SQLite sidecars (`-wal`, `-shm`, `-journal`) materialized or recreated *after* `open()` (for
 *    example on WAL activation or the first write on a fresh install) are hardened immediately
 *    instead of waiting for a future restart.
 * 2. Room 3's per-connection WAL initialization (`PRAGMA synchronous = NORMAL`) and any other
 *    `PRAGMA synchronous` downgrade on `main` are upgraded to `PRAGMA synchronous = FULL` so WAL
 *    commits always `fsync()` before out-of-DB monotonic epoch commits retire the prior epoch.
 */
private class HardeningSQLiteConnection(
    private val delegate: SQLiteConnection,
    private val fileName: String,
) : SQLiteConnection by delegate {
    override fun prepare(sql: String): SQLiteStatement {
        val effectiveSql = enforceSynchronousFullSql(sql)
        // Harden immediately after every sqlite3_prepare_v2 attempt (including unstepped or
        // failing SELECTs): after a clean WAL close/reopen, sqlite3_prepare_v2 itself recreates
        // -wal and -shm sidecars under the process umask before step() is ever invoked.
        var primaryError: Throwable? = null
        val statement = try {
            delegate.prepare(effectiveSql)
        } catch (t: Throwable) {
            primaryError = t
            null
        }
        try {
            hardenDatabaseFilesAfterOpen(fileName)
        } catch (hardenError: Throwable) {
            if (primaryError != null) {
                primaryError.addSuppressed(hardenError)
            } else {
                runCatching { statement?.close() }
                throw hardenError
            }
        }
        if (primaryError != null) throw primaryError
        return HardeningSQLiteStatement(statement!!, fileName, isReadOnly = isReadOnlySql(effectiveSql))
    }

    override fun close() {
        var primaryError: Throwable? = null
        try {
            delegate.close()
        } catch (t: Throwable) {
            primaryError = t
        }
        try {
            hardenDatabaseFilesAfterOpen(fileName)
        } catch (hardenError: Throwable) {
            if (primaryError != null) {
                primaryError.addSuppressed(hardenError)
            } else {
                throw hardenError
            }
        }
        if (primaryError != null) throw primaryError
    }
}

private class HardeningSQLiteStatement(
    private val delegate: SQLiteStatement,
    private val fileName: String,
    private val isReadOnly: Boolean,
) : SQLiteStatement by delegate {
    private var hardenedFirstReadStep = false

    override fun step(): Boolean {
        var primaryError: Throwable? = null
        val hasRow = try {
            delegate.step()
        } catch (t: Throwable) {
            primaryError = t
            false
        }
        // Write/PRAGMA statements harden on every step(); read-only SELECT/EXPLAIN statements
        // already hardened in prepare() and harden once on their first step() (avoiding per-row
        // stat storms on large result sets while still covering sidecar creation on first page read).
        val shouldHarden = !isReadOnly || !hardenedFirstReadStep
        if (shouldHarden) {
            try {
                hardenDatabaseFilesAfterOpen(fileName)
                if (isReadOnly) hardenedFirstReadStep = true
            } catch (hardenError: Throwable) {
                if (primaryError != null) {
                    primaryError.addSuppressed(hardenError)
                } else {
                    throw hardenError
                }
            }
        }
        if (primaryError != null) throw primaryError
        return hasRow
    }

    override fun close() {
        var primaryError: Throwable? = null
        try {
            delegate.close()
        } catch (t: Throwable) {
            primaryError = t
        }
        try {
            hardenDatabaseFilesAfterOpen(fileName)
        } catch (hardenError: Throwable) {
            if (primaryError != null) {
                primaryError.addSuppressed(hardenError)
            } else {
                throw hardenError
            }
        }
        if (primaryError != null) throw primaryError
    }
}

internal fun enforceSynchronousFullSql(sql: String): String {
    val normalized = stripLeadingSqlCommentsAndWhitespace(sql)
    if (normalized.isEmpty()) return sql
    val kwEnd = normalized.indexOfFirst { !(it.isLetter() || it == '_') }.let {
        if (it < 0) normalized.length else it
    }
    if (!normalized.substring(0, kwEnd).equals("PRAGMA", ignoreCase = true)) return sql

    val afterKeyword = normalized.substring(kwEnd)
    var cursor = stripLeadingSqlCommentsAndWhitespace(afterKeyword)
    if (cursor.length == afterKeyword.length) return sql

    val (firstIdent, afterFirst) = readSqlIdentifier(cursor) ?: return sql
    cursor = stripLeadingSqlCommentsAndWhitespace(afterFirst)
    if (cursor.startsWith(".")) {
        if (!firstIdent.equals("main", ignoreCase = true)) return sql
        cursor = stripLeadingSqlCommentsAndWhitespace(cursor.substring(1))
        val (pragmaName, afterPragma) = readSqlIdentifier(cursor) ?: return sql
        if (!pragmaName.equals("synchronous", ignoreCase = true)) return sql
        cursor = stripLeadingSqlCommentsAndWhitespace(afterPragma)
    } else if (!firstIdent.equals("synchronous", ignoreCase = true)) {
        return sql
    }

    if (cursor.isEmpty() || cursor.startsWith(";")) return sql

    val rawValue = when {
        cursor.startsWith("=") -> {
            val rhs = stripLeadingSqlCommentsAndWhitespace(cursor.substring(1))
            readPragmaValueToken(rhs) ?: return sql
        }
        cursor.startsWith("(") -> {
            val inside = stripLeadingSqlCommentsAndWhitespace(cursor.substring(1))
            val token = readPragmaValueToken(inside) ?: return sql
            token
        }
        else -> return sql
    }

    return when (rawValue.uppercase()) {
        "FULL", "2", "EXTRA", "3" -> sql
        else -> "PRAGMA synchronous = FULL"
    }
}

private fun readSqlIdentifier(sql: String): Pair<String, String>? {
    if (sql.isEmpty()) return null
    val open = sql[0]
    if (open == '"' || open == '`' || open == '[') {
        val close = if (open == '[') ']' else open
        val sb = StringBuilder()
        var i = 1
        while (i < sql.length) {
            val c = sql[i]
            if (c == close) {
                if (close != ']' && i + 1 < sql.length && sql[i + 1] == close) {
                    sb.append(close)
                    i += 2
                    continue
                }
                return sb.toString() to sql.substring(i + 1)
            }
            sb.append(c)
            i++
        }
        return null
    }
    if (!(open.isLetter() || open == '_')) return null
    val end = sql.indexOfFirst { !(it.isLetterOrDigit() || it == '_') }.let {
        if (it < 0) sql.length else it
    }
    return sql.substring(0, end) to sql.substring(end)
}

private fun readPragmaValueToken(sql: String): String? {
    if (sql.isEmpty()) return null
    val open = sql[0]
    if (open == '\'' || open == '"' || open == '`' || open == '[') {
        val close = if (open == '[') ']' else open
        val sb = StringBuilder()
        var i = 1
        while (i < sql.length) {
            val c = sql[i]
            if (c == close) {
                if (close != ']' && i + 1 < sql.length && sql[i + 1] == close) {
                    sb.append(close)
                    i += 2
                    continue
                }
                return sb.toString()
            }
            sb.append(c)
            i++
        }
        return null
    }
    val end = sql.indexOfFirst {
        it.isWhitespace() || it == ';' || it == ',' || it == ')' || it == '-' || it == '/'
    }.let { if (it < 0) sql.length else it }
    if (end == 0) return null
    return sql.substring(0, end)
}

internal fun isReadOnlySql(sql: String): Boolean {
    val normalized = stripLeadingSqlCommentsAndWhitespace(sql)
    if (normalized.isEmpty()) return true
    val keyword = normalized.takeWhile { it.isLetter() || it == '_' }.uppercase()
    if (keyword == "SELECT" || keyword == "EXPLAIN") return true
    if (keyword == "PRAGMA") {
        val rest = normalized.substring(keyword.length).trimStart().lowercase()
        return !(rest.startsWith("journal_mode") || rest.startsWith("wal_checkpoint"))
    }
    return false
}

private fun stripLeadingSqlCommentsAndWhitespace(sql: String): String {
    var i = 0
    val n = sql.length
    while (i < n) {
        when {
            sql[i].isWhitespace() -> i++
            sql.startsWith("--", startIndex = i) -> {
                val nl = sql.indexOf('\n', startIndex = i + 2)
                if (nl < 0) return ""
                i = nl + 1
            }
            sql.startsWith("/*", startIndex = i) -> {
                val end = sql.indexOf("*/", startIndex = i + 2)
                if (end < 0) return ""
                i = end + 2
            }
            else -> return sql.substring(i)
        }
    }
    return ""
}

/**
 * Platform hook invoked when a file-backed SQLite connection is opened and after statements that
 * can materialize or recreate database sidecars (`-wal`, `-shm`, `-journal`), so sidecars inherit
 * the same filesystem permission / backup-exclusion hardening as the primary database file.
 */
internal expect fun hardenDatabaseFilesAfterOpen(fileName: String)
