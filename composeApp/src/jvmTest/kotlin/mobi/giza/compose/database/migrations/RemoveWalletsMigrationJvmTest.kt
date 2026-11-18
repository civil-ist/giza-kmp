package mobi.giza.compose.database.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The v35 -> v36 migration, against a real database holding what it removes and what
 * it must leave alone (docs/giza-wallet-removal.md, Phase 5).
 *
 * Built from the exported schemas rather than copied SQL, so the tables are exactly
 * the ones a v35 install has, and the result is compared with what Room expects of
 * v36. Run on a bare connection, the way the other migration tests are.
 */
class RemoveWalletsMigrationJvmTest {

    private val connection: SQLiteConnection = BundledSQLiteDriver().open(":memory:")

    @AfterTest
    fun close() = connection.close()

    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("composeApp/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private fun entities(version: Int): List<JsonObject> =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText())
            .jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }

    private fun JsonObject.tableName() = this["tableName"]!!.jsonPrimitive.content

    private fun JsonObject.columns() =
        this["fields"]!!.jsonArray.map { it.jsonObject["columnName"]!!.jsonPrimitive.content }.toSet()

    private fun createV35() {
        entities(35).forEach { entity ->
            connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", entity.tableName()))
        }
    }

    /**
     * A row in [table] carrying [values], every other NOT NULL column without a default
     * given a placeholder of its affinity. Foreign keys are not enforced on a bare
     * connection, so no parent rows are needed.
     */
    private fun insert(table: String, values: Map<String, Any?>) {
        val entity = entities(35).single { it.tableName() == table }
        val filled = LinkedHashMap<String, Any?>()
        entity["fields"]!!.jsonArray.map { it.jsonObject }.forEach { field ->
            val column = field["columnName"]!!.jsonPrimitive.content
            val notNull = field["notNull"]?.jsonPrimitive?.booleanOrNull == true
            val hasDefault = field["defaultValue"] != null
            when {
                column in values -> filled[column] = values[column]
                notNull && !hasDefault -> filled[column] = if (field["affinity"]!!.jsonPrimitive.content == "TEXT") "x" else 1
            }
        }
        val literals = filled.values.joinToString(", ") { value ->
            when (value) {
                null -> "NULL"
                is String -> "'" + value.replace("'", "''") + "'"
                else -> value.toString()
            }
        }
        connection.execSQL("INSERT INTO `$table` (${filled.keys.joinToString(", ") { "`$it`" }}) VALUES ($literals)")
    }

    private fun tables(): Set<String> = connection.prepare(
        "SELECT name FROM sqlite_master WHERE type = 'table'"
    ).use { statement ->
        buildSet { while (statement.step()) add(statement.getText(0)) }
    }.filterNot { it.startsWith("sqlite_") || it == "room_master_table" }.toSet()

    private fun columnsOf(table: String): Set<String> = connection.prepare("PRAGMA table_info(`$table`)").use { statement ->
        buildSet { while (statement.step()) add(statement.getText(1)) }
    }

    private fun ids(table: String, column: String = "id"): List<String> =
        connection.prepare("SELECT `$column` FROM `$table` ORDER BY `$column`").use { statement ->
            buildList { while (statement.step()) add(statement.getText(0)) }
        }

    @Test
    fun `the wallet tables and columns are gone, as Room expects of v36`(): Unit = runBlocking {
        createV35()
        WALLET_TABLES.forEach { table -> insert(table, emptyMap()) }
        insert("GroupTransaction", emptyMap())

        MIGRATION_35_36.migrate(connection)

        val expected = entities(36).associate { it.tableName() to it.columns() }
        assertEquals(expected.keys, tables(), "the sixteen wallet tables go, and every other stays")
        expected.forEach { (table, columns) -> assertEquals(columns, columnsOf(table), "the columns of $table") }

        assertFalse("inputIndex" in columnsOf("FrostSigningItem"))
        assertFalse("guardianDelay" in columnsOf("DkgSession"))
        assertFalse("lightningFactKey" in columnsOf("ChatMessage"))
        assertTrue("walletPolicy" in columnsOf("DkgSession"), "kept: the join screen reads a guarded ceremony's tag from it")
    }

    @Test
    fun `only the wallets' lines and sessions are deleted`(): Unit = runBlocking {
        createV35()

        // Lines: two of the wallets', and three that stay -- a message, a signing line,
        // and the line Giza writes about a Bennu wallet now.
        insert("ChatMessage", mapOf("id" to 1, "messageType" to "lightningPaymentSent", "chatRoomId" to "room"))
        insert("ChatMessage", mapOf("id" to 2, "messageType" to "memberWalletGuarded", "chatRoomId" to "room"))
        insert("ChatMessage", mapOf("id" to 3, "messageType" to "message", "chatRoomId" to "room"))
        insert("ChatMessage", mapOf("id" to 4, "messageType" to "frostComplete", "chatRoomId" to "room"))
        insert("ChatMessage", mapOf("id" to 5, "messageType" to "walletNotTakenPartIn", "chatRoomId" to "room"))

        // Sessions: one over events, one over a transaction, one over a sweep -- each
        // with an item and a member's message.
        listOf("events" to "EVENTS", "spend" to "TRANSACTION", "sweep" to "SWEEP").forEach { (id, subject) ->
            insert("FrostSigningSession", mapOf("id" to id, "subject" to subject))
            insert("FrostSigningItem", mapOf("sessionId" to id, "itemIndex" to 0, "eventId" to "e-$id"))
            insert("FrostSignerMessage", mapOf("sessionId" to id, "signerPublicKey" to "a", "kind" to 30321))
        }
        insert("DkgSession", mapOf("id" to "ceremony", "walletPolicy" to "guarded", "guardianDelay" to 144))

        MIGRATION_35_36.migrate(connection)

        assertEquals(listOf("3", "4", "5"), ids("ChatMessage"), "the wallets' lines go; a message, a signing line and Giza's own stay")
        assertEquals(listOf("events"), ids("FrostSigningSession"), "a transaction's and a sweep's sessions go")
        assertEquals(listOf("events"), ids("FrostSigningItem", "sessionId"), "with their items")
        assertEquals(listOf("events"), ids("FrostSignerMessage", "sessionId"), "and their members' messages")
        assertEquals(listOf("guarded"), ids("DkgSession", "walletPolicy"), "a ceremony's wallet tag stays")
    }
}
