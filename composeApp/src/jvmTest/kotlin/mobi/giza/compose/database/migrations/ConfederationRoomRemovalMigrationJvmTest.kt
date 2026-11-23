package mobi.giza.compose.database.migrations

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.quartz.nip01Core.core.Event
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
 * 51 -> 52: a confederation's storage stops hanging off its room (docs/confederation-room-removal.md,
 * Phase 1). Its posts, which existed only in `GroupSignedEvent` under the room, are in
 * `ConfederationEvent` afterwards; a kind:0 already filed there is left as it was; a group's own
 * events are not touched; and an attempt survives its foreign key moving to the record.
 *
 * Built from the exported v51 schema, as [DisappearingMessagesMigrationJvmTest] builds its v49.
 */
class ConfederationRoomRemovalMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-confederation-room").toFile()
    private val file: File = File(directory, "aux.db")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("composeApp/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText()).jsonObject["database"]!!.jsonObject

    private fun entities(version: Int) = schema(version)["entities"]!!.jsonArray.map { it.jsonObject }

    private val user = "f".repeat(64)
    private val confederation = "c".repeat(64)
    private val group = "d".repeat(64)
    private val post = "1".repeat(64)
    private val profile = "2".repeat(64)
    private val groupPost = "3".repeat(64)
    private val attempt = "4".repeat(64)
    private val tags = """[["t","atlas"],["e","${"5".repeat(64)}","","root"]]"""

    private fun writeV51() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(51).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(51)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 51")

            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            listOf(confederation, group).forEach {
                insert(connection, "ChatRoom", mapOf("id" to it, "userPublicKey" to user, "mlsGroupState" to "00", "initialGiftWrapPayloadId" to null))
            }
            insert(connection, "Confederation", mapOf("id" to confederation, "roomCreator" to null))
            signed(connection, post, confederation, kind = 1L, content = "The first words of a group of groups")
            signed(connection, profile, confederation, kind = 0L, content = """{"name":"Atlas"}""")
            signed(connection, groupPost, group, kind = 1L, content = "A group's own post")
            // The kind:0, already filed by recordProfile under the change it came from.
            insert(
                connection,
                "ConfederationEvent",
                mapOf("id" to profile, "kind" to 0L, "pubKey" to confederation, "proposalId" to "6".repeat(64), "eventJson" to "{}", "confederationId" to confederation),
            )
            insert(connection, "ConfederationSigningAttempt", mapOf("id" to attempt, "confederationId" to confederation, "stage" to "NONCES"))
            // The confederation's room's state, and a member group's beside it (Phase 7).
            listOf(confederation, group).forEachIndexed { i, room ->
                val groupEvent = "${8 + i}".repeat(64)
                insert(connection, "NostrEvent", mapOf("id" to groupEvent, "pubKey" to user))
                insert(connection, "MarmotGroupEvent", mapOf("id" to groupEvent, "chatRoomId" to room))
                insert(connection, "MarmotInnerEvent", mapOf("id" to "${6 + i}".repeat(64), "chatRoomId" to room, "marmotGroupEventId" to groupEvent))
                insert(connection, "MarmotRouting", mapOf("routingId" to "${4 + i}".repeat(64), "chatRoomId" to room))
            }
        }
    }

    private fun signed(connection: SQLiteConnection, id: String, author: String, kind: Long, content: String) =
        insert(
            connection,
            "GroupSignedEvent",
            mapOf(
                "id" to id, "chatRoomId" to author, "publicKey" to author, "kind" to kind, "tags" to tags,
                "content" to content, "signature" to "7".repeat(128), "createdAt" to 1_790_000_000L, "savedAt" to 1_790_000_100L,
            ),
        )

    /** A row with [values], every other NOT NULL column without a default given a placeholder. */
    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(51).single { it["tableName"]!!.jsonPrimitive.content == table }
        val filled = LinkedHashMap<String, Any?>()
        entity["fields"]!!.jsonArray.map { it.jsonObject }.forEach { field ->
            val column = field["columnName"]!!.jsonPrimitive.content
            val notNull = field["notNull"]?.jsonPrimitive?.booleanOrNull == true
            when {
                column in values -> filled[column] = values[column]
                notNull && field["defaultValue"] == null -> filled[column] = when (field["affinity"]!!.jsonPrimitive.content) {
                    "TEXT" -> if (column == "tags") "[]" else "x"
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
    fun `a confederation's post moves beside its charter and profile, and nothing else moves`(): Unit = runBlocking {
        writeV51()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val moved = assertNotNull(database.confederationDao().getEvent(post), "the post was copied")
            assertEquals(1, moved.kind)
            assertEquals(confederation, moved.confederationId)
            assertEquals(confederation, moved.pubKey)
            val event = Event.fromJson(moved.eventJson)
            assertEquals(post, event.id)
            assertEquals(confederation, event.pubKey)
            assertEquals(1_790_000_000L, event.createdAt)
            assertEquals("The first words of a group of groups", event.content)
            assertContentEquals(arrayOf("t", "atlas"), event.tags[0])
            assertEquals("root", event.tags[1][3])
            assertEquals("7".repeat(128), event.sig)

            assertEquals("6".repeat(64), database.confederationDao().getEvent(profile)?.proposalId, "the kind:0 kept the change it was filed under")
            assertNull(database.confederationDao().getEvent(groupPost), "a group's own post is not the confederation's")
            assertNotNull(database.confederationCeremonyDao().getAttempt(attempt), "the attempt survived its key moving")
        } finally {
            database.close()
        }
    }

    @Test
    fun `a confederation's room goes with everything of it, and a member group's room stays`(): Unit = runBlocking {
        writeV51()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            assertNull(database.chatRoomDao().findChatRoomById(confederation), "the confederation's room is gone")
            assertNotNull(database.chatRoomDao().findChatRoomById(group), "the group's is not")
            assertNotNull(database.confederationDao().getEvent(post), "its post was copied before the room went")
            assertNull(database.marmotInnerEventDao().getById("6".repeat(64)))
            assertNotNull(database.marmotInnerEventDao().getById("7".repeat(64)))
            assertNull(database.marmotRoutingDao().findByRoutingId("4".repeat(64)), "its routing cascaded")
            assertEquals(group, database.marmotRoutingDao().findByRoutingId("5".repeat(64))?.chatRoomId)
            assertNotNull(database.confederationCeremonyDao().getConfederation(confederation), "the record stays, without its roomCreator")
        } finally {
            database.close()
        }
    }
}
