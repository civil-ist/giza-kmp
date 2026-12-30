package mobi.giza.compose.database.importing

import androidx.room3.useWriterConnection
import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import co.touchlab.kermit.Logger
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.crypto.DatabaseSecretMigration
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.database.model.LegacyImportRecord
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.security.DatabaseSecretCipher
import kotlin.time.Clock

/**
 * An adopting app's old database, read once into the library's (docs/giza-library.md, D11).
 *
 * A host that forked from Bennu keeps its own Room numbering over the same table names, so no
 * library migration can mean both. Instead the host opens its last database read-only
 * ([openLegacyReadOnly]) and hands it to [GizaDatabase.importLegacy] on first launch, while the library
 * database is still empty. What the library has no counterpart for is dropped and counted in the
 * [LegacyImportReport]; nothing is guessed.
 *
 * ### All or nothing
 *
 * The whole import is one transaction on the library database, inside the same monotonic state
 * advance every MLS and FROST write takes. A failure anywhere rolls every row back, so the old
 * database stays in charge and the host can retry or keep running its old build. The source is
 * opened read-only and never written.
 *
 * ### Secrets go in sealed
 *
 * The library keeps MLS state, key-package private keys, DKG randomness and shares and FROST
 * nonces sealed under its database key ([DatabaseSecretMigration]'s specs). A legacy database
 * holds them in the clear. Each is sealed as it is inserted, under the same table, column and row
 * key the library's own legacy migration uses, so the clear value never reaches the library's
 * file. A value that is already sealed belongs to some other database's key, cannot be opened
 * here, and its row is dropped ([LegacyImportDrop.Reason.SEALED_ELSEWHERE]).
 *
 * ### Signing sessions come in closed
 *
 * Every imported FROST nonce is retired, and a session that had not finished is closed as failed
 * ([LegacyImportReport.closedSigningSessions]). If an import fails, the old build may run on and
 * spend those nonces; a retried import must not hand the same ones to the library, because two
 * signatures under one FROST nonce give the key away. The group asks again for what it still
 * wants signed. Finished sessions keep their record, now authenticated and in the ledger.
 *
 * ### Order
 *
 * Rows are copied in [LegacyImportPlan.Default]'s order, the plan's own: profiles, rooms with
 * their MLS state, memberships, DKG, FROST, signed events, nostr events, then relays and
 * settings. Foreign keys cross that order (a profile names its metadata event, which is a nostr
 * event), so they are checked at the end rather than per row, and a row whose parent never
 * arrived is dropped as [LegacyImportDrop.Reason.ORPHANED].
 *
 * ### The record
 *
 * The same transaction writes a [LegacyImportRecord], so a committed import is always recorded
 * and an uncommitted one never is. [LegacyImportLedger] reads it; nothing has to be inferred from
 * the database being in use.
 */
public suspend fun GizaDatabase.importLegacy(
    source: SQLiteConnection,
    plan: LegacyImportPlan = LegacyImportPlan.Default,
): LegacyImportReport = LegacyImport(this, plan).run(source)

/**
 * Whether this library database holds nothing an import could collide with: not one row in any
 * table but the two the library fills on open, `DatabaseStateEpoch` and
 * `FrostSigningSessionLedger`. A `LegacyImportRecord` counts: it is an import already. A table with
 * a name the library would never give one counts too. An import is refused otherwise, so it never merges into
 * rows already here -- a key package of the same id would keep this database's keys, not the old
 * one's. Being in use is not proof of an import; [LegacyImportLedger] reads the record an import
 * leaves.
 */
public suspend fun GizaDatabase.isEmptyForLegacyImport(): Boolean =
    useWriterConnection { t -> t.firstOccupiedTable() == null }

/** Opens a legacy database file without the ability to write to it. */
public fun openLegacyReadOnly(path: String): SQLiteConnection =
    BundledSQLiteDriver().open(path, SQLITE_OPEN_READONLY)

/** One stage of a legacy import: the library tables copied together, in order. */
public class LegacyImportStage(
    public val name: String,
    public val tables: List<String>,
)

