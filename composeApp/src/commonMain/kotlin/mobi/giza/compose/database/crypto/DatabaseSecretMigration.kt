package mobi.giza.compose.database.crypto

import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.DatabaseSecretMigrationState
import mobi.giza.compose.security.isMigrationCompleteAnchored
import mobi.giza.compose.security.recordMigrationCompleteAnchor
import mobi.giza.compose.security.withDatabaseKeyDirectoryLock

/**
 * Coordinates DEK loading, fail-closed missing-key detection, completion anchoring
 * (hardware/OS-backed on Android KeyStore & iOS Keychain; file-backed `aux-db-migration.anchor`
 * under `JvmKeyStore`'s trust boundary on Desktop), and one-time crash-resumable migration of
 * legacy plaintext MLS/FROST columns into authenticated XChaCha20-Poly1305 ciphertexts inside
 * `RoomDatabase.Callback.onOpen`.
 */
class DatabaseSecretCipherHolder(
    internal val keySource: DatabaseSecretKeySource,
) {
    private val logger = Logger.withTag("DatabaseSecretCipherHolder")
    private val initMutex = Mutex()

    @Volatile
    private var cipher: DatabaseSecretCipher? = null

    @Volatile
    private var migrationState: DatabaseSecretMigrationState? = null

    @Volatile
    private var anchorId: String? = null

    @Volatile
    private var initialized: Boolean = false

    init {
        when (keySource) {
            is DatabaseSecretKeySource.EphemeralForInMemory,
            is DatabaseSecretKeySource.EphemeralForTest,
            -> {
                val dek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
                try {
                    cipher = DatabaseSecretCipher(dek)
                    migrationState = DatabaseSecretMigrationState.PENDING
                } finally {
                    dek.fill(0)
                }
            }

            is DatabaseSecretKeySource.PlatformKeyStore -> {
                // Fail fast if aux-db-dek.enc already exists and cannot be authenticated/decrypted
                // (locked KeyStore, wrong desktop passphrase, tampered or symlinked key file).
                val loaded = DatabaseSecretKeyStore.loadExisting(keySource.directory, keySource.keyName)
                if (loaded != null) {
                    try {
                        cipher = DatabaseSecretCipher(loaded.dek)
                        migrationState = loaded.migrationState
                        anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
                    } finally {
                        loaded.dek.fill(0)
                    }
                }
            }
        }
    }

    /**
     * Ensures [onDatabaseOpen] has completed before a DAO write encrypts its first row on a
     * lazily opened database. Fast-paths to a single volatile read once initialized.
     */
    suspend fun ensureReady(database: GizaDatabase): DatabaseSecretCipher {
        if (initialized) {
            return requireCipher()
        }
        // Opening a reader connection triggers Room's onOpen(SQLiteConnection) callback synchronously
        // before returning, which creates/loads the DEK and finishes any pending legacy migration.
        database.useReaderConnection { }
        return requireCipher()
    }

    fun requireCipher(): DatabaseSecretCipher =
        cipher ?: throw DatabaseSecretKeyException("Database secret cipher is not initialized")

    fun destroy() {
        initialized = false
        anchorId = null
        cipher?.destroy()
        cipher = null
    }

    /**
     * Invoked from `RoomDatabase.Callback.onOpen(connection)` strictly before any DAO query runs.
     */
    suspend fun onDatabaseOpen(connection: SQLiteConnection) {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            when (keySource) {
                is DatabaseSecretKeySource.EphemeralForInMemory,
                is DatabaseSecretKeySource.EphemeralForTest,
                -> {
                    val activeCipher = requireCipher()
                    val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, activeCipher)
                    if (migrated > 0) {
                        logger.i("Encrypted $migrated legacy plaintext row(s) in ephemeral database")
                    }
                    migrationState = DatabaseSecretMigrationState.COMPLETE
                    initialized = true
                }

                is DatabaseSecretKeySource.PlatformKeyStore -> {
                    initializePersistentKeyAndMigrate(connection, keySource)
                }
            }
        }
    }

    private fun initializePersistentKeyAndMigrate(
        connection: SQLiteConnection,
        source: DatabaseSecretKeySource.PlatformKeyStore,
    ) {
        try {
            withDatabaseKeyDirectoryLock(source.directory) {
                // Re-read aux-db-dek.enc AFTER acquiring the cross-process OS directory lock so a
                // holder pre-constructed while aux-db-dek.enc was absent (or PENDING) adopts the
                // winning DEK/state created by a peer process instead of generating a conflicting key.
                if (cipher == null || migrationState != DatabaseSecretMigrationState.COMPLETE) {
                    val reloaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                    if (reloaded != null) {
                        try {
                            val reloadedAnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(reloaded.dek)
                            if (cipher == null) {
                                cipher = DatabaseSecretCipher(reloaded.dek)
                                anchorId = reloadedAnchorId
                                migrationState = reloaded.migrationState
                            } else {
                                if (reloadedAnchorId != anchorId) {
                                    throw DatabaseSecretKeyException(
                                        "Database key file changed unexpectedly while waiting for initialization lock",
                                    )
                                }
                                migrationState = reloaded.migrationState
                            }
                        } finally {
                            reloaded.dek.fill(0)
                        }
                    } else if (cipher != null) {
                        throw DatabaseSecretKeyException(
                            "Database key file vanished while waiting for initialization lock",
                        )
                    }
                }

                initializePersistentKeyAndMigrateLocked(connection, source)
            }
        } catch (err: DatabaseSecretKeyException) {
            throw err
        } catch (err: Exception) {
            if (err::class.simpleName == "SecurityException") {
                throw DatabaseSecretKeyException("Database key directory validation failed", err)
            }
            throw err
        }
    }

    private fun initializePersistentKeyAndMigrateLocked(
        connection: SQLiteConnection,
        source: DatabaseSecretKeySource.PlatformKeyStore,
    ) {
        val existingCipher = cipher
        if (existingCipher != null) {
            val currentAnchorId = requireNotNull(anchorId) { "Loaded DEK missing migration anchor id" }
            if (migrationState == DatabaseSecretMigrationState.COMPLETE) {
                // Ensure both the DB-side completion marker and the platform completion anchor
                // are in place independently (e.g., if a prior open crashed between writing
                // COMPLETE, stamping application_id, and recording the anchor, or if a Desktop
                // anchor was removed while COMPLETE remained intact).
                if (DatabaseSecretMigration.readApplicationId(connection) != DatabaseSecretMigration.COMPLETE_APPLICATION_ID) {
                    DatabaseSecretMigration.stampCompleteApplicationId(connection)
                }
                if (!isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)) {
                    recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                }
                initialized = true
                return
            }

            // Resume an interrupted legacy upgrade whose DEK was persisted with PENDING state.
            // Because legacy migration executes in a single atomic SQLite transaction, a legitimate
            // interrupted migration can NEVER contain a mix of encrypted and plaintext rows, and
            // can NEVER contain plaintext rows after COMPLETE was already anchored in SQLite or the
            // platform KeyStore / Keychain. Reject any such state as a PENDING replay / injection.
            val hasPlaintext = DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection)
            val hasEncrypted = DatabaseSecretMigration.hasAnyEncryptedSecretRow(connection)
            val appIdComplete =
                DatabaseSecretMigration.readApplicationId(connection) == DatabaseSecretMigration.COMPLETE_APPLICATION_ID
            val platformAnchored = isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)

            if (hasPlaintext && (hasEncrypted || appIdComplete || platformAnchored)) {
                throw DatabaseSecretKeyException(
                    "Refusing to migrate plaintext rows under PENDING key state: database or platform " +
                        "anchor already indicates prior encryption completion",
                )
            }

            DatabaseSecretMigration.validateNoMalformedEncryptedRows(connection)
            val migrated = if (hasPlaintext) {
                DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, existingCipher)
            } else {
                0
            }
            // Always run verified scrub before sealing COMPLETE even if migrated == 0 (covers a
            // prior crash after COMMIT and before VACUUM / WAL truncation / COMPLETE sealing).
            scrubAfterMigration(connection)
            if (migrated > 0) {
                logger.i("Completed resumed at-rest encryption migration for $migrated row(s)")
            }

            DatabaseSecretMigration.stampCompleteApplicationId(connection)
            recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)

            // Reload DEK bytes from the authenticated PENDING file to re-seal as COMPLETE.
            val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                ?: throw DatabaseSecretKeyException("Database key file vanished during migration")
            try {
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = loaded.dek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE,
                    keyName = source.keyName,
                )
            } finally {
                loaded.dek.fill(0)
            }
            migrationState = DatabaseSecretMigrationState.COMPLETE
            initialized = true
            return
        }

        // aux-db-dek.enc does NOT exist yet. Refuse to generate a fresh DEK if the database
        // already contains any encrypted-like secret row (including truncated/corrupt/future-version
        // envelopes) or is already stamped with the post-migration application_id.
        if (
            DatabaseSecretMigration.hasAnyEncryptedSecretRow(connection) ||
            DatabaseSecretMigration.readApplicationId(connection) == DatabaseSecretMigration.COMPLETE_APPLICATION_ID
        ) {
            throw DatabaseSecretKeyException(
                "Database contains encrypted secrets or is marked encryption-complete, but " +
                    "${DatabaseSecretKeyStore.FILE_NAME} is missing; refusing to generate a replacement key",
            )
        }

        val hasLegacyPlaintext = DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection)
        val freshDek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
        try {
            val freshAnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(freshDek)
            val freshCipher = DatabaseSecretCipher(freshDek)
            if (hasLegacyPlaintext) {
                // Persist PENDING durably before touching any DB row so a mid-migration crash
                // resumes cleanly with the exact same DEK.
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.PENDING,
                    keyName = source.keyName,
                )
                cipher = freshCipher
                anchorId = freshAnchorId
                migrationState = DatabaseSecretMigrationState.PENDING

                val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, freshCipher)
                scrubAfterMigration(connection)
                if (migrated > 0) {
                    logger.i("Migrated $migrated legacy plaintext secret row(s) to at-rest encryption")
                }

                DatabaseSecretMigration.stampCompleteApplicationId(connection)
                recordMigrationCompleteAnchor(freshAnchorId, source.directory, source.keyName)

                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE,
                    keyName = source.keyName,
                )
                migrationState = DatabaseSecretMigrationState.COMPLETE
                initialized = true
            } else {
                // Either a fresh install OR an existing legacy DB whose last secret row was
                // previously deleted (potentially leaving plaintext bytes in SQLite free pages or
                // WAL). Scrub & verify WAL truncation BEFORE sealing COMPLETE so residual legacy
                // bytes can never survive upgrade.
                scrubAfterMigration(connection)
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE,
                    keyName = source.keyName,
                )
                DatabaseSecretMigration.stampCompleteApplicationId(connection)
                recordMigrationCompleteAnchor(freshAnchorId, source.directory, source.keyName)
                cipher = freshCipher
                anchorId = freshAnchorId
                migrationState = DatabaseSecretMigrationState.COMPLETE
                initialized = true
            }
        } catch (err: Throwable) {
            if (!initialized) {
                cipher?.destroy()
                cipher = null
                anchorId = null
            }
            throw err
        } finally {
            freshDek.fill(0)
        }
    }

    private fun scrubAfterMigration(connection: SQLiteConnection) {
        DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
        connection.execSQL("VACUUM")
        DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
    }
}

