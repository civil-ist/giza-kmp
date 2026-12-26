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
        (File("schemas").takeIf { it.isDirectory } ?: File("giza-core/schemas"))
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

            // Two people, a ceremony room that holds nothing else, and a founders' chat that is the
            // same room as a ceremony: made by its first ceremony message, with two written messages since.
            listOf(user, other).forEach { person ->
                insert(connection, "NostrEvent", mapOf("id" to "e" + person.drop(1), "pubKey" to person))
                insert(connection, "Profile", mapOf("publicKey" to person, "nostrEventId" to "e" + person.drop(1)))
            }
            payload(connection, "1".repeat(64), ceremonyRoom, 30381)
            payload(connection, "2".repeat(64), ceremonyRoom, 30387)
            payload(connection, "3".repeat(64), foundersRoom, 30382)
            payload(connection, "4".repeat(64), foundersRoom, 14)
            insert(connection, "ChatRoom", mapOf("id" to ceremonyRoom, "userPublicKey" to user, "mlsGroupState" to null, "initialGiftWrapPayloadId" to "1".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to foundersRoom, "userPublicKey" to user, "mlsGroupState" to null, "initialGiftWrapPayloadId" to "3".repeat(64)))
            insert(connection, "ChatRoom", mapOf("id" to sweptRoom, "userPublicKey" to user, "mlsGroupState" to null, "initialGiftWrapPayloadId" to null))
            insert(connection, "ChatRoom", mapOf("id" to sweptFoundersRoom, "userPublicKey" to user, "mlsGroupState" to null, "initialGiftWrapPayloadId" to null))
            listOf(ceremonyRoom, foundersRoom).forEachIndexed { i, room ->
                insert(connection, "Participant", mapOf("id" to (i + 1).toLong(), "participantPublicKey" to other, "chatRoomId" to room))
            }
            line(connection, 1, ceremonyRoom, "confederationCeremonyStarted", isUser = false, payload = null)
            line(connection, 2, foundersRoom, "confederationCeremonyComplete", isUser = false, payload = null)
            line(connection, 3, foundersRoom, "text", isUser = true, payload = null)
            line(connection, 4, foundersRoom, "text", isUser = true, payload = "4".repeat(64))
            line(connection, 5, sweptRoom, "confederationCeremonyStarted", isUser = false, payload = null)
            line(connection, 6, sweptFoundersRoom, "confederationCeremonyFailed", isUser = false, payload = null)
            line(connection, 7, sweptFoundersRoom, "text", isUser = true, payload = null)
            insert(
                connection, "ConfederationCeremony",
                mapOf("id" to ceremony, "chatRoomId" to ceremonyRoom, "proposalId" to proposal, "userPublicKey" to user, "basisJson" to "{}", "stage" to "DEALING"),
            )
            insert(connection, "Confederation", mapOf("id" to confederation, "proposalId" to proposal, "ceremonyId" to ceremony, "roster" to ByteArray(1)))

            insert(
                connection, "ConfederationCarry",
                mapOf(
                    "eventId" to signingEvent, "groupRoomId" to group, "direction" to ConfederationCarry.OUT, "confederationId" to confederation,
                    "eventJson" to "{}", "dueAt" to 1_790_000_000_000L, "doneAt" to null,
                ),
            )
        }
    }

    private val user = "f".repeat(64)
    private val other = "b".repeat(64)
    private val ceremonyRoom = "7".repeat(64)
    private val foundersRoom = "8".repeat(64)
    private val ceremony = "9".repeat(64)
    private val proposal = "6".repeat(64)
    private val sweptRoom = "0".repeat(64)
    private val sweptFoundersRoom = "5".repeat(64)

    private fun payload(connection: SQLiteConnection, id: String, room: String, kind: Long) = insert(
        connection, "GiftWrapPayload",
        mapOf("id" to id, "publicKey" to other, "chatRoomId" to room, "kind" to kind, "tags" to "[]", "content" to "{}", "giftWrapSealId" to null),
    )

    private fun line(connection: SQLiteConnection, id: Long, room: String, type: String, isUser: Boolean, payload: String?) = insert(
        connection, "ChatMessage",
        mapOf(
            "id" to id, "senderPublicKey" to other, "isUserMessage" to if (isUser) 1L else 0L, "chatRoomId" to room, "content" to "a line",
            "messageType" to type, "giftWrapPayloadId" to payload, "marmotGroupEventId" to null, "marmotInnerEventId" to null,
        ),
    )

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

    @Test
    fun `a ceremony room goes with its rounds, a founders' chat that was one keeps its room and messages, and the ceremony stays`(): Unit = runBlocking {
        writeV53()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            assertNull(database.chatRoomDao().findChatRoomById(ceremonyRoom), "a room that held nothing but the ceremony is gone")
            val founders = assertNotNull(database.chatRoomDao().findChatRoomById(foundersRoom), "the founders' chat stays")
            assertNull(founders.chatRoom.initialGiftWrapPayloadId, "it no longer names the ceremony message it was made by")
            assertEquals(listOf(other), founders.localParticipants.map { it.participant.participantPublicKey }, "with its members")
            val lines = database.chatMessageDao().getChatMessagesByChatRoomId(foundersRoom).map { it.chatMessage }
            assertEquals(listOf(3L, 4L), lines.map { it.id }.sorted(), "its two written messages, and no ceremony line")
            assertEquals(emptyList(), database.giftWrapPayloadDao().getByKinds(listOf(30379, 30380, 30381, 30382, 30383, 30384, 30385, 30387)), "no ceremony round is left")
            assertEquals(listOf("4".repeat(64)), database.giftWrapPayloadDao().getByChatRoomAndKinds(foundersRoom, listOf(14)).map { it.id })
            val kept = assertNotNull(database.confederationCeremonyDao().getCeremony(ceremony), "the ceremony survives its room")
            assertEquals(proposal, kept.proposalId)
            assertNotNull(database.confederationCeremonyDao().getConfederation(confederation), "and the confederation's record is untouched")
        } finally {
            database.close()
        }
    }

    @Test
    fun `ceremony lines find rooms whose payloads retention already swept without taking a shared chat`(): Unit = runBlocking {
        writeV53()

        val database = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            assertNull(database.chatRoomDao().findChatRoomById(sweptRoom), "the otherwise-empty ceremony room is gone")
            assertNotNull(database.chatRoomDao().findChatRoomById(sweptFoundersRoom), "the shared founders' chat stays")
            assertEquals(
                listOf(7L),
                database.chatMessageDao().getChatMessagesByChatRoomId(sweptFoundersRoom).map { it.chatMessage.id },
                "only its written message remains",
            )
        } finally {
            database.close()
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
