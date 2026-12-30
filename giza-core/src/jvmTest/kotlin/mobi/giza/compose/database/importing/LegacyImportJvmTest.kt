package mobi.giza.compose.database.importing

import androidx.room3.Room
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.keyStoreEncryption
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A legacy database read into the library's, once (docs/giza-library.md, D11).
 *
 * The source is built from the library's own exported schema, which is what a Bennu-family host's
 * tables are (Curare's v26 is column for column a subset of v74), plus what a host has and the
 * library does not: a column, a table. Its secrets are in the clear, as a host without the
 * library's at-rest sealing keeps them. Each test reads the result back through the library's own
 * DAOs, which open sealed columns and verify FROST state, so a row that came across wrongly sealed
 * or unauthenticated fails there rather than passing on a raw count.
 */
class LegacyImportJvmTest {

    private val target: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val source: SQLiteConnection = BundledSQLiteDriver().open(":memory:")

    @AfterTest
    fun close() {
        source.close()
        target.close()
    }

    private val library get() = LegacyFixture.library
    private val user = LegacyFixture.user
    private val roomId = LegacyFixture.roomId

    private fun create(vararg tables: String) = LegacyFixture.create(source, *tables)

    private fun seedLegacy() = LegacyFixture.seedLegacy(source)

    private fun LegacyImportReport.drop(table: String, reason: LegacyImportDrop.Reason) =
        dropped.single { it.table == table && it.reason == reason }

    @Test
    fun `a legacy profile comes across, and what has no counterpart is counted`(): Unit = runBlocking {
        seedLegacy()

        val report = target.importLegacy(source)

        assertEquals(1, report.imported["Profile"])
        assertEquals(1, report.imported["ChatRoom"])
        assertEquals(1, report.imported["DkgSession"])
        assertEquals(2, report.imported["FrostSigningSession"])
        assertEquals(1, report.imported["GroupSignedEvent"])
        assertEquals(1, report.imported["Relay"])
        assertEquals(1, report.imported["Participant"], "the member of a room that never came is not")

        assertEquals(1, report.drop("Profile", LegacyImportDrop.Reason.NO_COLUMN).rows)
        assertEquals("legacyNickname", report.drop("Profile", LegacyImportDrop.Reason.NO_COLUMN).column)
        assertEquals(2, report.drop("CuratedThing", LegacyImportDrop.Reason.NO_TABLE).rows)
        assertEquals(1, report.drop("Participant", LegacyImportDrop.Reason.ORPHANED).rows)
        assertFalse(target.isEmptyForLegacyImport())
    }

    @Test
    fun `secrets arrive sealed under the library's key and open through its DAOs`(): Unit = runBlocking {
        seedLegacy()
        target.importLegacy(source)

        assertEquals("plain-mls-state", target.chatRoomDao().getMlsGroupState(roomId))
        val dkg = target.dkgSessionDao().getSessionById("dkg", user)!!
        assertEquals("the-share", dkg.secretShare)
        assertEquals("r1-random", dkg.round1Random)

        // And never in the clear in the library's file.
        val raw = target.useReaderConnection { c ->
            c.usePrepared("SELECT `mlsGroupState` FROM `ChatRoom` WHERE `id` = ?") { it.bindText(1, roomId); it.step(); it.getText(0) }
        }
        assertNotEquals("plain-mls-state", raw)
        assertTrue(DatabaseSecretCipher.isEncryptedText(raw))
    }

    @Test
    fun `an unfinished signing session comes in closed, every nonce retired, and both verify`(): Unit = runBlocking {
        seedLegacy()
        val report = target.importLegacy(source)

        assertEquals(1, report.closedSigningSessions)
        // getSessionById checks each session's MAC and the ledger; an unauthenticated row throws.
        val open = target.frostSigningSessionDao().getSessionById("open", user)!!
        assertEquals(FrostSigningStage.FAILED, open.stage)
        assertTrue(open.failureReason!!.contains("propose it again"))
        assertEquals(FrostSigningStage.COMPLETE, target.frostSigningSessionDao().getSessionById("signed", user)!!.stage)

        for (session in listOf("open", "signed")) {
            val items = target.frostSigningSessionDao().getItems(session, user)
            assertEquals(listOf(""), items.map { it.nonceRandom }, "$session kept a nonce")
        }
    }

    /**
     * A legacy source keys its sessions by id alone, so a session's children carry no owner. Each
     * takes its parent's, which a source like that has exactly one of
     * (docs/two-profiles-in-one-group.md, D3); one whose parent never came has none, and is dropped.
     */
    @Test
    fun `a child with no owner takes its session's, and one with no session is dropped`(): Unit = runBlocking {
        seedLegacy()
        source.execSQL(
            "INSERT INTO `FrostSigningItem` (`sessionId`, `itemIndex`, `unsignedEventJson`, `eventId`, `nonceRandom`) " +
                "VALUES ('a-session-that-never-came', 0, '{}', '${"e".repeat(64)}', 'a-live-nonce')",
        )

        val report = target.importLegacy(source)

        assertEquals(2, report.imported["FrostSigningItem"])
        assertEquals(1, report.drop("FrostSigningItem", LegacyImportDrop.Reason.ORPHANED).rows)
        for (session in listOf("open", "signed")) {
            assertEquals(1, target.frostSigningSessionDao().getItems(session, user).size, "$session's item is its owner's")
        }
    }

    @Test
    fun `a secret sealed under another key cannot be opened here, so its row is dropped`(): Unit = runBlocking {
        seedLegacy()
        val elsewhere = DatabaseSecretCipher(RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES))
            .encryptText("someone else's state", "ChatRoom", "mlsGroupState", "x".repeat(64))
        source.execSQL(
            "INSERT INTO `ChatRoom` (`id`, `userPublicKey`, `mlsGroupState`, `createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('${"x".repeat(64)}', '$user', '$elsewhere', 1, 1, 1)",
        )

        val report = target.importLegacy(source)

        assertEquals(1, report.drop("ChatRoom", LegacyImportDrop.Reason.SEALED_ELSEWHERE).rows)
        assertEquals(1, report.imported["ChatRoom"])
    }

    @Test
    fun `rows the library's constraints refuse are counted as conflicts`(): Unit = runBlocking {
        // A host's own looser table: no primary key, nothing required.
        source.execSQL("CREATE TABLE `Relay` (`publicKey` TEXT, `type` TEXT, `url` TEXT, `read` INTEGER, `write` INTEGER)")
        source.execSQL(
            "INSERT INTO `Relay` VALUES ('$user', 'GENERAL', 'wss://one.example', 1, 1), " +
                "('$user', 'GENERAL', 'wss://one.example', 1, 1), ('$user', 'GENERAL', NULL, 1, 1)",
        )

        val report = target.importLegacy(source)

        assertEquals(1, report.imported["Relay"])
        assertEquals(2, report.drop("Relay", LegacyImportDrop.Reason.CONFLICT).rows, "a duplicate key and a missing url")
    }

    @Test
    fun `a library table the plan does not copy is counted, not copied`(): Unit = runBlocking {
        seedLegacy()
        create("InboxKey")
        source.execSQL(
            "INSERT INTO `InboxKey` (`chatRoomId`, `userPublicKey`, `generation`, `publicKey`, `ceremonyId`, `state`, `createdAt`) " +
                "VALUES ('$roomId', '$user', 0, '$user', 'c', 'ACTIVE', 1)",
        )

        val report = target.importLegacy(source)

        assertEquals(1, report.drop("InboxKey", LegacyImportDrop.Reason.NOT_IN_PLAN).rows)
        assertEquals(null, report.imported["InboxKey"])
    }

    @Test
    fun `blob secrets arrive sealed, and device-group keys lowercased as the library keeps them`(): Unit = runBlocking {
        seedLegacy()
        create("MarmotSenderRatchet", "MarmotDeviceGroupState")
        val ratchet = byteArrayOf(1, 2, 3, 4)
        val deviceState = byteArrayOf(9, 8, 7)
        val owner = "AB".repeat(32)
        val group = "CD".repeat(16)
        source.prepare("INSERT INTO `MarmotSenderRatchet` VALUES (?, 3, 0, 7, ?)").use {
            it.bindText(1, roomId)
            it.bindBlob(2, ratchet)
            it.step()
        }
        source.prepare("INSERT INTO `MarmotDeviceGroupState` (`ownerPublicKey`, `nostrGroupId`, `state`) VALUES (?, ?, ?)").use {
            it.bindText(1, owner)
            it.bindText(2, group)
            it.bindBlob(3, deviceState)
            it.step()
        }

        target.importLegacy(source)

        assertTrue(ratchet.contentEquals(target.marmotSenderRatchetDao().forChatRoomId(roomId)!!.record))
        val state = target.marmotDeviceGroupStateDao().get(owner.lowercase(), group.lowercase())!!
        assertTrue(deviceState.contentEquals(state.state))
        val (rawOwner, rawRecord) = target.useReaderConnection { c ->
            c.usePrepared("SELECT `ownerPublicKey`, `state` FROM `MarmotDeviceGroupState`") { it.step(); it.getText(0) to it.getBlob(1) }
        }
        assertEquals(owner.lowercase(), rawOwner)
        assertTrue(DatabaseSecretCipher.hasEncryptedBlobMagic(rawRecord))
    }

    @Test
    fun `a value the library has no name for drops its row instead of failing the first read`(): Unit = runBlocking {
        seedLegacy()
        source.execSQL(
            "INSERT INTO `DkgSession` (`id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `threshold`, " +
                "`participantCount`, `stage`, `hostPublicKey`, `round1Random`, `round2AuxRandom`, `createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('odd', '$roomId', '$user', '$user', 2, 3, 'A_STAGE_ONLY_THE_HOST_HAD', '$user', 'r', 'r', 1, 1, 1)",
        )

        val report = target.importLegacy(source)

        val drop = report.drop("DkgSession", LegacyImportDrop.Reason.UNKNOWN_VALUE)
        assertEquals("stage" to 1L, drop.column to drop.rows)
        assertEquals(1, report.imported["DkgSession"])
        assertEquals(null, target.dkgSessionDao().getSessionById("odd", user))
        assertEquals("the-share", target.dkgSessionDao().getSessionById("dkg", user)!!.secretShare)
    }

    @Test
    fun `a host table with an odd name is counted, and does not stop the import`(): Unit = runBlocking {
        seedLegacy()
        source.execSQL("CREATE TABLE \"odd `name\"\" here\" (`x` INTEGER)")
        source.execSQL("INSERT INTO \"odd `name\"\" here\" VALUES (1), (2)")

        val report = target.importLegacy(source)

        assertEquals(2, report.drop("odd `name\" here", LegacyImportDrop.Reason.NO_TABLE).rows)
        assertEquals(1, report.imported["Profile"])
    }

    @Test
    fun `an import into a library database in use is refused`(): Unit = runBlocking {
        seedLegacy()
        target.importLegacy(source)

        assertFailsWith<LegacyImportRefusedException> { target.importLegacy(source) }
    }

    /**
     * A row anywhere is a database in use. Merged into, a key package of the same id would keep
     * this database's private keys while the report counted the old one's as imported.
     */
    @Test
    fun `a library database with a row in any table refuses the import`(): Unit = runBlocking {
        seedLegacy()
        create("MarmotKeyPackageBundle")
        val bundle = "INSERT INTO `MarmotKeyPackageBundle` (`id`, `publicKey`, `tlsEncodedMarmotKeyPackage`, " +
            "`ncryptsecInitPrivateKey`, `ncryptsecEncryptionPrivateKey`, `ncryptsecSignaturePrivateKey`, `consumed`, " +
            "`rotated`, `createdAt`, `updatedAt`, `savedAt`) VALUES ('kp', '$user', X'00', ?, ?, ?, 0, 0, 1, 1, 1)"
        source.prepare(bundle).use { for (i in 1..3) it.bindText(i, "the-old-key"); it.step() }

        for ((table, insert) in listOf(
            "Relay" to "INSERT INTO `Relay` VALUES ('$user', 'GENERAL', 'wss://here.example', 1, 1)",
            "MarmotKeyPackageBundle" to bundle,
        )) {
            val occupied = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            try {
                occupied.useWriterConnection { t ->
                    t.usePrepared(insert) { stmt ->
                        if (table == "MarmotKeyPackageBundle") for (i in 1..3) stmt.bindText(i, "this-database's-key")
                        stmt.step()
                    }
                }
                assertFalse(occupied.isEmptyForLegacyImport(), table)
                val refused = assertFailsWith<LegacyImportRefusedException>(table) { occupied.importLegacy(source) }
                assertTrue(refused.message!!.contains(table), refused.message)
                assertEquals(LegacyImportLedger.State.NOT_IMPORTED, LegacyImportLedger(occupied).onLaunch(), table)
            } finally {
                occupied.close()
            }
        }
    }

    @Test
    fun `a table the library would never name, in the library database, refuses the import`(): Unit = runBlocking {
        seedLegacy()
        target.useWriterConnection { t -> t.usePrepared("CREATE TABLE \"host's table\" (`x` INTEGER)") { it.step() } }

        assertFalse(target.isEmptyForLegacyImport())
        assertFailsWith<LegacyImportRefusedException> { target.importLegacy(source) }
    }

    @Test
    fun `a table with no column in common drops every row, and says so in rows`(): Unit = runBlocking {
        source.execSQL("CREATE TABLE `Relay` (`address` TEXT, `flags` INTEGER)")
        source.execSQL("INSERT INTO `Relay` VALUES ('wss://one.example', 1), ('wss://two.example', NULL)")

        val report = target.importLegacy(source)

        assertEquals(2, report.dropped.single { it.table == "Relay" && it.column == null }.rows)
        assertEquals(2, report.droppedRows)
        assertEquals(null, report.imported["Relay"], "a table nothing came from is not reported imported")
    }

    @Test
    fun `a failure midway leaves the library empty, and a retry succeeds`(): Unit = runBlocking {
        seedLegacy()
        assertTrue(target.isEmptyForLegacyImport())

        val failing = LegacyImport(target, LegacyImportPlan.Default).apply {
            afterStageForTest = { stage -> if (stage == "dkg") throw IllegalStateException("power cut") }
        }
        assertFailsWith<IllegalStateException> { failing.run(source) }

        assertTrue(target.isEmptyForLegacyImport(), "rows from the stages before the failure survived it")
        assertEquals(null, target.chatRoomDao().getMlsGroupState(roomId))

        val report = target.importLegacy(source)
        assertEquals(1, report.imported["ChatRoom"])
        assertEquals(1, report.closedSigningSessions)
    }

    /**
     * A file-backed library database checks every FROST session against its MAC and the ledger,
     * and the ledger against the state epoch, when it is opened cold. An import that wrote
     * sessions any other way than the library's own writers would pass in memory and fail here.
     */
    @Test
    fun `a file-backed library database opens cold after an import`(): Unit = runBlocking {
        seedLegacy()
        val dir = Files.createTempDirectory("legacy-import-").toFile()
        // The desktop key store the database key is wrapped by, as the other file-backed tests open it.
        JvmKeyStore.unlock("legacy-import".toCharArray(), dir)
        keyStoreEncryption("PHOENIX_KEY_NO_AUTH", byteArrayOf(0))
        try {
            fun open() = getRoomDatabase(
                builder = Room.databaseBuilder<GizaDatabase>(name = File(dir, "aux.db").absolutePath),
                secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(dir.absolutePath.toPath()),
            )
            val first = open()
            try {
                first.importLegacy(source)
            } finally {
                first.close()
            }

            val reopened = open()
            try {
                assertEquals(FrostSigningStage.FAILED, reopened.frostSigningSessionDao().getSessionById("open", user)!!.stage)
                assertEquals(FrostSigningStage.COMPLETE, reopened.frostSigningSessionDao().getSessionById("signed", user)!!.stage)
                assertEquals("plain-mls-state", reopened.chatRoomDao().getMlsGroupState(roomId))
                assertFalse(reopened.isEmptyForLegacyImport())
            } finally {
                reopened.close()
            }
        } finally {
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the source is opened read-only`() {
        val file = Files.createTempFile("legacy", ".db").toFile()
        try {
            BundledSQLiteDriver().open(file.path).use { it.execSQL("CREATE TABLE `T` (`x` INTEGER)") }
            openLegacyReadOnly(file.path).use { readOnly ->
                assertFailsWith<Exception> { readOnly.execSQL("INSERT INTO `T` VALUES (1)") }
            }
        } finally {
            file.delete()
        }
    }

    private fun keyState(parentColumns: String = "", parentValues: String = "") = source.execSQL(
        "INSERT INTO `GroupKeyState` (`chatRoomId`, `dkgSessionId`, `thresholdPublicKey`, `derivationPath`, " +
            "`announcedBy`, `announcedAt`$parentColumns, `createdAt`, `updatedAt`, `savedAt`) " +
            "VALUES ('$roomId', 'dkg', '02${"ab".repeat(32)}', 'm/9420/0/0', '$roomId', 1700000000$parentValues, 1, 1, 1)",
    )

    private val parentRoom = "9".repeat(64)
    private val certificate = """{"id":"aa","pubkey":"${"9".repeat(64)}","kind":30329,"tags":[],"content":"","sig":"dd","created_at":1}"""

    @Test
    fun `a host's key state parent, in the columns before schema 76, comes across as a lineage row`(): Unit = runBlocking {
        seedLegacy()
        create("GroupKeyState")
        keyState(", `parentChatRoomId`, `birthCertificateJson`", ", '$parentRoom', '$certificate'")

        val report = target.importLegacy(source)

        assertEquals(1, report.imported["GroupKeyState"])
        assertEquals(1, report.imported["GroupKeyStateParent"])
        assertTrue(report.dropped.none { it.table == "GroupKeyState" }, "the two columns are carried, not dropped")
        val lineage = target.groupKeyStateDao().getParentsByChatRoomId(roomId)
        assertEquals(listOf(parentRoom), lineage.map { it.parentChatRoomId })
        assertEquals(certificate, lineage.single().birthCertificateJson)
    }

    @Test
    fun `half a legacy parent is reported under the half that was lost`(): Unit = runBlocking {
        seedLegacy()
        create("GroupKeyState")
        keyState(", `birthCertificateJson`", ", '$certificate'")

        val report = target.importLegacy(source)

        assertEquals(1, report.imported["GroupKeyState"])
        assertEquals(null, report.imported["GroupKeyStateParent"])
        val drop = report.drop("GroupKeyState", LegacyImportDrop.Reason.NO_COLUMN)
        assertEquals("birthCertificateJson", drop.column)
        assertEquals(1, drop.rows)
        assertTrue(target.groupKeyStateDao().getParentsByChatRoomId(roomId).isEmpty())
    }

    @Test
    fun `a host's GroupKeyStateParent is copied as it is`(): Unit = runBlocking {
        seedLegacy()
        create("GroupKeyState", "GroupKeyStateParent")
        keyState()
        source.execSQL(
            "INSERT INTO `GroupKeyStateParent` (`chatRoomId`, `parentChatRoomId`, `birthCertificateJson`) VALUES " +
                "('$roomId', '$parentRoom', '$certificate'), ('$roomId', '${"8".repeat(64)}', '$certificate')",
        )

        val report = target.importLegacy(source)

        assertEquals(2, report.imported["GroupKeyStateParent"])
        assertEquals(2, target.groupKeyStateDao().getParentsByChatRoomId(roomId).size)
    }

    @Test
    fun `every table the plan names is a library table`() {
        val unknown = LegacyImportPlan.Default.stages.flatMap { it.tables }.filter { it !in library }
        assertEquals(emptyList(), unknown)
    }
}

/** A legacy database built from the library's own exported schema; shared with the ledger's tests. */
internal object LegacyFixture {
    private val schemas: File =
        (File("schemas").takeIf { it.isDirectory } ?: File("giza-core/schemas"))
            .resolve("mobi.giza.compose.database.GizaDatabase")

    private fun entities(version: Int): Map<String, JsonObject> =
        Json.parseToJsonElement(schemas.resolve("$version.json").readText())
            .jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }
            .associateBy { it["tableName"]!!.jsonPrimitive.content }

    /** The library's tables as they are now. */
    val library: Map<String, JsonObject> by lazy { entities(77) }

    /**
     * A Bennu-family host's tables, which are v75's: a key state's one parent in two columns. A
     * table v75 does not have -- Mantra's `GroupKeyStateParent` -- is made as the library makes it.
     */
    private val legacy: Map<String, JsonObject> by lazy { entities(75) }

    fun create(source: SQLiteConnection, vararg tables: String) {
        for (table in tables) {
            val entity = legacy[table] ?: library.getValue(table)
            val sql = entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
            source.execSQL(sql)
        }
    }

    val user = "a".repeat(64)
    val roomId = "b".repeat(64)
    val profileEvent = "c".repeat(64)

    /** A small legacy profile with one group: a room, a member, a ceremony, two signing sessions, a signed event. */
    fun seedLegacy(source: SQLiteConnection) {
        create(
            source,
            "NostrEvent", "Profile", "ChatRoom", "Participant", "DkgSession",
            "FrostSigningSession", "FrostSigningItem", "GroupSignedEvent", "Relay",
        )
        // What a host has and the library does not.
        source.execSQL("ALTER TABLE `Profile` ADD COLUMN `legacyNickname` TEXT")
        source.execSQL("CREATE TABLE `CuratedThing` (`id` TEXT NOT NULL PRIMARY KEY, `body` TEXT)")
        source.execSQL("INSERT INTO `CuratedThing` VALUES ('one', 'x'), ('two', 'y')")

        source.execSQL(
            "INSERT INTO `NostrEvent` (`id`, `pubKey`, `kind`, `tags`, `content`, `sig`, `createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('$profileEvent', '$user', 0, '[]', '{\"name\":\"Owner\"}', '${"d".repeat(128)}', 1, 1, 1)",
        )
        source.execSQL(
            "INSERT INTO `Profile` (`publicKey`, `nostrEventId`, `createdAt`, `updatedAt`, `savedAt`, `legacyNickname`) " +
                "VALUES ('$user', '$profileEvent', 1, 1, 1, 'owner')",
        )
        source.execSQL(
            "INSERT INTO `ChatRoom` (`id`, `userPublicKey`, `mlsGroupState`, `createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('$roomId', '$user', 'plain-mls-state', 1, 1, 1)",
        )
        source.execSQL(
            "INSERT INTO `Participant` (`id`, `participantPublicKey`, `chatRoomId`, `createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES (1, '$user', '$roomId', 1, 1, 1), (2, '$user', 'a-room-that-never-came', 1, 1, 1)",
        )
        source.execSQL(
            "INSERT INTO `DkgSession` (`id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `threshold`, " +
                "`participantCount`, `stage`, `hostPublicKey`, `round1Random`, `round2AuxRandom`, `secretShare`, " +
                "`createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('dkg', '$roomId', '$user', '$user', 2, 3, 'COMPLETE', '$user', 'r1-random', 'r2-random', " +
                "'the-share', 1, 1, 1)",
        )
        for ((id, stage) in listOf("signed" to "COMPLETE", "open" to "COLLECTING_NONCES")) {
            source.execSQL(
                "INSERT INTO `FrostSigningSession` (`id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, " +
                    "`dkgSessionId`, `threshold`, `participantCount`, `signerId`, `stage`, `createdAt`, `updatedAt`, `savedAt`) " +
                    "VALUES ('$id', '$roomId', '$user', '$user', 'dkg', 2, 3, 1, '$stage', 1, 1, 1)",
            )
            source.execSQL(
                "INSERT INTO `FrostSigningItem` (`sessionId`, `itemIndex`, `unsignedEventJson`, `eventId`, `nonceRandom`) " +
                    "VALUES ('$id', 0, '{}', '${"e".repeat(64)}', 'a-live-nonce')",
            )
        }
        source.execSQL(
            "INSERT INTO `GroupSignedEvent` (`id`, `chatRoomId`, `publicKey`, `kind`, `tags`, `content`, `signature`, " +
                "`createdAt`, `updatedAt`, `savedAt`) " +
                "VALUES ('${"f".repeat(64)}', '$roomId', '$roomId', 1, '[]', 'hello', '${"0".repeat(128)}', 1, 1, 1)",
        )
        source.execSQL(
            "INSERT INTO `Relay` (`publicKey`, `type`, `url`, `read`, `write`) VALUES ('$user', 'GENERAL', 'wss://relay.example', 1, 1)",
        )
    }
}