/**
 * Row-level legacy plaintext detection, malformed-envelope validation, and atomic upgrade
 * migration for all 16 MLS/FROST secret-bearing tables (26 columns) in `GizaDatabase`.
 */
object DatabaseSecretMigration {
    /** SQLite `PRAGMA application_id` marker (`"GZE1"`) stamped once at-rest encryption completes. */
    const val COMPLETE_APPLICATION_ID: Long = 0x475A4531L

    private const val BLOB_MAGIC_LEN: Int = 8
    private const val BLOB_MAGIC_HEX: String = DatabaseSecretCipher.BLOB_MAGIC_HEX
    private const val TEXT_MAGIC_LEN: Int = 11
    private const val TEXT_MAGIC_HEX: String = DatabaseSecretCipher.TEXT_MAGIC_PREFIX_HEX

    private fun textEncryptedLikeExpr(col: String): String =
        "(length(CAST(`$col` AS BLOB)) >= $TEXT_MAGIC_LEN AND upper(hex(substr(CAST(`$col` AS BLOB), 1, $TEXT_MAGIC_LEN))) = '$TEXT_MAGIC_HEX')"

    private fun textPlaintextExpr(col: String): String =
        "(`$col` IS NOT NULL AND NOT ${textEncryptedLikeExpr(col)})"

