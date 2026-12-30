package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase

/**
 * Verifies AutoMigration(74 -> 75) adds the read-path indexes on an existing v74 database and keeps
 * the rows already there (docs/android-performance.md, Phase 1.2), and that the chat list's
 * newest-message lookup and a transcript's order then read the index rather than sorting.
 */
class ReadPathIndexesMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-read-path-indexes-migration").toFile()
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

    private fun writeV74() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(74).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(74)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 74")
            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user, "tags" to "[]"))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to roomId, "userPublicKey" to user, "mlsGroupState" to null))
        }
    }

    /** Inserts a v74 row with [values], filling every other required column with a placeholder. */
    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(74).single { it["tableName"]!!.jsonPrimitive.content == table }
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

    private val expected = mapOf(
        "ChatMessage" to listOf(
            listOf("chatRoomId", "createdAt", "id"),
            listOf("giftWrapPayloadId"),
            listOf("marmotGroupEventId"),
            listOf("marmotInnerEventId"),
        ),
        "ChatMessageBroadcastNostrEventReceiptRelation" to listOf(listOf("chatMessageId")),
        "ChatMessageBroadcastNostrEventRequestRelation" to listOf(listOf("chatMessageId")),
        "ChatMessageNostrEventRelation" to listOf(listOf("chatMessageId")),
        "Participant" to listOf(listOf("chatRoomId")),
        "ChatRoom" to listOf(listOf("userPublicKey")),
        "MarmotInnerEvent" to listOf(listOf("chatRoomId", "kind"), listOf("kind")),
        "GiftWrapPayload" to listOf(listOf("chatRoomId", "kind")),
    )

    @Test
    fun `migrating v74 to v75 adds the read-path indexes and keeps the rows`(): Unit = runBlocking {
        writeV74()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            assertNotNull(database.chatRoomDao().getChatRoomByIdIncludingDeleted(roomId), "the room already there is still there")
            database.useReaderConnection { transactor ->
                transactor.usePrepared("SELECT 1") { it.step() }
                expected.forEach { (table, indexes) ->
                    val present = transactor.usePrepared("PRAGMA index_list(`$table`)") { list ->
                        buildList { while (list.step()) add(list.getText(1)) }
                    }.map { index ->
                        transactor.usePrepared("PRAGMA index_info(`$index`)") { info ->
                            buildList { while (info.step()) add(info.getText(2)) }
                        }
                    }
                    indexes.forEach { columns ->
                        assertTrue(columns in present, "$table has an index on $columns; it has $present")
                    }
                }
                val plan = transactor.usePrepared(
                    "EXPLAIN QUERY PLAN SELECT id FROM ChatMessage WHERE chatRoomId = ? " +
                        "ORDER BY createdAt DESC, id DESC LIMIT 1",
                ) { statement ->
                    statement.bindText(1, roomId)
                    buildList { while (statement.step()) add(statement.getText(3)) }
                }
                assertTrue(plan.none { "TEMP B-TREE" in it }, "a transcript's order reads the index: $plan")
            }
        } finally {
            database.close()
        }
    }
}
