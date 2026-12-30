package mobi.giza.compose.database.migrations

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v76: a room's parentage moves off two `GroupKeyState` columns onto `GroupKeyStateParent`, so a
 * key state can name every group it is a subgroup of (docs/giza-library.md, 9a). Mantra lets a
 * second group adopt a subgroup, and a rotation that rebuilt the state from one parent would drop
 * the other on every Mantra device in the group.
 *
 * Not an `AutoMigration`. Room can create the table and drop the columns, but it cannot copy
 * between them, and this migration is about the copy. Ported from Mantra's `MIGRATION_20_21`.
 *
 * ### Every existing lineage is a set of one
 *
 * A key state here could only ever carry one parent, so each row with a parentage becomes one
 * row in the new table, and nothing is lost. Rows with none -- every top-level group -- add
 * nothing, which is what "nobody's child" looks like now: no rows rather than a null.
 *
 * The `WHERE` takes both halves. `GroupKeyStateManager.stateFrom` has always dropped a state
 * carrying half a claim, so such a row should not exist; but this is the one moment the data is
 * reshaped rather than re-derived, and a half copied forward would be a parent whose certificate
 * is the string "null". Left behind, the state still says what the room signs with.
 *
 * ### `ChatRoom.parentChatRoomId` goes, uncopied
 *
 * A cache of the verified value, written as a subgroup's room was created and read only by
 * `ChatRoomDao.observeByParentChatRoomId`, which now reads the lineage. Kept, it would hold one
 * of several parents: a cache that is wrong.
 *
 * ### `DROP COLUMN` rather than a table rebuild
 *
 * Rebuilding a table -- create, copy, drop, rename -- is unsafe here, and quietly so.
 * `GroupKeyStateParent` references `GroupKeyState` `ON DELETE CASCADE`, and `DROP TABLE` fires
 * cascades: it would delete every row this migration had just written. Dropping `ChatRoom` would
 * be far worse, since most of the schema cascades off it. `ALTER TABLE ... DROP COLUMN` needs
 * SQLite 3.35 and a column free of indices and constraints; all three columns are, and
 * `getRoomDatabase` pins `BundledSQLiteDriver`, so the SQLite version is the library's own.
 */
val MIGRATION_75_76 = object : Migration(75, 76) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `GroupKeyStateParent` (" +
                "`chatRoomId` TEXT NOT NULL, " +
                "`parentChatRoomId` TEXT NOT NULL, " +
                "`birthCertificateJson` TEXT NOT NULL, " +
                "PRIMARY KEY(`chatRoomId`, `parentChatRoomId`), " +
                "FOREIGN KEY(`chatRoomId`) REFERENCES `GroupKeyState`(`chatRoomId`) " +
                "ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_GroupKeyStateParent_parentChatRoomId` " +
                "ON `GroupKeyStateParent` (`parentChatRoomId`)"
        )

        connection.execSQL(
            "INSERT OR IGNORE INTO `GroupKeyStateParent` " +
                "(`chatRoomId`, `parentChatRoomId`, `birthCertificateJson`) " +
                "SELECT `chatRoomId`, `parentChatRoomId`, `birthCertificateJson` " +
                "FROM `GroupKeyState` " +
                "WHERE `parentChatRoomId` IS NOT NULL AND `birthCertificateJson` IS NOT NULL"
        )

        listOf("parentChatRoomId", "birthCertificateJson").forEach { column ->
            connection.execSQL("ALTER TABLE `GroupKeyState` DROP COLUMN `$column`")
        }

        connection.execSQL("ALTER TABLE `ChatRoom` DROP COLUMN `parentChatRoomId`")
    }
}
