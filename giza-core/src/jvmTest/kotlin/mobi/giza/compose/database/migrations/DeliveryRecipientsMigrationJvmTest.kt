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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.nostr.DeliveryStatus

/**
 * 61 -> 62: the NIP-17 messages an upgraded install already sent get their recipients from their
 * wraps' `p` tags, and the sender's own copy is not one of them. docs/delivery-receipts.md, D3.
 *
 * Built from the exported v61 schema, as [ReadMarkMigrationJvmTest] builds its v47.
 */
class DeliveryRecipientsMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-delivery-recipients").toFile()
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
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val room = "c".repeat(64)
    private val group = "d".repeat(64)

    private val selfWrap = "01".repeat(32)
    private val aliceWrap = "02".repeat(32)
    private val bobWrap = "03".repeat(32)
    private val inboundWrap = "04".repeat(32)
    private val groupEvent = "05".repeat(32)

    private val sentPayload = "11".repeat(32)
    private val inboundPayload = "12".repeat(32)

    private fun wrapTags(recipient: String) = """[["p","$recipient"],["expiration","1800000000"]]"""

    private fun writeV61() {
        BundledSQLiteDriver().open(file.absolutePath).use { connection ->
            entities(61).forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                connection.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    connection.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(61)["setupQueries"]!!.jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("PRAGMA user_version = 61")

            insert(connection, "NostrEvent", mapOf("id" to "e".repeat(64), "pubKey" to user, "tags" to "[]"))
            insert(connection, "Profile", mapOf("publicKey" to user, "nostrEventId" to "e".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to room, "userPublicKey" to user, "mlsGroupState" to null))
            insert(connection, "ChatRoom", mapOf("id" to group, "userPublicKey" to user, "mlsGroupState" to "state"))

            listOf(selfWrap to user, aliceWrap to alice, bobWrap to bob.uppercase(), inboundWrap to user).forEach { (id, to) ->
                insert(connection, "NostrEvent", mapOf("id" to id, "pubKey" to "9".repeat(64), "kind" to 1059L, "tags" to wrapTags(to)))
            }
            insert(connection, "NostrEvent", mapOf("id" to groupEvent, "pubKey" to "9".repeat(64), "kind" to 445L, "tags" to """[["h","$group"]]"""))

            listOf(sentPayload, inboundPayload).forEach {
                insert(connection, "GiftWrapPayload", mapOf("id" to it, "chatRoomId" to room, "publicKey" to user))
            }

            // 1: a NIP-17 message this device sent, wrapped for alice, bob and itself.
            message(connection, id = 1, chatRoomId = room, mine = true, giftWrapPayloadId = sentPayload)
            listOf(selfWrap, aliceWrap, bobWrap).forEach { relate(connection, 1, it) }
            // 2: a NIP-17 message someone sent this device.
            message(connection, id = 2, chatRoomId = room, mine = false, giftWrapPayloadId = inboundPayload, sender = alice)
            relate(connection, 2, inboundWrap)
            // 3: a Marmot message this device sent, whose epoch's members were never recorded.
            message(connection, id = 3, chatRoomId = group, mine = true, giftWrapPayloadId = null)
            relate(connection, 3, groupEvent)
        }
    }

    private fun message(connection: SQLiteConnection, id: Long, chatRoomId: String, mine: Boolean, giftWrapPayloadId: String?, sender: String = user) =
        insert(
            connection,
            "ChatMessage",
            mapOf(
                "id" to id,
                "chatRoomId" to chatRoomId,
                "senderPublicKey" to sender,
                "isUserMessage" to if (mine) 1L else 0L,
                "giftWrapPayloadId" to giftWrapPayloadId,
                "marmotGroupEventId" to null,
                "marmotInnerEventId" to null,
            ),
        )

    private fun relate(connection: SQLiteConnection, chatMessageId: Long, nostrEventId: String) =
        insert(connection, "ChatMessageNostrEventRelation", mapOf("chatMessageId" to chatMessageId, "nostrEventId" to nostrEventId))

    /** A row with [values], every other NOT NULL column without a default given a placeholder. */
    private fun insert(connection: SQLiteConnection, table: String, values: Map<String, Any?>) {
        val entity = entities(61).single { it["tableName"]!!.jsonPrimitive.content == table }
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
    fun `a sent nip17 message gets its recipients from its wraps, and never the sender`(): Unit = runBlocking {
        writeV61()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            val recipients = database.chatMessageRecipientDao().getByChatMessageId(1)
            assertEquals(
                setOf(alice to aliceWrap, bob to bobWrap),
                recipients.map { it.recipientPublicKey to it.wrapNostrEventId }.toSet(),
                "the recipients were not read from the wraps, lowercased",
            )
            assertTrue(recipients.all { it.confirmedAt == null })
        } finally {
            database.close()
        }
    }

    @Test
    fun `a received message and an unrecorded marmot message get no recipients`(): Unit = runBlocking {
        writeV61()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            assertTrue(database.chatMessageRecipientDao().getByChatMessageId(2).isEmpty(), "a received message was given recipients")
            assertTrue(database.chatMessageRecipientDao().getByChatMessageId(3).isEmpty(), "a marmot message was given recipients")

            val marmotLine = database.chatMessageDao().getChatMessagesByChatRoomId(group).single()
            assertTrue(marmotLine.recipients.isEmpty())
            assertEquals(DeliveryStatus.Sending, marmotLine.deliveryStatus, "with nothing accepted, the old rule still says sending")
        } finally {
            database.close()
        }
    }
}