/** The order a legacy import copies tables in. */
public class LegacyImportPlan(
    public val stages: List<LegacyImportStage>,
) {
    public companion object {
        /**
         * D11's order. A table listed here and missing from the source is skipped; a table in the
         * source and in no stage is dropped and counted, so a new library table that a host's
         * database could carry is a line here, not a silent loss.
         */
        public val Default: LegacyImportPlan = LegacyImportPlan(
            listOf(
                LegacyImportStage(
                    "profiles",
                    listOf("Profile", "Connection", "MarmotKeyPackageBundle", "MarmotKeyPackage"),
                ),
                LegacyImportStage(
                    "rooms",
                    listOf(
                        "ChatRoom", "MarmotRouting", "MarmotRetainedEpochSecret", "MarmotSenderRatchet",
                        "MarmotCommitResult", "MarmotPublishObligation", "MarmotOutboundGate",
                        "MarmotDeviceGroupBlob", "MarmotDeviceGroupState", "MarmotDeviceGroupRetainedEpoch",
                    ),
                ),
                LegacyImportStage("memberships", listOf("Participant")),
                LegacyImportStage(
                    "dkg",
                    listOf(
                        "DkgSession", "DkgParticipantMessage", "GroupKeyState", "GroupKeyStateParent",
                        "KeyShareGeneration", "KeyShareMember",
                    ),
                ),
                LegacyImportStage("frost", listOf("FrostSigningSession", "FrostSigningItem", "FrostSignerMessage")),
                LegacyImportStage("signed events", listOf("GroupSignedEvent")),
                LegacyImportStage(
                    "nostr events",
                    listOf(
                        "NostrEvent", "NostrEventRelay", "UnsignedNostrEvent",
                        "GiftWrapMessage", "GiftWrapSeal", "GiftWrapPayload",
                        "MarmotGroupEvent", "MarmotInnerEvent",
                        "ChatMessage", "ChatMessageNostrEventRelation",
                        "ChatMessageBroadcastNostrEventRequestRelation", "ChatMessageBroadcastNostrEventReceiptRelation",
                        "Post", "Reaction", "Mention", "Zap",
                        "InReplyToRelation", "QuotedRelation", "RepostedRelation",
                    ),
                ),
                LegacyImportStage(
                    "relays and settings",
                    listOf(
                        "Relay", "RecentSearch", "ChatPreferences", "DisappearingSetting", "DeliveryReceiptSetting",
                        "BroadcastNostrEventRequest", "BroadcastNostrEventReceipt",
                        "SynchronizeNostrEventRequest", "SynchronizeNostrEventResult",
                        "NegentropySynchronizeRequest", "NegentropySynchronizeResult",
                    ),
                ),
            ),
        )
    }
}

/** What did not come across, and why. */
public class LegacyImportDrop(
    public val table: String,
    /** The column, for [Reason.NO_COLUMN] and [Reason.UNKNOWN_VALUE]; null otherwise. */
    public val column: String?,
    /** Rows dropped, or for [Reason.NO_COLUMN] the rows whose value in [column] was lost. */
    public val rows: Long,
    public val reason: Reason,
) {
    public enum class Reason {
        /** The library has no such table. */
        NO_TABLE,

        /** The library has the table, but no stage of the plan copies it. */
        NOT_IN_PLAN,

        /**
         * The library's table has no such column. With no [column], it shares none with the
         * source's table, and every row was dropped.
         */
        NO_COLUMN,

        /** A row the library's constraints refused, a duplicate key or a missing required value. */
        CONFLICT,

        /** A row whose parent row never arrived. */
        ORPHANED,

        /** A secret already sealed under another database's key, which cannot be opened here. */
        SEALED_ELSEWHERE,

        /** A value in [column] the library has no name for, which it could not read back. */
        UNKNOWN_VALUE,
    }

    override fun toString(): String = "$table${column?.let { ".$it" } ?: ""}: $rows ($reason)"
}

public class LegacyImportReport(
    /** Rows now in the library, by table, for the tables the import copied. */
    public val imported: Map<String, Long>,
    public val dropped: List<LegacyImportDrop>,
    /** Signing sessions that had not finished and were closed as failed, their nonces retired. */
    public val closedSigningSessions: Int,
) {
    public val importedRows: Long get() = imported.values.sum()

    /** Rows dropped whole. A lost column's values are in [dropped] but not counted here. */
    public val droppedRows: Long
        get() = dropped.filter { it.reason != LegacyImportDrop.Reason.NO_COLUMN || it.column == null }.sumOf { it.rows }

    override fun toString(): String =
        "imported $importedRows rows in ${imported.size} tables, dropped $droppedRows, " +
            "closed $closedSigningSessions signing sessions; ${dropped.joinToString()}"
}

