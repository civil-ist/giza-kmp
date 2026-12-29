package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.room3.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase

/**
 * MIGRATION_74_75 moves a key state's one parent onto `GroupKeyStateParent`, through Room, from a
 * v74 file: each parent comes across as one row, a top-level group as none, a half claim as none
 * with its state kept, and the three old columns are gone in the shape Room validates v75 against.
 */
class SubgroupLineageMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-subgroup-lineage-migration").toFile()
    private val file: File = File(directory, "lineage.db")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("giza-core/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText()).jsonObject["database"]!!.jsonObject

    private val user = "a".repeat(64)
    private val child = "c1".repeat(32)
    private val topLevel = "c2".repeat(32)
    private val halfClaim = "c3".repeat(32)
    private val parent = "b".repeat(64)
    private val certificate =
        """{"id":"aa","pubkey":"$parent","created_at":1700000000,"kind":30329,"tags":[],"content":"cc","sig":"dd"}"""

    private fun writeV74() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            schema(74)["entities"]!!.jsonArray.map { it.jsonObject }.forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(74)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }

            connection.execSQL("INSERT INTO `NostrEvent` (`id`, `pubKey`, `createdAt`, `kind`, `tags`, `content`, `sig`, `updatedAt`, `savedAt`) VALUES ('${"e".repeat(64)}', '$user', 1, 0, '[]', '{}', '${"0".repeat(128)}', 1, 1)")
            connection.execSQL("INSERT INTO `Profile` (`publicKey`, `nostrEventId`, `createdAt`, `updatedAt`, `savedAt`) VALUES ('$user', '${"e".repeat(64)}', 1, 1, 1)")
            for (room in listOf(child, topLevel, halfClaim)) {
                val roomParent = if (room == child) "'$parent'" else "NULL"
                connection.execSQL(
                    "INSERT INTO `ChatRoom` (`id`, `userPublicKey`, `parentChatRoomId`, `createdAt`, `updatedAt`, `savedAt`) " +
                        "VALUES ('$room', '$user', $roomParent, 1, 1, 1)"
                )
            }
            fun keyState(room: String, parentId: String?, certificateJson: String?) = connection.execSQL(
                "INSERT INTO `GroupKeyState` (`chatRoomId`, `dkgSessionId`, `thresholdPublicKey`, `derivationPath`, " +
                    "`announcedBy`, `announcedAt`, `parentChatRoomId`, `birthCertificateJson`, `createdAt`, `updatedAt`, `savedAt`) " +
                    "VALUES ('$room', 'ceremony', '02${"ab".repeat(32)}', 'm/9420/0/0', '$room', 1700000000, " +
                    "${parentId?.let { "'$it'" } ?: "NULL"}, ${certificateJson?.let { "'$it'" } ?: "NULL"}, 1, 1, 1)"
            )
            keyState(child, parent, certificate)
            keyState(topLevel, null, null)
            keyState(halfClaim, parent, null)
            connection.execSQL("PRAGMA user_version = 74")
        }
    }

    @Test
    fun `a v74 key state's parent becomes one lineage row, and the old columns go`() = runBlocking {
        writeV74()

        val db = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val lineage = db.groupKeyStateDao().getParentsByChatRoomId(child)
            assertEquals(listOf(parent), lineage.map { it.parentChatRoomId })
            assertEquals(certificate, lineage.single().birthCertificateJson)

            assertTrue(db.groupKeyStateDao().getParentsByChatRoomId(topLevel).isEmpty(), "a top-level group has no parent rows")
            assertTrue(db.groupKeyStateDao().getParentsByChatRoomId(halfClaim).isEmpty(), "half a claim is not carried forward")
            assertNotNull(db.groupKeyStateDao().getByChatRoomId(halfClaim), "but its state, what the room signs with, stays")

            // The room list reads the lineage now, not the dropped room column.
            assertEquals(listOf(child), db.chatRoomDao().observeByParentChatRoomId(parent).first().map { it.chatRoom.id })

            assertFalse("parentChatRoomId" in db.columnsOf("GroupKeyState"))
            assertFalse("birthCertificateJson" in db.columnsOf("GroupKeyState"))
            assertFalse("parentChatRoomId" in db.columnsOf("ChatRoom"))
        } finally {
            db.close()
        }
    }

    private suspend fun GizaDatabase.columnsOf(table: String): Set<String> =
        useReaderConnection { transactor ->
            transactor.usePrepared("PRAGMA table_info(`$table`)") { statement ->
                buildSet { while (statement.step()) add(statement.getText(1)) }
            }
        }
}
