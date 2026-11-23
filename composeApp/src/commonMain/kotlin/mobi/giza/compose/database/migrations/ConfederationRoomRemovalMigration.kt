package mobi.giza.compose.database.migrations

import androidx.room3.DeleteColumn
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Schema 52: a confederation's storage stops hanging off its room (docs/confederation-room-removal.md,
 * Phase 1).
 *
 * `ConfederationSigningAttempt`'s foreign key moves from `ChatRoom` to `Confederation`, which Room
 * does by rebuilding the table, and `ConfederationSigningHeard` and `ConfederationCarry` (Phase 4,
 * folded in) arrive empty.
 *
 * Every event a confederation signed that sits in `GroupSignedEvent` under its id is copied into
 * `ConfederationEvent`, beside its charter and profiles (D8): a post existed nowhere else, and the
 * room it was filed under is going. A row already there -- a kind:0 filed by `recordProfile` --
 * is kept as it is. A post is filed as its own proposal, as `recordProfile` files a kind:0 with no
 * change behind it.
 *
 * Then the confederations' rooms go (Phase 7, folded in): `Confederation.roomCreator`, and every room
 * whose id is a confederation's, with what names it without a key onto it -- its Marmot group events,
 * their inner events and its commit results. Room runs a migration with foreign keys off, so nothing
 * cascades from the room's row here: [dropWithDependents] follows every key onto `ChatRoom`, and onto
 * what hangs off it, and deletes the children first. The feature has never been in a release, so
 * these are development devices' rooms only, and nothing is sent to their MLS groups: every member
 * drops them, and nobody is left to read a leave.
 */
@DeleteColumn(tableName = "Confederation", columnName = "roomCreator")
class ConfederationRoomRemovalMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(COPY_SIGNED_EVENTS)
        DROP_UNKEYED.forEach { connection.execSQL(it) }
        dropWithDependents(connection, "ChatRoom", "id IN $CONFEDERATIONS", path = emptySet())
    }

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
     * of them by a foreign key, however deep: the cascade a migration does not get. [path] stops a
     * cycle of keys from going round.
     */
    private fun dropWithDependents(connection: SQLiteConnection, table: String, where: String, path: Set<String>) {
        keysOnto(connection, table).filter { it.child !in path && it.child != table }.forEach { key ->
            val from = key.from.joinToString(", ") { "`$it`" }
            val to = key.to.joinToString(", ") { "`$it`" }
            val selected = if (key.from.size == 1) "$from IN (SELECT $to FROM `$table` WHERE $where)"
            else "($from) IN (SELECT $to FROM `$table` WHERE $where)"
            dropWithDependents(connection, key.child, selected, path + table)
        }
        connection.execSQL("DELETE FROM `$table` WHERE $where")
    }

    companion object {
        private const val CONFEDERATIONS = "(SELECT id FROM Confederation)"

        /** What names a confederation's room with no key onto it, deleted by hand (Phase 0, check 4). */
        private val DROP_UNKEYED = listOf(
            "DELETE FROM MarmotInnerEvent WHERE chatRoomId IN $CONFEDERATIONS",
            "DELETE FROM MarmotGroupEvent WHERE chatRoomId IN $CONFEDERATIONS",
            "DELETE FROM MarmotCommitResult WHERE chatRoomId IN $CONFEDERATIONS",
        )

        internal const val COPY_SIGNED_EVENTS =
            "INSERT OR IGNORE INTO ConfederationEvent (id, kind, pubKey, proposalId, eventCreatedAt, eventJson, receivedAt, confederationId) " +
                "SELECT g.id, g.kind, g.publicKey, g.id, g.createdAt, " +
                "json_object('id', g.id, 'pubkey', g.publicKey, 'created_at', g.createdAt, 'kind', g.kind, " +
                "'tags', json(g.tags), 'content', g.content, 'sig', g.signature), " +
                "g.savedAt, g.chatRoomId " +
                "FROM GroupSignedEvent g WHERE g.chatRoomId IN (SELECT id FROM Confederation) AND g.publicKey = g.chatRoomId"
    }
}
