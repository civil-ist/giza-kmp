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
import kotlin.test.assertTrue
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
import mobi.giza.compose.calls.CallSettingsStore
import mobi.giza.compose.database.model.CallPreferences
import kotlinx.coroutines.flow.first
import kotlin.test.assertNotNull

/**
 * Verifies AutoMigration(77 -> 78) adds `CallPreferences.ringForGroupCalls` on an existing v77
 * database, on for a row already there, and keeps what that row said. docs/p2p-group-calls.md, G6.
 */
class GroupCallPreferenceMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-group-call-preference-migration").toFile()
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

    private fun writeV77() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(77).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(77)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 77")

            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user, "tags" to "[]"))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to roomId, "userPublicKey" to user, "mlsGroupState" to null))
            insert(connection, "CallPreferences", mapOf("userPublicKey" to user, "whoCanCall" to CallPreferences.WHO_NOBODY, "stunServer" to null, "turnServer" to null, "turnUsername" to null, "turnCredential" to null))
        }
    }

    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(77).single { it["tableName"]!!.jsonPrimitive.content == table }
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
    fun `migrating v77 to v78 turns group ringing on and the notice unseen for a row already there, and keeps the rest`(): Unit = runBlocking {
        writeV77()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val migrated = assertNotNull(database.callPreferencesDao().get(user))
            assertTrue(migrated.ringForGroupCalls)
            assertEquals(false, migrated.groupNoticeSeen)
            assertEquals(CallPreferences.WHO_NOBODY, migrated.whoCanCall)
            val store = CallSettingsStore(database)
            store.setRingForGroupCalls(user, false)
            assertEquals(false, store.observe(user).first().ringForGroupCalls)
            assertEquals(CallPreferences.WHO_NOBODY, store.get(user).whoCanCall, "one column at a time")
            val other = "d".repeat(64)
            assertTrue(store.get(other).ringForGroupCalls, "no row reads as ringing")
            store.setGroupNoticeSeen(user)
            assertTrue(store.get(user).groupNoticeSeen)
            assertEquals(false, store.get(user).ringForGroupCalls, "and leaves the rest as it was")
        } finally {
            database.close()
        }
    }
}
