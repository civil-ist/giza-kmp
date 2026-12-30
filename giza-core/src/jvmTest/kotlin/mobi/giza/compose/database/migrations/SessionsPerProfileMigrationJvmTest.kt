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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase

/**
 * MIGRATION_75_76 (docs/two-profiles-in-one-group.md, D3), through Room, on a real v75 file.
 *
 * Every table the migration rebuilds holds rows, children included, and some rows a v75 file
 * could only hold if foreign keys had been off when they were written. After Room has opened it
 * at v76 -- which is Room checking the rebuilt tables against the entities -- the file is opened
 * again with foreign keys **on** and checked: nothing cascaded away, every child took its
 * parent's owner, and the key is the profile's.
 */
class SessionsPerProfileMigrationJvmTest {

    private val directory: File = Files.createTempDirectory("giza-sessions-per-profile").toFile()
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

    private val alice = "a1".repeat(32)
    private val bob = "b0".repeat(32)
    private val room = "c0".repeat(32)
    private val ceremony = "d0".repeat(32)
    private val signing = "e0".repeat(32)
    private val refresh = "f1".repeat(32)
    private val repair = "f2".repeat(32)
    private val inbox = "f3".repeat(32)
    private val gone = "99".repeat(32)
    private val now = 1_800_000_000L

    private fun SQLiteConnection.insert(table: String, vararg values: Pair<String, Any?>) {
        val columns = values.joinToString(", ") { "`${it.first}`" }
        val placeholders = values.joinToString(", ") { "?" }
        prepare("INSERT INTO `$table` ($columns) VALUES ($placeholders)").use { statement ->
            values.forEachIndexed { index, (_, value) ->
                when (value) {
                    null -> statement.bindNull(index + 1)
                    is Long -> statement.bindLong(index + 1, value)
                    is Int -> statement.bindLong(index + 1, value.toLong())
                    else -> statement.bindText(index + 1, value.toString())
                }
            }
            statement.step()
        }
    }

    private val stamps = arrayOf("createdAt" to now, "updatedAt" to now, "savedAt" to now)

