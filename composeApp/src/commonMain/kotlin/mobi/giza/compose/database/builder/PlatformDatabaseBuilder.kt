package mobi.giza.compose.database.builder

import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import mobi.giza.compose.database.migrations.MIGRATION_3_4
import mobi.giza.compose.database.migrations.MIGRATION_9_10
import mobi.giza.compose.database.migrations.MIGRATION_13_14
import mobi.giza.compose.database.migrations.MIGRATION_14_15
import mobi.giza.compose.database.migrations.MIGRATION_26_27
import mobi.giza.compose.database.migrations.MIGRATION_32_33
import mobi.giza.compose.database.migrations.MIGRATION_35_36
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

expect object PlatformDatabaseBuilder {
    fun getDatabaseBuilder(platformContext: mobi.giza.compose.PlatformContext): RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>

    fun getInMemoryDatabaseBuilder(platform: mobi.giza.compose.PlatformContext): RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>
}

fun getRoomDatabase(
    builder: RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>
): mobi.giza.compose.database.GizaDatabase {
    mobi.giza.compose.extensions.QuartzLogRedaction.install()
    return builder
        // Everything else Room generates itself. These seven move data rather than
        // only changing shape, which an AutoMigration cannot express: 3->4 rewrites
        // chat rows, 9->10 copies a session's per-event columns onto the items
        // table before dropping them, 13->14 renames a column and rewrites the
        // chat rows that named it the old way, 14->15 adds a column and deletes
        // the chat rows written for messages from before this device joined, and
        // 26->27 drops the document tables and deletes the chat rows nothing
        // renders any more, 32->33 deletes the raw-JSON rows the Lightning
        // wallet's own messages left, and 35->36 drops the wallets' tables,
        // columns, chat lines and signing sessions.
        .addMigrations(MIGRATION_3_4, MIGRATION_9_10, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_26_27, MIGRATION_32_33, MIGRATION_35_36)
        // secure_delete on every connection: a share this device deletes has to be gone
        // from the file, not only from the query results. See SecureDeleteDriver.
        .setDriver(SecureDeleteDriver(BundledSQLiteDriver()))
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
}