    private fun blobEncryptedLikeExpr(col: String): String =
        "(length(CAST(`$col` AS BLOB)) >= $BLOB_MAGIC_LEN AND upper(hex(substr(CAST(`$col` AS BLOB), 1, $BLOB_MAGIC_LEN))) = '$BLOB_MAGIC_HEX')"

    private fun blobPlaintextExpr(col: String): String =
        "(`$col` IS NOT NULL AND NOT ${blobEncryptedLikeExpr(col)})"

    internal data class PkColumn(
        val name: String,
        val isInteger: Boolean = false,
    )

    internal data class TextTableSpec(
        val table: String,
        val pkColumns: List<PkColumn>,
        val secretColumns: List<String>,
    )

    internal data class BlobTableSpec(
        val table: String,
        val pkColumns: List<PkColumn>,
        val secretColumns: List<String>,
    )

    internal val TEXT_TABLE_SPECS: List<TextTableSpec> = listOf(
        TextTableSpec(
            table = "MarmotKeyPackageBundle",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf(
                "ncryptsecInitPrivateKey",
                "ncryptsecEncryptionPrivateKey",
                "ncryptsecSignaturePrivateKey",
            ),
        ),
        TextTableSpec(
            table = "ChatRoom",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("mlsGroupState"),
        ),
        TextTableSpec(
            table = "DkgSession",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("round1Random", "round2AuxRandom", "secretShare"),
        ),
        TextTableSpec(
            table = "KeyShareGeneration",
            pkColumns = listOf(PkColumn("dkgSessionId"), PkColumn("generation", isInteger = true)),
            secretColumns = listOf("secretShare"),
        ),
        TextTableSpec(
            table = "ShareRefreshSession",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("round1Random", "auxRandom"),
        ),
        TextTableSpec(
            table = "ShareRepairSession",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("sessionRandom"),
        ),
        TextTableSpec(
            table = "InboxKeyCeremony",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("round1Random", "round2AuxRandom"),
        ),
        TextTableSpec(
            table = "InboxKey",
            pkColumns = listOf(PkColumn("chatRoomId"), PkColumn("userPublicKey"), PkColumn("generation", isInteger = true)),
            secretColumns = listOf("secretKey"),
        ),
        TextTableSpec(
            table = "FrostSigningItem",
            pkColumns = listOf(PkColumn("sessionId"), PkColumn("itemIndex", isInteger = true)),
            secretColumns = listOf("nonceRandom"),
        ),
        TextTableSpec(
            table = "GroupConversationKey",
            pkColumns = listOf(PkColumn("chatRoomId"), PkColumn("peer")),
            secretColumns = listOf("conversationKey"),
        ),
        TextTableSpec(
            table = "ConfederationCeremony",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("dealerSeeds", "recoveryNonces"),
        ),
        TextTableSpec(
            table = "GovernanceProposal",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("priorStateHex", "pendingStateHex"),
        ),
    )

