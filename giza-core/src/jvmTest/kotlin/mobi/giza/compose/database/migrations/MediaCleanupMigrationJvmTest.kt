package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MediaCleanup
import mobi.giza.compose.database.model.TorrentCleanup

/**
 * MIGRATION_71_72 takes every unshipped v71 to the same v72: the first, which a device ran, and
 * the later ones the branch regenerated in place, which already had some of v72's parts.
 */
class MediaCleanupMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-media-cleanup-migration").toFile()
    private val file: File = File(directory, "aux.db")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("giza-core/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText()).jsonObject["database"]!!.jsonObject

    /** A v71 database, and then [alsoThere], what a later v71 already had. */
    private fun writeV71(alsoThere: List<String> = emptyList()) {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            schema(71)["entities"]!!.jsonArray.map { it.jsonObject }.forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(71)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            alsoThere.forEach { connection.execSQL(it) }
            connection.execSQL("PRAGMA user_version = 71")
        }
    }

    private fun opensAtV72() = runBlocking {
        val db = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val at = Instant.fromEpochSeconds(1_800_000_000)
            db.mediaCleanupDao().upsert(MediaCleanup("https://blossom.example", "a".repeat(64), "b".repeat(64), at, at))
            db.torrentCleanupDao().upsert(TorrentCleanup("c".repeat(40), at, at))
            assertEquals(1, db.mediaCleanupDao().getAll().size)
            assertEquals(1, db.torrentCleanupDao().getAll().size)
            assertEquals(0, db.chatAttachmentDao().getRemovalStarted().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `the first v71 - the one a device ran - migrates to v72`() {
        writeV71()
        opensAtV72()
    }

    @Test
    fun `a later v71 that already had some of v72 migrates to the same v72`() {
        writeV71(
            alsoThere = listOf(
                "ALTER TABLE `ChatAttachment` ADD COLUMN `removalStartedAt` INTEGER",
                "ALTER TABLE `ChatAttachment` ADD COLUMN `blossomServer` TEXT",
                "CREATE TABLE IF NOT EXISTS `MediaCleanup` (`server` TEXT NOT NULL, `ciphertextSha256` TEXT NOT NULL, " +
                    "`uploadKeyHex` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `nextAttemptAt` INTEGER NOT NULL, " +
                    "`attempts` INTEGER NOT NULL, PRIMARY KEY(`server`, `ciphertextSha256`))",
                "CREATE INDEX IF NOT EXISTS `index_MediaCleanup_nextAttemptAt` ON `MediaCleanup` (`nextAttemptAt`)",
            ),
        )
        opensAtV72()
    }
}
