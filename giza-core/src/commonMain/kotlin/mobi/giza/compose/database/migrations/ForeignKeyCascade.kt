package mobi.giza.compose.database.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * The cascade a migration does not get. Room runs a migration with foreign keys off, so deleting a row
 * there deletes nothing that hangs off it; [dropWithDependents] follows every key onto a table, and onto
 * what hangs off that, and deletes the children first. Lifted from `ConfederationRoomRemovalMigration`
 * (docs/confederation-room-removal.md, Phase 7) for `ConfederationCeremonyInboxMigration`
 * (docs/confederation-dkg-inboxes.md, Phase 7), which both drop rooms.
 */
internal object ForeignKeyCascade {
    /** One foreign key: [child]'s [from] columns onto [parent]'s [to] columns. */
    private data class Key(val child: String, val parent: String, val from: List<String>, val to: List<String>)

    private fun keysOnto(connection: SQLiteConnection, parent: String): List<Key> {
        val tables = connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%'").use { statement ->
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
        return tables.flatMap { child ->
            connection.prepare("PRAGMA foreign_key_list(`$child`)").use { statement ->
                // id, seq, table, from, to, ...: one row a column, rows of one key sharing an id.
                val rows = buildList { while (statement.step()) add(Triple(statement.getLong(0), statement.getText(2), statement.getText(3) to statement.getText(4))) }
                rows.filter { it.second == parent }.groupBy { it.first }.values.map { columns ->
                    Key(child, parent, columns.map { it.third.first }, columns.map { it.third.second })
                }
            }
        }
    }

    /**
     * Deletes the rows of [table] that [where] selects, and before them every row that hangs off one
     * of them by a foreign key, however deep. [path] stops a cycle of keys from going round.
     */
    fun dropWithDependents(connection: SQLiteConnection, table: String, where: String, path: Set<String> = emptySet()) {
        keysOnto(connection, table).filter { it.child !in path && it.child != table }.forEach { key ->
            val from = key.from.joinToString(", ") { "`$it`" }
            val to = key.to.joinToString(", ") { "`$it`" }
            val selected = if (key.from.size == 1) "$from IN (SELECT $to FROM `$table` WHERE $where)"
            else "($from) IN (SELECT $to FROM `$table` WHERE $where)"
            dropWithDependents(connection, key.child, selected, path + table)
        }
        connection.execSQL("DELETE FROM `$table` WHERE $where")
    }
}