/** The library database already holds data an import could collide with. */
public class LegacyImportRefusedException(message: String) : IllegalStateException(message)

internal class LegacyImport(
    private val database: GizaDatabase,
    private val plan: LegacyImportPlan,
    /** The process importing, recorded so [LegacyImportLedger] knows a later launch from this one. */
    private val launch: String = ThisLaunch.id,
) {
    private val logger = Logger.withTag("LegacyImport")

    /** Runs after each stage's tables are copied, inside the transaction. Tests only. */
    internal var afterStageForTest: ((String) -> Unit)? = null

    suspend fun run(source: SQLiteConnection): LegacyImportReport {
        val cipher = database.secretCipherHolder.ensureReady(database)
        val report = database.withMonotonicStateAdvance {
            database.useWriterConnection { target -> copyAll(target, source, cipher) }
        }
        logger.i { "Legacy import: $report" }
        return report
    }

    private suspend fun copyAll(
        target: androidx.room3.Transactor,
        source: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): LegacyImportReport {
        target.firstOccupiedTable()?.let { occupied ->
            throw LegacyImportRefusedException("The library database already holds $occupied rows")
        }
        target.exec("PRAGMA defer_foreign_keys = ON")

        val sourceTables = source.tableNames()
        val targetTables = target.tableNames()
        val dropped = mutableListOf<LegacyImportDrop>()
        val copied = mutableListOf<String>()
        val planned = plan.stages.flatMap { it.tables }.toSet()

        for (stage in plan.stages) {
            for (table in stage.tables) {
                if (table in LIBRARY_ONLY || table !in sourceTables) continue
                if (table !in targetTables) {
                    dropped += LegacyImportDrop(table, null, source.count(table), LegacyImportDrop.Reason.NO_TABLE)
                    continue
                }
                if (copyTable(target, source, table, cipher, dropped)) copied += table
            }
            afterStageForTest?.invoke(stage.name)
        }
        carryLegacyLineage(target, source, sourceTables, copied, dropped)

        for (table in sourceTables) {
            if (table in planned || table in LIBRARY_ONLY) continue
            // A name no library table has; it is counted, under its own quoting, and never copied.
            val reason = if (table in targetTables) LegacyImportDrop.Reason.NOT_IN_PLAN else LegacyImportDrop.Reason.NO_TABLE
            dropped += LegacyImportDrop(table, null, source.count(table), reason)
        }

        val beforeSweep = copied.associateWith { target.count(it) }
        sweepOrphans(target)
        for (table in copied) {
            val lost = beforeSweep.getValue(table) - target.count(table)
            if (lost > 0) dropped += LegacyImportDrop(table, null, lost, LegacyImportDrop.Reason.ORPHANED)
        }

        val closed = if ("FrostSigningSession" in copied) authenticateSigningSessions(target, cipher) else 0

        val report = LegacyImportReport(
            imported = copied.associateWith { target.count(it) },
            dropped = dropped,
            closedSigningSessions = closed,
        )
        writeRecord(target, report)
        return report
    }

    /**
     * A host on the schema before 76 keeps a key state's one parent in two `GroupKeyState` columns,
     * which the library moved onto `GroupKeyStateParent` (`MIGRATION_75_76`). Carried across as that
     * row, the way the migration carries it, rather than counted as two columns with no counterpart:
     * the lineage is what a rotation re-signs, and losing it here would drop the parent from the
     * next key state. A source that already has `GroupKeyStateParent` -- Mantra's -- is copied by
     * the plan and needs none of this. A row with one half and not the other is left behind, as the
     * migration leaves it, and counted.
     */
    private suspend fun carryLegacyLineage(
        target: androidx.room3.Transactor,
        source: SQLiteConnection,
        sourceTables: Set<String>,
        copied: MutableList<String>,
        dropped: MutableList<LegacyImportDrop>,
    ) {
        if ("GroupKeyState" !in copied || "GroupKeyStateParent" in sourceTables) return
        val legacyColumns = setOf("parentChatRoomId", "birthCertificateJson")
        if (!source.columnNames("GroupKeyState").containsAll(legacyColumns)) return

        val before = target.count("GroupKeyStateParent")
        var attempted = 0L
        source.prepare(
            "SELECT `chatRoomId`, `parentChatRoomId`, `birthCertificateJson` FROM `GroupKeyState` " +
                "WHERE `parentChatRoomId` IS NOT NULL AND `birthCertificateJson` IS NOT NULL",
        ).use { read ->
            while (read.step()) {
                attempted++
                target.usePrepared(
                    "INSERT OR IGNORE INTO `GroupKeyStateParent` (`chatRoomId`, `parentChatRoomId`, `birthCertificateJson`) " +
                        "VALUES (?, ?, ?)",
                ) { insert ->
                    for (index in 0..2) insert.bindText(index + 1, read.getText(index))
                    insert.step()
                }
            }
        }

        dropped.removeAll { it.table == "GroupKeyState" && it.reason == LegacyImportDrop.Reason.NO_COLUMN && it.column in legacyColumns }
        // Half a pair cannot be a lineage row: report each under the column whose value is lost.
        for ((kept, missing) in listOf("parentChatRoomId" to "birthCertificateJson", "birthCertificateJson" to "parentChatRoomId")) {
            val halves = source.prepare(
                "SELECT COUNT(*) FROM `GroupKeyState` WHERE `$kept` IS NOT NULL AND `$missing` IS NULL",
            ).use { it.step(); it.getLong(0) }
            if (halves > 0) dropped += LegacyImportDrop("GroupKeyState", kept, halves, LegacyImportDrop.Reason.NO_COLUMN)
        }
        val conflicts = attempted - (target.count("GroupKeyStateParent") - before)
        if (conflicts > 0) dropped += LegacyImportDrop("GroupKeyStateParent", null, conflicts, LegacyImportDrop.Reason.CONFLICT)
        if (attempted > 0) copied += "GroupKeyStateParent"
    }

    private suspend fun writeRecord(target: androidx.room3.Transactor, report: LegacyImportReport) {
        target.usePrepared(
            "INSERT INTO `LegacyImportRecord` (`id`, `importedAt`, `importLaunch`, `importedRows`, `droppedRows`) " +
                "VALUES (?, ?, ?, ?, ?)",
        ) { insert ->
            insert.bindLong(1, LegacyImportRecord.SINGLETON_ID.toLong())
            insert.bindLong(2, Clock.System.now().epochSeconds)
            insert.bindText(3, launch)
            insert.bindLong(4, report.importedRows)
            insert.bindLong(5, report.droppedRows)
            insert.step()
        }
    }

    private suspend fun copyTable(
        target: androidx.room3.Transactor,
        source: SQLiteConnection,
        table: String,
        cipher: DatabaseSecretCipher,
        dropped: MutableList<LegacyImportDrop>,
    ): Boolean {
        val targetColumns = target.columnNames(table).toSet()
        val sourceColumns = source.columnNames(table)
        val columns = sourceColumns.filter { it in targetColumns }
        for (missing in sourceColumns.filter { it !in targetColumns }) {
            dropped += LegacyImportDrop(table, missing, source.countNonNull(table, missing), LegacyImportDrop.Reason.NO_COLUMN)
        }
        if (columns.isEmpty()) {
            // Not one column in common: every row is lost, and is counted as rows, not only values.
            dropped += LegacyImportDrop(table, null, source.count(table), LegacyImportDrop.Reason.NO_COLUMN)
            return false
        }

        val secrets = secretSpecOf(table)
        val keyColumns = secrets?.keyColumns.orEmpty()
        if (secrets != null && !columns.containsAll(keyColumns.map { it.name })) {
            // Without the whole primary key a secret cannot be sealed to its row.
            dropped += LegacyImportDrop(table, null, source.count(table), LegacyImportDrop.Reason.SEALED_ELSEWHERE)
            return false
        }

        // A source from before the sessions were a profile's (docs/two-profiles-in-one-group.md,
        // D3) has no owner on a session's children. Each takes its parent's, already copied: one
        // parent row per id in such a source, so there is one answer. None, or two, and the row
        // is dropped as an orphan rather than handed to somebody.
        val ownerFrom = OWNER_FROM_PARENT[table]?.takeIf { (_, foreignKey) ->
            OWNER !in sourceColumns && OWNER in targetColumns && foreignKey in columns
        }
        val insertColumns = if (ownerFrom != null) columns + OWNER else columns
        var unowned = 0L

        val enumColumns = ENUM_COLUMNS[table].orEmpty().filterKeys { it in columns }
        val unknownValues = mutableMapOf<String, Long>()
        val lowercased = LOWERCASE_COLUMNS[table].orEmpty().map { columns.indexOf(it) }.filter { it >= 0 }

        val before = target.count(table)
        var attempted = 0L
        var sealedElsewhere = 0L
        val columnList = columns.joinToString(", ") { "`$it`" }
        val insertList = insertColumns.joinToString(", ") { "`$it`" }
        val placeholders = insertColumns.joinToString(", ") { "?" }
        val insertSql = "INSERT OR IGNORE INTO `$table` ($insertList) VALUES ($placeholders)"

        source.prepare("SELECT $columnList FROM `$table`").use { read ->
            while (read.step()) {
                val values = Array(columns.size) { read.valueAt(it) }
                val unknown = enumColumns.entries.firstOrNull { (column, names) ->
                    values[columns.indexOf(column)]?.let { it.toString() !in names } ?: false
                }
                if (unknown != null) {
                    unknownValues[unknown.key] = (unknownValues[unknown.key] ?: 0L) + 1
                    continue
                }
                // The library's writers keep these keys lowercase, and seal under the lowered key.
                for (index in lowercased) values[index] = (values[index] as? String)?.lowercase() ?: values[index]
                if (secrets != null && !seal(table, columns, values, secrets, cipher)) {
                    sealedElsewhere++
                    continue
                }
                val row: Array<Any?> = if (ownerFrom != null) {
                    val owner = target.soleOwner(ownerFrom.first, values[columns.indexOf(ownerFrom.second)])
                    if (owner == null) {
                        unowned++
                        continue
                    }
                    values + owner
                } else {
                    values
                }
                attempted++
                target.usePrepared(insertSql) { insert ->
                    row.forEachIndexed { index, value -> insert.bind(index + 1, value) }
                    insert.step()
                }
            }
        }

        if (unowned > 0) dropped += LegacyImportDrop(table, null, unowned, LegacyImportDrop.Reason.ORPHANED)
        val conflicts = attempted - (target.count(table) - before)
        if (conflicts > 0) dropped += LegacyImportDrop(table, null, conflicts, LegacyImportDrop.Reason.CONFLICT)
        if (sealedElsewhere > 0) {
            dropped += LegacyImportDrop(table, null, sealedElsewhere, LegacyImportDrop.Reason.SEALED_ELSEWHERE)
        }
        for ((column, rows) in unknownValues) {
            dropped += LegacyImportDrop(table, column, rows, LegacyImportDrop.Reason.UNKNOWN_VALUE)
        }
        return true
    }

    /**
     * Seals [values]' secret columns in place. False when one is already sealed, under a key this
     * library does not hold.
     */
    private fun seal(
        table: String,
        columns: List<String>,
        values: Array<Any?>,
        spec: SecretSpec,
        cipher: DatabaseSecretCipher,
    ): Boolean {
        val rowKey = spec.keyColumns.joinToString(":") { key ->
            when (val value = values[columns.indexOf(key.name)]) {
                is Long -> value.toString()
                is Double -> value.toLong().toString()
                is ByteArray -> value.decodeToString()
                else -> value.toString()
            }
        }
        for (column in spec.columns) {
            val index = columns.indexOf(column)
            if (index < 0) continue
            // A FROST nonce is never carried over. See the class comment.
            if (table == "FrostSigningItem" && column == "nonceRandom") {
                values[index] = cipher.encryptText(FrostSigningStateAuth.WIPED_NONCE_SENTINEL, table, column, rowKey)
                continue
            }
            when (val value = values[index]) {
                null -> Unit
                is ByteArray -> {
                    if (spec.isBlob) {
                        if (DatabaseSecretCipher.hasEncryptedBlobMagic(value)) return false
                        values[index] = cipher.encryptBytes(value, table, column, rowKey)
                    } else {
                        val text = value.decodeToString()
                        if (DatabaseSecretCipher.hasEncryptedTextPrefix(text)) return false
                        values[index] = cipher.encryptText(text, table, column, rowKey)
                    }
                }
                else -> {
                    val text = value.toString()
                    if (spec.isBlob) {
                        val bytes = text.encodeToByteArray()
                        if (DatabaseSecretCipher.hasEncryptedBlobMagic(bytes)) return false
                        values[index] = cipher.encryptBytes(bytes, table, column, rowKey)
                    } else {
                        if (DatabaseSecretCipher.hasEncryptedTextPrefix(text)) return false
                        values[index] = cipher.encryptText(text, table, column, rowKey)
                    }
                }
            }
        }
        return true
    }

    /** Deletes rows whose parent never arrived, until none are left: a deleted row may orphan its own children. */
    private suspend fun sweepOrphans(target: androidx.room3.Transactor) {
        repeat(MAX_SWEEPS) {
            val violations = buildSet {
                target.usePrepared("PRAGMA foreign_key_check") { check ->
                    while (check.step()) {
                        if (!check.isNull(1)) add(check.getText(0) to check.getLong(1))
                    }
                }
            }
            if (violations.isEmpty()) return
            for ((table, rowId) in violations) {
                requireSafeName(table)
                target.usePrepared("DELETE FROM `$table` WHERE rowid = ?") { delete ->
                    delete.bindLong(1, rowId)
                    delete.step()
                }
            }
        }
        throw IllegalStateException("Orphaned rows remained after $MAX_SWEEPS sweeps")
    }

    /**
     * Closes every imported session that had not finished, and authenticates each one into the
     * ledger, the way the library's own legacy backfill does. Every nonce was retired on insert.
     */
    private suspend fun authenticateSigningSessions(
        target: androidx.room3.Transactor,
        cipher: DatabaseSecretCipher,
    ): Int {
        class Row(val view: FrostSigningStateAuth.SessionAuthView, val closes: Boolean)

        val rows = mutableListOf<Row>()
        target.usePrepared(
            "SELECT `id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `dkgSessionId`, " +
                "`threshold`, `participantCount`, `signerId`, `derivationPath`, `generation`, " +
                "`subject`, `stage`, `signerIds`, `signApprovedAt`, `signDeclinedAt`, `ownPartialSignedAt` " +
                "FROM `FrostSigningSession` ORDER BY `id`",
        ) { stmt ->
            while (stmt.step()) {
                val stage = stmt.getText(11)
                val finished = stage == FrostSigningStage.COMPLETE.name || stage == FrostSigningStage.FAILED.name
                rows += Row(
                    view = FrostSigningStateAuth.SessionAuthView(
                        id = stmt.getText(0),
                        chatRoomId = stmt.getText(1),
                        coordinatorPublicKey = stmt.getText(2),
                        userPublicKey = stmt.getText(3),
                        dkgSessionId = stmt.getText(4),
                        threshold = stmt.getLong(5).toInt(),
                        participantCount = stmt.getLong(6).toInt(),
                        signerId = stmt.getLong(7).toInt(),
                        derivationPath = stmt.textOrNull(8),
                        generation = stmt.longOrNull(9)?.toInt(),
                        subjectName = stmt.getText(10),
                        stageName = if (finished) stage else FrostSigningStage.FAILED.name,
                        signerIds = stmt.textOrNull(12),
                        signApprovedAtEpochSec = stmt.longOrNull(13),
                        signDeclinedAtEpochSec = stmt.longOrNull(14),
                        ownPartialSignedAtEpochSec = stmt.longOrNull(15),
                    ),
                    closes = !finished,
                )
            }
        }

        for (row in rows) {
            val items = buildList {
                target.usePrepared(
                    "SELECT `itemIndex`, `eventId`, `unsignedEventJson`, `aggregatedNonce`, `signature` " +
                        "FROM `FrostSigningItem` WHERE `sessionId` = ? AND `userPublicKey` = ? ORDER BY `itemIndex`",
                ) { stmt ->
                    stmt.bindText(1, row.view.id)
                    stmt.bindText(2, row.view.userPublicKey)
                    while (stmt.step()) {
                        add(
                            FrostSigningStateAuth.ItemAuthView(
                                itemIndex = stmt.getLong(0).toInt(),
                                eventId = stmt.getText(1),
                                unsignedEventJson = stmt.getText(2),
                                aggregatedNonce = stmt.textOrNull(3),
                                signature = stmt.textOrNull(4),
                                nonceConsumed = true,
                            ),
                        )
                    }
                }
            }
            val mac = FrostSigningStateAuth.computeMac(cipher, row.view, items)
            if (row.closes) {
                target.usePrepared(
                    "UPDATE `FrostSigningSession` SET `stage` = ?, `failureReason` = ?, `stateAuthMac` = ? " +
                        "WHERE `id` = ? AND `userPublicKey` = ?",
                ) { update ->
                    update.bindText(1, FrostSigningStage.FAILED.name)
                    update.bindText(2, CLOSED_ON_IMPORT)
                    update.bindText(3, mac)
                    update.bindText(4, row.view.id)
                    update.bindText(5, row.view.userPublicKey)
                    update.step()
                }
            } else {
                target.usePrepared(
                    "UPDATE `FrostSigningSession` SET `stateAuthMac` = ? WHERE `id` = ? AND `userPublicKey` = ?",
                ) { update ->
                    update.bindText(1, mac)
                    update.bindText(2, row.view.id)
                    update.bindText(3, row.view.userPublicKey)
                    update.step()
                }
            }
            target.usePrepared(
                "INSERT OR REPLACE INTO `FrostSigningSessionLedger` (`sessionId`, `userPublicKey`, `stateAuthMac`) VALUES (?, ?, ?)",
            ) { ledger ->
                ledger.bindText(1, row.view.id)
                ledger.bindText(2, row.view.userPublicKey)
                ledger.bindText(3, mac)
                ledger.step()
            }
        }
        return rows.count { it.closes }
    }

    private class SecretSpec(
        val keyColumns: List<DatabaseSecretMigration.PkColumn>,
        val columns: List<String>,
        val isBlob: Boolean,
    )

    private fun secretSpecOf(table: String): SecretSpec? {
        (DatabaseSecretMigration.TEXT_TABLE_SPECS + DatabaseSecretMigration.GROUP_DM_TEXT_TABLE_SPECS)
            .firstOrNull { it.table == table }
            ?.let { return SecretSpec(it.pkColumns, it.secretColumns, isBlob = false) }
        DatabaseSecretMigration.BLOB_TABLE_SPECS
            .firstOrNull { it.table == table }
            ?.let { return SecretSpec(it.pkColumns, it.secretColumns, isBlob = true) }
        return null
    }

    internal companion object {
        /** The library's own bookkeeping, never taken from a source even if one has it. */
        val LIBRARY_ONLY = setOf("DatabaseStateEpoch", "FrostSigningSessionLedger", "LegacyImportRecord")

        /** Rows the library writes on its own, on open, before anything is in use. */
        val BOOKKEEPING = setOf("DatabaseStateEpoch", "FrostSigningSessionLedger")

        /**
         * Columns Room reads by enum name, which throw on a name the library lacks. A row with one
         * is dropped rather than left to fail the first read. FrostSigningSession.stage is not
         * here: an unfinished stage, known or not, is closed as failed.
         */
        val ENUM_COLUMNS: Map<String, Map<String, Set<String>>> = mapOf(
            "DkgSession" to mapOf(
                "stage" to DkgRitualStage.entries.names(),
                "approvalRequestedThrough" to DkgApprovalStep.entries.names(),
                "origin" to KeyOrigin.entries.names(),
            ),
            "KeyShareGeneration" to mapOf("state" to ShareGenerationState.entries.names()),
            "KeyShareMember" to mapOf("standing" to ShareStanding.entries.names()),
            "FrostSigningSession" to mapOf("subject" to FrostSigningSubject.entries.names()),
        )

        private const val OWNER = "userPublicKey"

        /**
         * A session's children, by the parent each takes its owner from and the column naming
         * it, for a source from before the owner was part of their key.
         */
        val OWNER_FROM_PARENT: Map<String, Pair<String, String>> = mapOf(
            "DkgParticipantMessage" to ("DkgSession" to "sessionId"),
            "KeyShareGeneration" to ("DkgSession" to "dkgSessionId"),
            "KeyShareMember" to ("DkgSession" to "dkgSessionId"),
            "FrostSigningItem" to ("FrostSigningSession" to "sessionId"),
            "FrostSignerMessage" to ("FrostSigningSession" to "sessionId"),
        )

        /** Keys the library's device-group codec lowercases before it writes or seals a row. */
        val LOWERCASE_COLUMNS: Map<String, List<String>> = mapOf(
            "MarmotDeviceGroupBlob" to listOf("ownerPublicKey"),
            "MarmotDeviceGroupState" to listOf("ownerPublicKey", "nostrGroupId"),
            "MarmotDeviceGroupRetainedEpoch" to listOf("ownerPublicKey", "nostrGroupId"),
        )

        private fun List<Enum<*>>.names(): Set<String> = mapTo(mutableSetOf()) { it.name }

        const val CLOSED_ON_IMPORT =
            "Unfinished when this device moved to a new database. Its nonces were retired; propose it again."

        private const val MAX_SWEEPS = 64
    }
}

