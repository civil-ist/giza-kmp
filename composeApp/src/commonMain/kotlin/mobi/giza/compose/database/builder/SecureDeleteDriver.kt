package mobi.giza.compose.database.builder

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL

/**
 * Opens every connection with `PRAGMA secure_delete = ON`, so content SQLite frees -- a row
 * deleted, a column overwritten with something shorter -- is zeroed in the page rather than left
 * there until the space happens to be reused.
 *
 * The secret this is for is a FROST share. `DkgSession.secretShare` sits in `aux.db` as plaintext
 * hex, and rotating a group's shares (docs/frost-share-refresh.md) ends with this device deleting
 * the old one. Without this, that delete is a promise the file does not keep: the old share stays
 * in a free block of the page, readable by anything that gets the file.
 *
 * The pragma is per connection, and Room keeps a pool of them, which is why it is set here, where
 * every connection is born, rather than once in a `RoomDatabase.Callback`: a callback sees one
 * connection, and a delete run on another would not be secure.
 *
 * It is not encryption at rest, which the database still lacks. It only makes sure that what this
 * app deletes is gone from the database file; it says nothing about what was copied out of it
 * before. See [mobi.giza.compose.database.GizaDatabase.scrubFreedPages] for the write-ahead log,
 * which keeps old page images of its own.
 */
class SecureDeleteDriver(private val delegate: SQLiteDriver) : SQLiteDriver {
    override val hasConnectionPool: Boolean get() = delegate.hasConnectionPool

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        val isFileBacked = fileName.isNotBlank() && fileName != ":memory:"
        try {
            connection.execSQL("PRAGMA secure_delete = ON")
            if (isFileBacked) {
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
 * Wraps a file-backed [SQLiteConnection] so SQLite sidecars (`-wal`, `-shm`, `-journal`)
 * materialized or recreated *after* `open()` (for example on WAL activation or the first write
 * on a fresh install) are hardened immediately instead of waiting for a future restart.
 */
private class HardeningSQLiteConnection(
    private val delegate: SQLiteConnection,
    private val fileName: String,
) : SQLiteConnection by delegate {
    override fun prepare(sql: String): SQLiteStatement {
        // Wrap all statements (including read-only SELECT/EXPLAIN) on file-backed connections:
        // after a clean WAL close/reopen, even a read-only SELECT causes SQLite to recreate
        // -wal and -shm sidecars under the process umask.
        val statement = delegate.prepare(sql)
        return HardeningSQLiteStatement(statement, fileName)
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
) : SQLiteStatement by delegate {
    override fun step(): Boolean {
        var primaryError: Throwable? = null
        val hasRow = try {
            delegate.step()
        } catch (t: Throwable) {
            primaryError = t
            false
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

internal fun shouldHardenAfterSql(sql: String): Boolean {
    val normalized = stripLeadingSqlCommentsAndWhitespace(sql)
    if (normalized.isEmpty()) return false
    val keyword = normalized.takeWhile { it.isLetter() || it == '_' }.uppercase()
    if (keyword == "SELECT" || keyword == "EXPLAIN") return false
    if (keyword == "PRAGMA") {
        val rest = normalized.substring(keyword.length).trimStart().lowercase()
        return rest.startsWith("journal_mode") || rest.startsWith("wal_checkpoint")
    }
    return true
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
