package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.assertContentEquals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatAttachment

/**
 * Verifies AutoMigration(70 -> 71) adds the `ChatAttachment` table and the nullable
 * `ChatRoom.blossomServerUrl` on a v70 DB, keeping existing rooms and messages, and that an
 * attachment can be stored and read back afterwards (docs/p2p-media-webtorrent.md, Phase 2).
 */
class ChatAttachmentMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-chat-attachment-migration").toFile()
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

    private fun entities(version: Int) = schema(version)["entities"]!!.jsonArray.map { it.jsonObject }

    private val user = "f".repeat(64)
    private val roomId = "c".repeat(64)

    private fun writeV70WithMessage() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(70).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(70)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 70")

            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user, "tags" to "[]"))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to roomId, "userPublicKey" to user, "mlsGroupState" to null))
            insert(
                connection,
                "ChatMessage",
                mapOf(
                    "senderPublicKey" to user,
                    "isUserMessage" to 1L,
                    "chatRoomId" to roomId,
                    "content" to "existing v70 message",
                ),
            )
        }
    }

    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(70).single { it["tableName"]!!.jsonPrimitive.content == table }
        val filled = LinkedHashMap<String, Any?>()
        entity["fields"]!!.jsonArray.map { it.jsonObject }.forEach { field ->
            val column = field["columnName"]!!.jsonPrimitive.content
            val notNull = field["notNull"]?.jsonPrimitive?.booleanOrNull == true
            val primary = entity["primaryKey"]?.jsonObject?.get("autoGenerate")?.jsonPrimitive?.booleanOrNull == true &&
                entity["primaryKey"]!!.jsonObject["columnNames"]!!.jsonArray.map { it.jsonPrimitive.content } == listOf(column)
            when {
                column in values -> filled[column] = values[column]
                primary -> Unit
                notNull && field["defaultValue"] == null -> filled[column] = when (field["affinity"]!!.jsonPrimitive.content) {
                    "TEXT" -> "x"
                    "BLOB" -> ByteArray(0)
                    else -> 1L
                }
            }
        }
        val sql = "INSERT INTO `$table` (${filled.keys.joinToString(", ") { "`$it`" }}) " +
            "VALUES (${filled.keys.joinToString(", ") { "?" }})"
        connection.prepare(sql).use { statement ->
            filled.values.forEachIndexed { position, value ->
                val index = position + 1
                when (value) {
                    null -> statement.bindNull(index)
                    is String -> statement.bindText(index, value)
                    is ByteArray -> statement.bindBlob(index, value)
                    is Long -> statement.bindLong(index, value)
                    else -> error("no binding for a ${value::class.simpleName}")
                }
            }
            statement.step()
        }
    }

    @Test
    fun `migrates v70 to v71, keeps rooms and messages, and stores an attachment`() = runBlocking {
        writeV70WithMessage()

        val db = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val loaded = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(1, loaded.size)
            assertEquals("existing v70 message", loaded.single().chatMessage.content)

            val room = db.chatRoomDao().findChatRoomById(roomId)?.chatRoom
            assertNull(room?.blossomServerUrl)

            val attachment = ChatAttachment(
                messageEventId = "a".repeat(64),
                position = 0,
                chatRoomId = roomId,
                isOwn = true,
                scheme = ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2,
                mediaType = "image/jpeg",
                filename = "photo.jpg",
                plaintextSha256 = "1".repeat(64),
                ciphertextSha256 = "2".repeat(64),
                nonceHex = "3".repeat(24),
                infoHash = "4".repeat(40),
                torrentFile = byteArrayOf(1, 2, 3),
                sentAt = Instant.fromEpochSeconds(1_800_000_000),
                seedingEndsAt = Instant.fromEpochSeconds(1_800_086_400),
            )
            db.chatAttachmentDao().upsert(attachment)

            val stored = db.chatAttachmentDao().getByMessage("a".repeat(64)).single()
            assertEquals(ChatAttachment.State.PENDING, stored.state)
            assertContentEquals(byteArrayOf(1, 2, 3), stored.torrentFile)
            assertEquals(1, db.chatAttachmentDao().getByInfoHash("4".repeat(40)).size)
            assertEquals(1, db.chatAttachmentDao().getSeeding(Instant.fromEpochSeconds(1_800_000_001)).size)
            assertEquals(1, db.chatAttachmentDao().getSeedingEnded(Instant.fromEpochSeconds(1_800_086_400)).size)
        } finally {
            db.close()
        }
    }
}