private val SAFE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** Table and column names reach SQL as identifiers, so a crafted file cannot smuggle any in. */
private fun requireSafeName(name: String): String {
    require(SAFE_NAME.matches(name)) { "Refusing table or column name ${name.take(40)}" }
    return name
}

private val SKIPPED_TABLES = setOf("room_master_table", "android_metadata")

/**
 * A source's own name, quoted. A source table or column the library has no counterpart for may be
 * named anything SQLite allows; it is only ever counted, so it is quoted rather than refused, and
 * one odd name does not fail the whole import. What is copied is named by the library's tables.
 */
private fun quoted(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

private fun SQLiteConnection.tableNames(): Set<String> = prepare(
    "SELECT `name` FROM `sqlite_master` WHERE `type` = 'table' AND `name` NOT LIKE 'sqlite_%'",
).use { stmt ->
    buildSet {
        while (stmt.step()) {
            val name = stmt.getText(0)
            if (name !in SKIPPED_TABLES) add(name)
        }
    }
}

private fun SQLiteConnection.columnNames(table: String): List<String> =
    prepare("PRAGMA table_info(${quoted(table)})").use { stmt ->
        buildList { while (stmt.step()) add(stmt.getText(1)) }
    }

private fun SQLiteConnection.count(table: String): Long =
    prepare("SELECT COUNT(*) FROM ${quoted(table)}").use { it.step(); it.getLong(0) }

private fun SQLiteConnection.countNonNull(table: String, column: String): Long =
    prepare("SELECT COUNT(*) FROM ${quoted(table)} WHERE ${quoted(column)} IS NOT NULL")
        .use { it.step(); it.getLong(0) }

private suspend fun androidx.room3.Transactor.exec(sql: String) {
    usePrepared(sql) { it.step() }
}

private suspend fun androidx.room3.Transactor.tableNames(): Set<String> = usePrepared(
    "SELECT `name` FROM `sqlite_master` WHERE `type` = 'table' AND `name` NOT LIKE 'sqlite_%'",
) { stmt ->
    buildSet {
        while (stmt.step()) {
            val name = stmt.getText(0)
            if (name !in SKIPPED_TABLES) add(name)
        }
    }
}

private suspend fun androidx.room3.Transactor.columnNames(table: String): List<String> =
    usePrepared("PRAGMA table_info(`${requireSafeName(table)}`)") { stmt ->
        buildList { while (stmt.step()) add(stmt.getText(1)) }
    }

/** The owner of the one row of [parent] with this id, or null if there is none, or more than one. */
private suspend fun androidx.room3.Transactor.soleOwner(parent: String, id: Any?): String? {
    if (id == null) return null
    return usePrepared("SELECT `userPublicKey` FROM `${requireSafeName(parent)}` WHERE `id` = ? LIMIT 2") { stmt ->
        stmt.bind(1, id)
        val owners = buildList { while (stmt.step()) add(stmt.getText(0)) }
        owners.singleOrNull()
    }
}

private suspend fun androidx.room3.Transactor.count(table: String): Long =
    usePrepared("SELECT COUNT(*) FROM `${requireSafeName(table)}`") { it.step(); it.getLong(0) }

/** The first table holding a row, the library's bookkeeping aside: an import already, or anything at all. */
internal suspend fun androidx.room3.Transactor.firstOccupiedTable(): String? =
    listOf("LegacyImportRecord").plus(tableNames().sorted())
        .distinct()
        .filter { it !in LegacyImport.BOOKKEEPING }
        // A name no library table has is not the library's: refused, not read.
        .firstOrNull { !SAFE_NAME.matches(it) || hasRows(it) }

internal suspend fun androidx.room3.Transactor.hasRows(table: String): Boolean =
    usePrepared("SELECT EXISTS(SELECT 1 FROM `${requireSafeName(table)}`)") { it.step(); it.getLong(0) != 0L }

private fun SQLiteStatement.valueAt(index: Int): Any? = when (getColumnType(index)) {
    SQLITE_DATA_NULL -> null
    SQLITE_DATA_INTEGER -> getLong(index)
    SQLITE_DATA_FLOAT -> getDouble(index)
    SQLITE_DATA_BLOB -> getBlob(index)
    else -> getText(index)
}

private fun SQLiteStatement.bind(index: Int, value: Any?) {
    when (value) {
        null -> bindNull(index)
        is Long -> bindLong(index, value)
        is Double -> bindDouble(index, value)
        is ByteArray -> bindBlob(index, value)
        else -> bindText(index, value.toString())
    }
}

private fun SQLiteStatement.textOrNull(index: Int): String? = if (isNull(index)) null else getText(index)

private fun SQLiteStatement.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)
