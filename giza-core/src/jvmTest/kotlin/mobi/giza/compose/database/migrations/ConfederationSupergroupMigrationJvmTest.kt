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

class ConfederationSupergroupMigrationJvmTest {
    private val directory: File = Files.createTempDirectory("giza-confederation-supergroup").toFile()
    private val file: File = File(directory, "aux.db")

    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("giza-core/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private val user = "f".repeat(64)
    private val oldSession = "1".repeat(64)
    private val controlSession = "2".repeat(64)
    private val oldRoom = "3".repeat(64)
    private val controlRoom = "4".repeat(64)
    private val oldWrap = "5".repeat(64)
    private val oldInner = "6".repeat(64)
    private val oldSigned = "7".repeat(64)
    private val charter = "8".repeat(64)

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText()).jsonObject["database"]!!.jsonObject

    private fun entities(version: Int) = schema(version)["entities"]!!.jsonArray.map { it.jsonObject }

    private fun writeV48() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(48).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(48)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 48")

            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            listOf(oldRoom, controlRoom).forEach { room ->
                insert(connection, "ChatRoom", mapOf("id" to room, "userPublicKey" to user))
            }
            insert(
                connection,
                "FrostSigningSession",
                mapOf(
                    "id" to oldSession,
                    "chatRoomId" to oldRoom,
                    "coordinatorPublicKey" to user,
                    "userPublicKey" to user,
                    "dkgSessionId" to "9".repeat(64),
                    "threshold" to 2L,
                    "participantCount" to 3L,
                    "signerId" to 1L,
                    "stage" to "COLLECTING_PARTIAL_SIGNATURES",
                    "signApprovedAt" to 1L,
                ),
            )
            insert(
                connection,
                "FrostSigningSession",
                mapOf(
                    "id" to controlSession,
                    "chatRoomId" to controlRoom,
                    "coordinatorPublicKey" to user,
                    "userPublicKey" to user,
                    "dkgSessionId" to "a".repeat(64),
                    "threshold" to 2L,
                    "participantCount" to 3L,
                    "signerId" to 1L,
                    "stage" to "COLLECTING_NONCES",
                ),
            )
            listOf(oldSession, controlSession).forEach { session ->
                insert(
                    connection,
                    "FrostSigningItem",
                    mapOf(
                        "sessionId" to session,
                        "itemIndex" to 0L,
                        "unsignedEventJson" to "{}",
                        "eventId" to "b".repeat(64),
                        "nonceRandom" to "c".repeat(64),
                    ),
                )
                insert(
                    connection,
                    "FrostSignerMessage",
                    mapOf(
                        "sessionId" to session,
                        "signerPublicKey" to user,
                        "kind" to 30321L,
                        "payload" to "nonce",
                    ),
                )
            }
            insert(connection, "ConfederationSigning", mapOf("sessionId" to oldSession, "proposalJson" to "{}"))
            val transportTags = "[[\"frost_session\",\"$oldSession\"]]"
            insert(
                connection,
                "GiftWrapPayload",
                mapOf(
                    "id" to oldWrap,
                    "publicKey" to user,
                    "chatRoomId" to oldRoom,
                    "kind" to 30321L,
                    "tags" to transportTags,
                    "content" to "nonce",
                ),
            )
            insert(
                connection,
                "MarmotInnerEvent",
                mapOf(
                    "id" to oldInner,
                    "publicKey" to user,
                    "chatRoomId" to oldRoom,
                    "kind" to 30321L,
                    "tags" to transportTags,
                    "content" to "nonce",
                ),
            )
            insert(
                connection,
                "ChatMessage",
                mapOf(
                    "senderPublicKey" to user,
                    "isUserMessage" to 0L,
                    "chatRoomId" to oldRoom,
                    "content" to "old session",
                    "messageType" to "frostSigningStarted",
                    "frostSigningSessionId" to oldSession,
                ),
            )
            insert(
                connection,
                "GroupSignedEvent",
                mapOf(
                    "id" to oldSigned,
                    "chatRoomId" to oldRoom,
                    "publicKey" to user,
                    "kind" to 9430L,
                    "tags" to "[]",
                    "content" to "old statement",
                    "signature" to "d".repeat(128),
                    "frostSigningSessionId" to oldSession,
                ),
            )
            insert(
                connection,
                "ConfederationEvent",
                mapOf(
                    "id" to charter,
                    "kind" to 9434L,
                    "pubKey" to charter,
                    "proposalId" to charter,
                    "eventCreatedAt" to 1L,
                    "eventJson" to "{}",
                ),
            )
        }
    }

    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(48).single { it["tableName"]!!.jsonPrimitive.content == table }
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
        val sql = "INSERT INTO `$table` (${filled.keys.joinToString(", ") { "`$it`" }}) VALUES (${filled.keys.joinToString(", ") { "?" }})"
        connection.prepare(sql).use { statement ->
            filled.values.forEachIndexed { position, value ->
                val index = position + 1
                when (value) {
                    null -> statement.bindNull(index)
                    is String -> statement.bindText(index, value)
                    is ByteArray -> statement.bindBlob(index, value)
                    is Long -> statement.bindLong(index, value)
                    is Int -> statement.bindLong(index, value.toLong())
                    else -> error("no binding for a ${value::class.simpleName}")
                }
            }
            statement.step()
        }
    }

    private fun count(connection: SQLiteConnection, table: String, where: String): Long =
        connection.prepare("SELECT COUNT(*) FROM `$table` WHERE $where").use { statement ->
            statement.step()
            statement.getLong(0)
        }

    @Test
    fun `old statement sessions and transports go while unrelated sessions and charters stay`(): Unit = runBlocking {
        writeV48()
        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            database.confederationDao().getEvent(charter)
        } finally {
            database.close()
        }

        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            listOf("FrostSigningSession", "ConfederationSigning").forEach { table ->
                val column = if (table == "FrostSigningSession") "id" else "sessionId"
                assertEquals(0, count(connection, table, "`$column` = '$oldSession'"), table)
            }
            listOf("FrostSigningItem", "FrostSignerMessage").forEach { table ->
                assertEquals(0, count(connection, table, "`sessionId` = '$oldSession'"), table)
                assertEquals(1, count(connection, table, "`sessionId` = '$controlSession'"), "$table control")
            }
            assertEquals(0, count(connection, "GiftWrapPayload", "`id` = '$oldWrap'"))
            assertEquals(0, count(connection, "MarmotInnerEvent", "`id` = '$oldInner'"))
            assertEquals(0, count(connection, "ChatMessage", "`frostSigningSessionId` = '$oldSession'"))
            assertEquals(0, count(connection, "GroupSignedEvent", "`frostSigningSessionId` = '$oldSession'"))
            assertEquals(1, count(connection, "FrostSigningSession", "`id` = '$controlSession'"), "unrelated session")
            assertEquals(1, count(connection, "ConfederationEvent", "`id` = '$charter' AND `kind` = 9434"), "charter")
        }
    }
}
