package mobi.giza.compose.database.builder

import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import mobi.giza.compose.database.crypto.DatabaseSecretCipherHolder
import mobi.giza.compose.database.migrations.MIGRATION_3_4
import mobi.giza.compose.database.migrations.MIGRATION_9_10
import mobi.giza.compose.database.migrations.MIGRATION_13_14
import mobi.giza.compose.database.migrations.MIGRATION_14_15
import mobi.giza.compose.database.migrations.MIGRATION_26_27
import mobi.giza.compose.database.migrations.MIGRATION_32_33
import mobi.giza.compose.database.migrations.MIGRATION_35_36
import mobi.giza.compose.database.migrations.MIGRATION_71_72
import mobi.giza.compose.database.migrations.MIGRATION_75_76
import mobi.giza.compose.database.migrations.MIGRATION_76_77
import mobi.giza.compose.security.DatabaseSecretKeySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.Path

data class PersistentDatabaseConfig(
    val builder: RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>,
    val keyDirectory: Path,
)

expect object PlatformDatabaseBuilder {
    fun getDatabaseBuilder(platformContext: mobi.giza.compose.PlatformContext): RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>

    fun getInMemoryDatabaseBuilder(platform: mobi.giza.compose.PlatformContext): RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>

    /** Returns the platform-hardened directory that holds `aux-db-dek.enc` for the persistent database. */
    fun getDatabaseKeyDirectory(platformContext: mobi.giza.compose.PlatformContext): Path

    /**
     * Resolves both the persistent Room database builder and its matching `aux-db-dek.enc`
     * directory in a single atomic path-resolution pass so the database file and DEK directory
     * can never diverge across fallback or directory-migration paths.
     */
    fun getPersistentDatabaseConfig(platformContext: mobi.giza.compose.PlatformContext): PersistentDatabaseConfig
}

fun getRoomDatabase(
    builder: RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>,
    secretKeySource: DatabaseSecretKeySource,
): mobi.giza.compose.database.GizaDatabase {
    mobi.giza.compose.extensions.QuartzLogRedaction.install()
    val secretHolder = DatabaseSecretCipherHolder(secretKeySource)
    val database = builder
        // Everything else Room generates itself. These seven move data rather than
        // only changing shape, which an AutoMigration cannot express: 3->4 rewrites
        // chat rows, 9->10 copies a session's per-event columns onto the items
        // table before dropping them, 13->14 renames a column and rewrites the
        // chat rows that named it the old way, 14->15 adds a column and deletes
        // the chat rows written for messages from before this device joined, and
        // 26->27 drops the document tables and deletes the chat rows nothing
        // renders any more, 32->33 deletes the raw-JSON rows the Lightning
        // wallet's own messages left, and 35->36 drops the wallets' tables,
        // columns, chat lines and signing sessions. 71->72 only changes shape, but
        // from whichever unshipped v71 a development install is at, so it checks first.
        // 75->76 moves a key state's parents onto their own table, copying before it drops, and
        // 76->77 changes the sessions' primary keys and fills a column from another table.
        .addMigrations(MIGRATION_3_4, MIGRATION_9_10, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_26_27, MIGRATION_32_33, MIGRATION_35_36, MIGRATION_71_72, MIGRATION_75_76, MIGRATION_76_77)
        .addCallback(
            object : RoomDatabase.Callback() {
                override suspend fun onOpen(connection: SQLiteConnection) {
                    secretHolder.onDatabaseOpen(connection)
                }
            },
        )
        // secure_delete on every connection: a share this device deletes has to be gone
        // from the file, not only from the query results. See SecureDeleteDriver.
        .setDriver(
            SecureDeleteDriver(
                delegate = BundledSQLiteDriver(),
                onOpenPolicyCheck = { isFileBacked ->
                    if (isFileBacked && secretKeySource is DatabaseSecretKeySource.EphemeralForInMemory) {
                        throw IllegalStateException(
                            "File-backed GizaDatabase requires DatabaseSecretKeySource.PlatformKeyStore",
                        )
                    }
                },
            ),
        )
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
    database.attachSecretCipherHolder(secretHolder)
    return database
}

/**
 * Convenience overload strictly for unit tests (uses an ephemeral in-memory 32-byte XChaCha20-Poly1305
 * DEK). Production code MUST call the 2-argument [getRoomDatabase] with an explicit
 * [DatabaseSecretKeySource].
 */
internal fun getRoomDatabase(
    builder: RoomDatabase.Builder<mobi.giza.compose.database.GizaDatabase>,
): mobi.giza.compose.database.GizaDatabase =
    getRoomDatabase(builder, DatabaseSecretKeySource.EphemeralForTest)