    internal val BLOB_TABLE_SPECS: List<BlobTableSpec> = listOf(
        BlobTableSpec(
            table = "MarmotRetainedEpochSecret",
            pkColumns = listOf(PkColumn("chatRoomId"), PkColumn("epoch", isInteger = true)),
            secretColumns = listOf("senderDataSecret", "encryptionSecret", "exporterSecret"),
        ),
        BlobTableSpec(
            table = "MarmotSenderRatchet",
            pkColumns = listOf(PkColumn("chatRoomId")),
            secretColumns = listOf("record"),
        ),
        BlobTableSpec(
            table = "MarmotPublishObligation",
            pkColumns = listOf(PkColumn("obligationId")),
            secretColumns = listOf("bytes"),
        ),
        BlobTableSpec(
            table = "MarmotCommitResult",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("preCommitExporterSecret"),
        ),
    )

    internal fun readApplicationId(connection: SQLiteConnection): Long =
        connection.prepare("PRAGMA application_id").use { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }

    internal fun stampCompleteApplicationId(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA application_id = $COMPLETE_APPLICATION_ID")
    }

    /**
     * Runs `PRAGMA wal_checkpoint(TRUNCATE)` and fails closed if SQLite reports `busy != 0` or
     * leaves un-truncated frames in the WAL (in non-WAL mode SQLite returns `(0, -1, -1)`).
     */
    internal fun checkpointTruncateOrThrow(connection: SQLiteConnection) {
        connection.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { stmt ->
            if (!stmt.step()) {
                throw DatabaseSecretKeyException("PRAGMA wal_checkpoint(TRUNCATE) returned no status row")
            }
            val busy = stmt.getLong(0)
            val logFrames = stmt.getLong(1)
            val checkpointedFrames = stmt.getLong(2)
            if (busy != 0L || logFrames > 0L || checkpointedFrames > 0L) {
                throw DatabaseSecretKeyException(
                    "Unable to guarantee WAL plaintext scrub: wal_checkpoint(TRUNCATE) did not " +
                        "truncate cleanly (busy=$busy, log=$logFrames, checkpointed=$checkpointedFrames)",
                )
            }
        }
    }

