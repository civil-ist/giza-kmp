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
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.DatabaseSecretMigrationState

/**
 * Coordinates DEK loading, fail-closed missing-key detection, and one-time crash-resumable
 * migration of legacy plaintext MLS/FROST columns into authenticated XChaCha20-Poly1305
 * ciphertexts inside `RoomDatabase.Callback.onOpen`.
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
                        if (loaded.migrationState == DatabaseSecretMigrationState.COMPLETE) {
                            initialized = true
                        }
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
        val existingCipher = cipher
        if (existingCipher != null) {
            if (migrationState == DatabaseSecretMigrationState.COMPLETE) {
                initialized = true
                return
            }
            // Resume an interrupted legacy upgrade whose DEK was persisted with PENDING state.
            // Always run scrubAfterMigration() before sealing COMPLETE even if migrated == 0,
            // in case the prior crash happened after COMMIT but before VACUUM / COMPLETE.
            val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, existingCipher)
            scrubAfterMigration(connection)
            if (migrated > 0) {
                logger.i("Completed resumed at-rest encryption migration for $migrated row(s)")
            }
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
        // already contains encrypted secrets (fail closed on missing/deleted key file).
        if (DatabaseSecretMigration.hasAnyEncryptedSecretRow(connection)) {
            throw DatabaseSecretKeyException(
                "Database contains encrypted secrets but ${DatabaseSecretKeyStore.FILE_NAME} is missing; " +
                    "refusing to generate a replacement key",
            )
        }

        val hasLegacyPlaintext = DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection)
        val freshDek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
        try {
            val freshCipher = DatabaseSecretCipher(freshDek)
            if (hasLegacyPlaintext) {
                // Persist PENDING before touching any DB row so a mid-migration crash resumes cleanly.
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.PENDING,
                    keyName = source.keyName,
                )
                cipher = freshCipher
                migrationState = DatabaseSecretMigrationState.PENDING

                val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, freshCipher)
                if (migrated > 0) {
                    scrubAfterMigration(connection)
                    logger.i("Migrated $migrated legacy plaintext secret row(s) to at-rest encryption")
                }

                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE,
                    keyName = source.keyName,
                )
                migrationState = DatabaseSecretMigrationState.COMPLETE
                initialized = true
            } else {
                // Fresh install with no legacy plaintext rows: seal COMPLETE immediately so
                // offline plaintext injection can never be silently re-encrypted on future opens.
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE,
                    keyName = source.keyName,
                )
                cipher = freshCipher
                migrationState = DatabaseSecretMigrationState.COMPLETE
                initialized = true
            }
        } catch (err: Throwable) {
            if (!initialized) {
                cipher?.destroy()
                cipher = null
            }
            throw err
        } finally {
            freshDek.fill(0)
        }
    }

    private fun scrubAfterMigration(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        connection.execSQL("VACUUM")
        connection.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
    }
}

/**
 * Row-level legacy plaintext detection and atomic upgrade migration for all 13 MLS/FROST
 * secret-bearing tables in `GizaDatabase`.
 */
object DatabaseSecretMigration {
    private const val BLOB_MAGIC_AND_VERSION_HEX: String = "${DatabaseSecretCipher.BLOB_MAGIC_HEX}01"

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
    )

    fun hasAnyEncryptedSecretRow(connection: SQLiteConnection): Boolean {
        val prefixLen = DatabaseSecretCipher.TEXT_PREFIX.length
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col ->
                "substr(`$col`, 1, $prefixLen) = '${DatabaseSecretCipher.TEXT_PREFIX}'"
            }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col ->
                "(length(`$col`) >= 49 AND upper(hex(substr(`$col`, 1, 9))) = '$BLOB_MAGIC_AND_VERSION_HEX')"
            }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        return false
    }

    fun hasAnyPlaintextSecretRow(connection: SQLiteConnection): Boolean {
        val prefixLen = DatabaseSecretCipher.TEXT_PREFIX.length
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col ->
                "(`$col` IS NOT NULL AND substr(`$col`, 1, $prefixLen) != '${DatabaseSecretCipher.TEXT_PREFIX}')"
            }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col ->
                "(`$col` IS NOT NULL AND NOT (length(`$col`) >= 49 AND upper(hex(substr(`$col`, 1, 9))) = '$BLOB_MAGIC_AND_VERSION_HEX'))"
            }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        return false
    }

    fun migrateLegacyPlaintextRows(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Int {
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
        val prefixLen = DatabaseSecretCipher.TEXT_PREFIX.length
        val wherePlain = spec.secretColumns.joinToString(" OR ") { col ->
            "(`$col` IS NOT NULL AND substr(`$col`, 1, $prefixLen) != '${DatabaseSecretCipher.TEXT_PREFIX}')"
        }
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
                    } else if (DatabaseSecretCipher.isEncryptedText(value)) {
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
        val wherePlain = spec.secretColumns.joinToString(" OR ") { col ->
            "(`$col` IS NOT NULL AND NOT (length(`$col`) >= 49 AND upper(hex(substr(`$col`, 1, 9))) = '$BLOB_MAGIC_AND_VERSION_HEX'))"
        }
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
                    } else if (DatabaseSecretCipher.isEncryptedBytes(value)) {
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
