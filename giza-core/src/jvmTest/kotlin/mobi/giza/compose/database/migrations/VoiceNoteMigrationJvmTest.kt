package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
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
import mobi.giza.compose.database.model.voiceNote
import mobi.giza.compose.nostr.media.voice.VoiceNoteMeta

/**
 * Verifies AutoMigration(75 -> 76) adds a voice message's three nullable columns to
 * `ChatAttachment`, keeping the attachments already there (docs/voice-messages.md, D8).
 */
class VoiceNoteMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-voice-note-migration").toFile()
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

    private fun writeV75WithAttachment() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(75).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(75)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 75")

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
                    "content" to "existing v75 message",
                ),
            )
            insert(
                connection,
                "ChatAttachment",
                mapOf(
                    "messageEventId" to "a".repeat(64),
                    "position" to 0L,
                    "chatRoomId" to roomId,
                    "isOwn" to 0L,
                    "scheme" to "ENCRYPTED_MEDIA_V2",
                    "mediaType" to "image/jpeg",
                    "filename" to "photo.jpg",
                    "state" to "AVAILABLE",
                ),
            )
        }
    }

    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(75).single { it["tableName"]!!.jsonPrimitive.content == table }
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
    fun `migrates v75 to v76 - keeps an attachment - stores a voice message and a playback speed`() = runBlocking {
        writeV75WithAttachment()

        val db = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val existing = db.chatAttachmentDao().getByMessage("a".repeat(64)).single()
            assertEquals("photo.jpg", existing.filename)
            assertNull(existing.durationSeconds)
            assertNull(existing.waveform)
            assertNull(existing.playedAt)
            assertNull(existing.voiceNote)

            val voice = VoiceNoteMeta(9, List(64) { it })
            db.chatAttachmentDao().upsert(
                existing.copy(
                    messageEventId = "b".repeat(64),
                    mediaType = VoiceNoteMeta.MEDIA_TYPE,
                    filename = VoiceNoteMeta.FILENAME,
                    durationSeconds = voice.durationSeconds,
                    waveform = voice.waveform.joinToString(" "),
                    playedAt = Instant.fromEpochSeconds(1_800_000_000),
                ),
            )
            val stored = db.chatAttachmentDao().getByMessage("b".repeat(64)).single()
            assertEquals(voice, stored.voiceNote)
            assertEquals(Instant.fromEpochSeconds(1_800_000_000), stored.playedAt)

            // ChatPreferences gains the playback speed, 1 until it is changed (D6).
            assertEquals(1f, db.chatPreferencesDao().get(user)?.voicePlaybackSpeed ?: 1f)
            db.chatPreferencesDao().setVoicePlaybackSpeed(user, 1.5f)
            assertEquals(1.5f, db.chatPreferencesDao().get(user)?.voicePlaybackSpeed)
            assertEquals(true, db.chatPreferencesDao().get(user)?.generateLinkPreviews)
        } finally {
            db.close()
        }
    }
}