    /** A v75 database holding one of everything the migration touches, and a few strays. */
    private fun writeV75() {
        BundledSQLiteDriver().open(file.absolutePath).use { c ->
            schema(75)["entities"]!!.jsonArray.map { it.jsonObject }.forEach { entity ->
                val table = entity["tableName"]!!.jsonPrimitive.content
                c.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray.orEmpty().forEach { index ->
                    c.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema(75)["setupQueries"]!!.jsonArray.forEach { c.execSQL(it.jsonPrimitive.content) }

            c.insert("NostrEvent", "id" to "0e".repeat(32), "pubKey" to alice, "kind" to 0, "tags" to "[]", "content" to "{}", "sig" to "00".repeat(64), *stamps)
            c.insert("Profile", "publicKey" to alice, "nostrEventId" to "0e".repeat(32), *stamps)
            c.insert("ChatRoom", "id" to room, "userPublicKey" to alice, "subject" to "Ekklesia", *stamps)

            c.insert(
                "DkgSession", "id" to ceremony, "chatRoomId" to room, "coordinatorPublicKey" to alice, "userPublicKey" to alice,
                "threshold" to 2, "participantCount" to 3, "stage" to "COMPLETE", "hostPublicKey" to "02" + "11".repeat(32),
                "round1Random" to "", "round2AuxRandom" to "", "thresholdPublicKey" to "02" + "22".repeat(32), *stamps,
            )
            listOf(alice, bob).forEach { sender ->
                c.insert("DkgParticipantMessage", "sessionId" to ceremony, "participantPublicKey" to sender, "kind" to 30410, "payload" to "02" + sender.take(64), "createdAt" to now)
            }
            // Written while foreign keys were off: a message for a ceremony that is gone.
            c.insert("DkgParticipantMessage", "sessionId" to gone, "participantPublicKey" to bob, "kind" to 30410, "payload" to "00", "createdAt" to now)
            c.insert("KeyShareGeneration", "dkgSessionId" to ceremony, "generation" to 1, "secretShare" to null, "publicShares" to "02aa", "state" to "ACTIVE", *stamps)
            c.insert("KeyShareMember", "dkgSessionId" to ceremony, "generation" to 1, "participantId" to 0, "memberPublicKey" to alice, "hostPublicKey" to "02bb", "standing" to "LIVE", *stamps)

            c.insert(
                "FrostSigningSession", "id" to signing, "chatRoomId" to room, "coordinatorPublicKey" to alice, "userPublicKey" to alice,
                "dkgSessionId" to ceremony, "threshold" to 2, "participantCount" to 3, "signerId" to 0, "stage" to "COMPLETE",
                // Unauthenticated, as a session from before v57 is: the open seals it, through the
                // owner-scoped backfill, and then rebuilds the ledger from it.
                "stateAuthMac" to null, *stamps,
            )
            c.insert("FrostSigningItem", "sessionId" to signing, "itemIndex" to 0, "unsignedEventJson" to "{}", "eventId" to "ee".repeat(32), "nonceRandom" to "")
            c.insert("FrostSignerMessage", "sessionId" to signing, "signerPublicKey" to bob, "kind" to 30321, "payload" to "03", "createdAt" to now)
            c.insert("FrostSigningSessionLedger", "sessionId" to signing, "stateAuthMac" to "mac-of-the-session")
            // A ledger row whose session is already gone: still divergent afterwards, as before.
            c.insert("FrostSigningSessionLedger", "sessionId" to gone, "stateAuthMac" to "mac-of-nothing")
            c.insert("ConfederationSigning", "sessionId" to signing, "rumorJson" to "{}", "createdAt" to now)

            c.insert(
                "ShareRefreshSession", "id" to refresh, "chatRoomId" to room, "dkgSessionId" to ceremony, "coordinatorPublicKey" to alice,
                "userPublicKey" to alice, "baseGeneration" to 0, "recipientIds" to "0,1,2", "stage" to "COMPLETE",
                "round1Random" to "", "auxRandom" to "", *stamps,
            )
            c.insert("ShareRefreshMessage", "sessionId" to refresh, "participantPublicKey" to bob, "kind" to 30420, "payload" to "{}", *stamps)
            c.insert("ShareRefreshConfirmation", "dkgSessionId" to ceremony, "baseGeneration" to 0, "refreshSessionId" to refresh, "confirmedAt" to now)
            // The one rule that keeps a group from splitting, for a key this device does not hold.
            c.insert("ShareRefreshConfirmation", "dkgSessionId" to gone, "baseGeneration" to 0, "refreshSessionId" to gone, "confirmedAt" to now)

            c.insert(
                "ShareRepairSession", "id" to repair, "chatRoomId" to room, "dkgSessionId" to ceremony, "generation" to 1, "targetId" to 2,
                "targetPublicKey" to bob, "targetHostPublicKey" to "02cc", "helperIds" to "0,1", "userPublicKey" to alice,
                "stage" to "COLLECTING", "sessionRandom" to "", "approvalRequested" to 0, *stamps,
            )
            c.insert("ShareRepairMessage", "sessionId" to repair, "senderPublicKey" to bob, "kind" to 30440, "recipientPublicKey" to "", "payload" to "{}", *stamps)

            c.insert(
                "InboxKeyCeremony", "id" to inbox, "chatRoomId" to room, "generation" to 0, "coordinatorPublicKey" to alice, "userPublicKey" to alice,
                "participantPublicKeys" to "$alice,$bob", "stage" to "COMPLETE", "lastMessageAt" to now, "createdAt" to now, "updatedAt" to now,
            )
            c.insert("InboxKeyCeremonyMessage", "sessionId" to inbox, "senderPublicKey" to bob, "kind" to 30410, "payload" to "{}", "receivedAt" to now)

            c.execSQL("PRAGMA user_version = 75")
        }
    }

    private fun <T> query(sql: String, read: (androidx.sqlite.SQLiteStatement) -> T): List<T> =
        BundledSQLiteDriver().open(file.absolutePath).use { c ->
            c.prepare(sql).use { statement -> buildList { while (statement.step()) add(read(statement)) } }
        }

    private fun count(table: String): Long = query("SELECT COUNT(*) FROM `$table`") { it.getLong(0) }.single()

    private fun owners(table: String): List<String> = query("SELECT DISTINCT `userPublicKey` FROM `$table` ORDER BY 1") { it.getText(0) }

    private fun primaryKey(table: String): List<String> =
        query("PRAGMA table_info(`$table`)") { it.getLong(5) to it.getText(1) }.filter { it.first > 0 }.sortedBy { it.first }.map { it.second }

    private fun migrateThroughRoom(also: suspend (GizaDatabase) -> Unit = {}) = runBlocking {
        val db = getRoomDatabase(Room.databaseBuilder<GizaDatabase>(name = file.absolutePath))
        try {
            // Room validates every rebuilt table against its entity on the first use.
            assertEquals(listOf(alice), db.dkgSessionDao().getOwnersOf(ceremony), "the ceremony survived, with its owner")
            also(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `every row survives, with the owner of the row it belongs to`() {
        writeV75()
        migrateThroughRoom()

        val sessions = listOf("DkgSession", "FrostSigningSession", "ShareRefreshSession", "ShareRepairSession", "InboxKeyCeremony")
        sessions.forEach { table ->
            assertEquals(1, count(table), table)
            assertEquals(listOf("id", "userPublicKey"), primaryKey(table), "$table is keyed by the profile")
        }

        val children = mapOf(
            "DkgParticipantMessage" to 2L, "KeyShareGeneration" to 1L, "KeyShareMember" to 1L,
            "FrostSigningItem" to 1L, "FrostSignerMessage" to 1L, "ConfederationSigning" to 1L,
            "ShareRefreshMessage" to 1L, "ShareRefreshConfirmation" to 1L, "ShareRepairMessage" to 1L, "InboxKeyCeremonyMessage" to 1L,
        )
        children.forEach { (table, rows) ->
            assertEquals(rows, count(table), "$table kept its rows")
            assertEquals(listOf(alice), owners(table), "$table took its parent's owner")
            assertTrue("userPublicKey" in primaryKey(table), "$table has the owner in its key")
        }

        // A test key's open seals the session and rebuilds the ledger from it, row for row.
        val sealed = query("SELECT `stateAuthMac` FROM `FrostSigningSession`") { it.getText(0) }.single()
        assertEquals(listOf(Triple(signing, alice, sealed)), query("SELECT `sessionId`, `userPublicKey`, `stateAuthMac` FROM `FrostSigningSessionLedger`") { Triple(it.getText(0), it.getText(1), it.getText(2)) })

        assertEquals(emptyList(), query("SELECT `name` FROM `sqlite_master` WHERE `name` LIKE '%_v75'") { it.getText(0) }, "no backup is left behind")
    }

    /**
     * The migration on its own, without the open that follows it: a ledger row takes its session's
     * owner, and one whose session was already gone keeps diverging rather than being dropped.
     */
    @Test
    fun `the migration alone keeps the ledger's evidence and drops only what has no owner`() {
        writeV75()
        BundledSQLiteDriver().open(file.absolutePath).use { c -> runBlocking { MIGRATION_75_76.migrate(c) } }

        assertEquals(
            listOf("" to gone, alice to signing),
            query("SELECT `userPublicKey`, `sessionId` FROM `FrostSigningSessionLedger` ORDER BY 1") { it.getText(0) to it.getText(1) },
        )
        assertEquals(listOf(ceremony), query("SELECT DISTINCT `sessionId` FROM `DkgParticipantMessage`") { it.getText(0) }, "the message for a ceremony that is gone has no owner to take")
        assertEquals(listOf(ceremony), query("SELECT `dkgSessionId` FROM `ShareRefreshConfirmation`") { it.getText(0) }, "nor the confirmation for a key this device never held")
    }

    @Test
    fun `with foreign keys on, nothing points nowhere`() {
        writeV75()
        migrateThroughRoom()

        val violations = BundledSQLiteDriver().open(file.absolutePath).use { c ->
            c.execSQL("PRAGMA foreign_keys = ON")
            c.prepare("PRAGMA foreign_key_check").use { statement ->
                buildList { while (statement.step()) add(statement.getText(0)) }
            }
        }
        assertEquals(emptyList(), violations)
    }

    /** What the key is for: a second profile on the phone can now hold the same ceremony. */
    @Test
    fun `a second profile's row of the same ceremony sits beside the first`() {
        writeV75()
        migrateThroughRoom { db ->
            val alices = assertNotNull(db.dkgSessionDao().getSessionById(ceremony, alice))
            assertNull(db.dkgSessionDao().getSessionById(ceremony, bob), "nobody else's row is handed to Bob")

            db.dkgSessionDao().upsert(alices.copy(userPublicKey = bob, hostPublicKey = "02" + "33".repeat(32)))

            assertEquals(listOf(alice, bob), db.dkgSessionDao().getOwnersOf(ceremony))
            assertEquals("02" + "11".repeat(32), db.dkgSessionDao().getSessionById(ceremony, alice)?.hostPublicKey, "Alice's row is untouched")
            assertEquals(2, db.dkgSessionDao().getMessagesByKind(ceremony, alice, 30410).size, "and so is her view of the ritual")
            assertEquals(0, db.dkgSessionDao().getMessagesByKind(ceremony, bob, 30410).size, "Bob starts with a view of his own")
        }
    }
}