    /**
     * Returns `true` if ANY secret column holds an encrypted-like envelope prefix (`giza-aead-v*`
     * for TEXT or 8-byte `GIZAENC1` magic for BLOB), using storage-class-agnostic hex predicates
     * over `CAST(col AS BLOB)` so `CAST(encrypted_text AS BLOB)` / `CAST(encrypted_blob AS TEXT)`
     * or truncated/future-version envelopes can never be mistaken for plaintext.
     */
    fun hasAnyEncryptedSecretRow(connection: SQLiteConnection): Boolean {
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> textEncryptedLikeExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> blobEncryptedLikeExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        return false
    }

    fun hasAnyPlaintextSecretRow(connection: SQLiteConnection): Boolean {
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> textPlaintextExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> blobPlaintextExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        return false
    }

    /**
     * Fails closed if any row carries the `giza-aead-v` or `GIZAENC1` envelope magic (regardless of
     * SQLite storage class) with a mismatched storage class (`CAST(... AS BLOB/TEXT)`), truncation,
     * corruption, or unsupported version byte.
     */
    internal fun validateNoMalformedEncryptedRows(connection: SQLiteConnection) {
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val selectCols = spec.secretColumns.joinToString(", ") { col -> "typeof(`$col`), `$col`" }
            val whereSuspicious = spec.secretColumns.joinToString(" OR ") { col ->
                "(${textEncryptedLikeExpr(col)} OR (`$col` IS NOT NULL AND typeof(`$col`) != 'text'))"
            }
            connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $whereSuspicious").use { stmt ->
                while (stmt.step()) {
                    for (i in spec.secretColumns.indices) {
                        val colType = stmt.getText(i * 2)
                        if (colType == "null") continue
                        if (colType != "text") {
                            throw DatabaseSecretDecryptionException(
                                "Unexpected SQLite storage class '$colType' in ${spec.table}.${spec.secretColumns[i]}",
                            )
                        }
                        val value = stmt.getText(i * 2 + 1)
                        if (DatabaseSecretCipher.hasEncryptedTextPrefix(value) && !DatabaseSecretCipher.isEncryptedText(value)) {
                            throw DatabaseSecretDecryptionException(
                                "Malformed or unsupported encrypted text envelope in ${spec.table}.${spec.secretColumns[i]}",
                            )
                        }
                    }
                }
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val selectCols = spec.secretColumns.joinToString(", ") { col -> "typeof(`$col`), `$col`" }
            val whereSuspicious = spec.secretColumns.joinToString(" OR ") { col ->
                "(${blobEncryptedLikeExpr(col)} OR (`$col` IS NOT NULL AND typeof(`$col`) != 'blob'))"
            }
            connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $whereSuspicious").use { stmt ->
                while (stmt.step()) {
                    for (i in spec.secretColumns.indices) {
                        val colType = stmt.getText(i * 2)
                        if (colType == "null") continue
                        if (colType != "blob") {
                            throw DatabaseSecretDecryptionException(
                                "Unexpected SQLite storage class '$colType' in ${spec.table}.${spec.secretColumns[i]}",
                            )
                        }
                        val value = stmt.getBlob(i * 2 + 1)
                        if (DatabaseSecretCipher.hasEncryptedBlobMagic(value) && !DatabaseSecretCipher.isEncryptedBytes(value)) {
                            throw DatabaseSecretDecryptionException(
                                "Malformed or unsupported encrypted binary envelope in ${spec.table}.${spec.secretColumns[i]}",
                            )
                        }
                    }
                }
            }
        }
    }

    fun migrateLegacyPlaintextRows(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Int {
        validateNoMalformedEncryptedRows(connection)
        if (!hasAnyPlaintextSecretRow(connection)) return 0

        var migratedCount = 0
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            for (spec in TEXT_TABLE_SPECS) {
                if (!tableExists(connection, spec.table)) continue
                migratedCount += migrateTextTable(connection, spec, cipher)
            }
            for (spec in BLOB_TABLE_SPECS) {
                if (!tableExists(connection, spec.table)) continue
                migratedCount += migrateBlobTable(connection, spec, cipher)
            }
            connection.execSQL("COMMIT")
            return migratedCount
        } catch (err: Throwable) {
            runCatching { connection.execSQL("ROLLBACK") }
            throw err
        }
    }

    private sealed class PkValue {
        abstract fun asRowKeySegment(): String
        data class Text(val value: String) : PkValue() {
            override fun asRowKeySegment(): String = value
        }
        data class Integer(val value: Long) : PkValue() {
            override fun asRowKeySegment(): String = value.toString()
        }
    }

    private fun migrateTextTable(
        connection: SQLiteConnection,
        spec: TextTableSpec,
        cipher: DatabaseSecretCipher,
    ): Int {
        val selectCols = (spec.pkColumns.map { it.name } + spec.secretColumns).joinToString(", ") { "`$it`" }
        val wherePlain = spec.secretColumns.joinToString(" OR ") { col -> textPlaintextExpr(col) }
        val rows = mutableListOf<Pair<List<PkValue>, List<String?>>>()
        connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $wherePlain").use { stmt ->
            while (stmt.step()) {
                val pks = spec.pkColumns.mapIndexed { i, pk ->
                    if (pk.isInteger) PkValue.Integer(stmt.getLong(i)) else PkValue.Text(stmt.getText(i))
                }
                val secrets = List(spec.secretColumns.size) { i ->
                    val colIdx = spec.pkColumns.size + i
                    if (stmt.isNull(colIdx)) null else stmt.getText(colIdx)
                }
                rows.add(pks to secrets)
            }
        }
        if (rows.isEmpty()) return 0

        val setClause = spec.secretColumns.joinToString(", ") { "`$it` = ?" }
        val wherePk = spec.pkColumns.joinToString(" AND ") { "`${it.name}` = ?" }
        val updateSql = "UPDATE `${spec.table}` SET $setClause WHERE $wherePk"
        connection.prepare(updateSql).use { updateStmt ->
            for ((pks, secrets) in rows) {
                val rowKey = pks.joinToString(":") { it.asRowKeySegment() }
                updateStmt.reset()
                updateStmt.clearBindings()
                secrets.forEachIndexed { idx, value ->
                    val bindIndex = idx + 1
                    if (value == null) {
                        updateStmt.bindNull(bindIndex)
                    } else if (DatabaseSecretCipher.hasEncryptedTextPrefix(value)) {
                        if (!DatabaseSecretCipher.isEncryptedText(value)) {
                            throw DatabaseSecretDecryptionException(
                                "Malformed or unsupported encrypted text envelope in ${spec.table}.${spec.secretColumns[idx]}",
                            )
                        }
                        updateStmt.bindText(bindIndex, value)
                    } else {
                        updateStmt.bindText(
                            bindIndex,
                            cipher.encryptText(
                                plaintext = value,
                                table = spec.table,
                                column = spec.secretColumns[idx],
                                rowKey = rowKey,
                            ),
                        )
                    }
                }
                pks.forEachIndexed { idx, pkVal ->
                    val bindIndex = spec.secretColumns.size + idx + 1
                    when (pkVal) {
                        is PkValue.Integer -> updateStmt.bindLong(bindIndex, pkVal.value)
                        is PkValue.Text -> updateStmt.bindText(bindIndex, pkVal.value)
                    }
                }
                updateStmt.step()
            }
        }
        return rows.size
    }

    private fun migrateBlobTable(
        connection: SQLiteConnection,
        spec: BlobTableSpec,
        cipher: DatabaseSecretCipher,
    ): Int {
        val selectCols = (spec.pkColumns.map { it.name } + spec.secretColumns).joinToString(", ") { "`$it`" }
        val wherePlain = spec.secretColumns.joinToString(" OR ") { col -> blobPlaintextExpr(col) }
        val rows = mutableListOf<Pair<List<PkValue>, List<ByteArray?>>>()
        connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $wherePlain").use { stmt ->
            while (stmt.step()) {
                val pks = spec.pkColumns.mapIndexed { i, pk ->
                    if (pk.isInteger) PkValue.Integer(stmt.getLong(i)) else PkValue.Text(stmt.getText(i))
                }
                val secrets = List(spec.secretColumns.size) { i ->
                    val colIdx = spec.pkColumns.size + i
                    if (stmt.isNull(colIdx)) null else stmt.getBlob(colIdx)
                }
                rows.add(pks to secrets)
            }
        }
        if (rows.isEmpty()) return 0

        val setClause = spec.secretColumns.joinToString(", ") { "`$it` = ?" }
        val wherePk = spec.pkColumns.joinToString(" AND ") { "`${it.name}` = ?" }
        val updateSql = "UPDATE `${spec.table}` SET $setClause WHERE $wherePk"
        connection.prepare(updateSql).use { updateStmt ->
            for ((pks, secrets) in rows) {
                val rowKey = pks.joinToString(":") { it.asRowKeySegment() }
                updateStmt.reset()
                updateStmt.clearBindings()
                secrets.forEachIndexed { idx, value ->
                    val bindIndex = idx + 1
                    if (value == null) {
                        updateStmt.bindNull(bindIndex)
                    } else if (DatabaseSecretCipher.hasEncryptedBlobMagic(value)) {
                        if (!DatabaseSecretCipher.isEncryptedBytes(value)) {
                            throw DatabaseSecretDecryptionException(
                                "Malformed or unsupported encrypted binary envelope in ${spec.table}.${spec.secretColumns[idx]}",
                            )
                        }
                        updateStmt.bindBlob(bindIndex, value)
                    } else {
                        updateStmt.bindBlob(
                            bindIndex,
                            cipher.encryptBytes(
                                plaintext = value,
                                table = spec.table,
                                column = spec.secretColumns[idx],
                                rowKey = rowKey,
                            ),
                        )
                    }
                }
                pks.forEachIndexed { idx, pkVal ->
                    val bindIndex = spec.secretColumns.size + idx + 1
                    when (pkVal) {
                        is PkValue.Integer -> updateStmt.bindLong(bindIndex, pkVal.value)
                        is PkValue.Text -> updateStmt.bindText(bindIndex, pkVal.value)
                    }
                }
                updateStmt.step()
            }
        }
        return rows.size
    }

    private fun tableExists(connection: SQLiteConnection, tableName: String): Boolean =
        connection.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1").use { stmt ->
            stmt.bindText(1, tableName)
            stmt.step()
        }

    private fun existsQuery(connection: SQLiteConnection, sql: String): Boolean =
        connection.prepare(sql).use { stmt -> stmt.step() }
}
