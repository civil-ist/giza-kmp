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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ConfederationCarry

/**
 * 53 -> 54: the confederation's key ceremony stops needing its NIP-17 room
 * (docs/confederation-dkg-inboxes.md). Built from the exported v53 schema, as
 * [ConfederationRoomRemovalMigrationJvmTest] builds its v51.
 */
class ConfederationCeremonyInboxMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-ceremony-inbox").toFile()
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

    private val signingEvent = "a".repeat(64)
    private val group = "d".repeat(64)
    private val confederation = "c".repeat(64)

    private fun writeV53() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(53).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(53)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 53")

            insert(
                connection, "ConfederationCarry",
                mapOf(
                    "eventId" to signingEvent, "groupRoomId" to group, "direction" to ConfederationCarry.OUT, "confederationId" to confederation,
                    "eventJson" to "{}", "dueAt" to 1_790_000_000_000L, "doneAt" to null,
                ),
            )
        }
    }

    /** A row with [values], every other NOT NULL column without a default given a placeholder. */
    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(53).single { it["tableName"]!!.jsonPrimitive.content == table }
        val filled = LinkedHashMap<String, Any?>()
        entity["fields"]!!.jsonArray.map { it.jsonObject }.forEach { field ->
            val column = field["columnName"]!!.jsonPrimitive.content
            val notNull = field["notNull"]?.jsonPrimitive?.booleanOrNull == true
            when {
                column in values -> filled[column] = values[column]
                notNull && field["defaultValue"] == null -> filled[column] = when (field["affinity"]!!.jsonPrimitive.content) {
                    "TEXT" -> "x"
                    "BLOB" -> ByteArray(0)
                    else -> 1L
                }
            }
        }
        val sql = "INSERT INTO `$table` (${filled.keys.joinToString(", ") { "`$it`" }}) VALUES (${filled.keys.joinToString(", ") { "?" }})"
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
    fun `a carry already on the device is a signing's, and the ceremony's heard store opens empty`(): Unit = runBlocking {
        writeV53()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val carry = database.confederationCeremonyDao().getCarries(group).single()
            assertEquals(ConfederationCarry.SIGNING, carry.scope)
            assertEquals(confederation, carry.confederationId)
            assertEquals(emptyList(), database.confederationCeremonyDao().getCeremonyHeardForProposal("e".repeat(64)))
        } finally {
            database.close()
        }
    }
}
