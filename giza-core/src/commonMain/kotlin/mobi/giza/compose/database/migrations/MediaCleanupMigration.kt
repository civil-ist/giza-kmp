package mobi.giza.compose.database.migrations

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v72: what files over WebTorrent learned in review (docs/p2p-media-webtorrent.md, "After review").
 * `ChatAttachment.removalStartedAt` and `ChatAttachment.blossomServer`, both nullable, and the
 * two cleanup records, `MediaCleanup` for Blossom copies and `TorrentCleanup` for torrents.
 *
 * Manual rather than an `AutoMigration`, because v71 was never shipped and was regenerated in
 * place while the branch was reviewed: a development install may be at any of those v71s, with
 * some of these already there. So each step is taken only where it is missing, and every v71
 * ends at the same v72.
 */
val MIGRATION_71_72 = object : Migration(71, 72) {
    override suspend fun migrate(connection: SQLiteConnection) {
        val columns = buildSet {
            connection.prepare("PRAGMA table_info(`ChatAttachment`)").use { statement ->
                while (statement.step()) add(statement.getText(1))
            }
        }
        if ("removalStartedAt" !in columns) connection.execSQL("ALTER TABLE `ChatAttachment` ADD COLUMN `removalStartedAt` INTEGER")
        if ("blossomServer" !in columns) connection.execSQL("ALTER TABLE `ChatAttachment` ADD COLUMN `blossomServer` TEXT")

        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `MediaCleanup` (`server` TEXT NOT NULL, `ciphertextSha256` TEXT NOT NULL, " +
                "`uploadKeyHex` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `nextAttemptAt` INTEGER NOT NULL, " +
                "`attempts` INTEGER NOT NULL, PRIMARY KEY(`server`, `ciphertextSha256`))",
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_MediaCleanup_nextAttemptAt` ON `MediaCleanup` (`nextAttemptAt`)")
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `TorrentCleanup` (`infoHash` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                "`nextAttemptAt` INTEGER NOT NULL, PRIMARY KEY(`infoHash`))",
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_TorrentCleanup_nextAttemptAt` ON `TorrentCleanup` (`nextAttemptAt`)")
    }
}
