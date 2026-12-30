package mobi.giza.compose.security

import androidx.room3.PooledConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import fr.acinq.bitcoin.crypto.Digest
import mobi.giza.compose.database.crypto.DatabaseSecretMigration
import mobi.giza.compose.database.crypto.FrostSigningStateAuth
import mobi.giza.compose.database.model.DatabaseStateEpoch
import mobi.giza.compose.extensions.toHex
import okio.Buffer
import okio.Path

/**
 * Raised when the database's authenticated monotonic state epoch lags behind or diverges from the
 * out-of-DB platform monotonic state root (AndroidKeyStore key-alias ratchet, iOS Keychain
 * `ThisDeviceOnly` state, or JVM authenticated epoch anchor), indicating a state rollback or
 * tampering of live MLS / FROST state (H3).
 */
class DatabaseStateRollbackException(
    message: String,
    cause: Throwable? = null,
    /**
     * `true` ONLY when cold open encountered the exact ambiguous 1-step pending advance state
     * (`platform = [C, C+1]` and `dbEpoch == C`, valid MAC), which may arise from either an honest
     * pre-commit crash or an adversarial post-commit/pre-flush snapshot restore.
     * `DatabaseSecretCipherHolder.initializePersistentKeyAndMigrate` automatically runs bounded
     * conservative quarantine recovery (`DatabaseStateRollbackRecovery.recoverAmbiguousPendingEpoch`)
     * ONLY when this flag is `true`, while all steady-state, multi-step, missing-row, and tampered
     * rollbacks fail closed.
     */
    val isAmbiguousPendingRecovery: Boolean = false,
) : DatabaseSecretKeyException(message, cause)

/**
 * Crash-safe `[N, N+1]` monotonic state snapshot stored outside `aux.db` in platform key storage:
 * - Steady state: `committedEpoch = N`, `pendingEpoch = null` (ONLY `dbEpoch == N` is accepted).
 * - In-flight advance: `committedEpoch = N`, `pendingEpoch = N + 1` (crash recovery resolves
 *   strictly forward to `N + 1` and deletes/retires `N`, never decrementing hardware state).
 */
internal data class PlatformStateEpochSnapshot(
    val committedEpoch: Long,
    val pendingEpoch: Long? = null,
) {
    init {
        require(committedEpoch >= INITIAL_EPOCH) { "committedEpoch must be >= $INITIAL_EPOCH" }
        if (pendingEpoch != null) {
            require(pendingEpoch == committedEpoch + 1L) {
                "pendingEpoch ($pendingEpoch) must equal committedEpoch + 1 (${committedEpoch + 1L})"
            }
        }
    }

    companion object {
        const val INITIAL_EPOCH: Long = 1L
    }
}

/**
 * DEK-keyed HMAC-SHA256 authentication and raw SQLite helpers for `DatabaseStateEpoch`.
 *
 * v2 (`giza-db-state-epoch-v2`) binds `(anchorId, epoch, frostStateDigest)` so selective
 * restoration, deletion, or splicing of `FrostSigningSession` / `FrostSigningItem` rows inside
 * `aux.db` while leaving `DatabaseStateEpoch.epoch` untouched immediately fails verification
 * on both cold open and live in-process reads/writes (H2 residual + H3).
 */
internal object DatabaseStateEpochAuth {
    private const val MAC_DOMAIN_LEGACY_V1: String = "giza-db-state-epoch-v1"
    private const val MAC_DOMAIN_V2: String = "giza-db-state-epoch-v2"
    private const val FROST_DIGEST_QUERY: String =
        "SELECT `sessionId`, `stateAuthMac` FROM `FrostSigningSessionLedger` ORDER BY `sessionId` ASC, `stateAuthMac` ASC"

    val EMPTY_FROST_STATE_DIGEST: ByteArray = run {
        val buf = Buffer()
        buf.writeInt(0)
        Digest.sha256().hash(buf.readByteArray())
    }

    fun computeMac(
        cipher: DatabaseSecretCipher,
        anchorId: String,
        epoch: Long,
        frostStateDigest: ByteArray,
    ): String {
        require(epoch >= PlatformStateEpochSnapshot.INITIAL_EPOCH) { "epoch must be >= 1" }
        require(frostStateDigest.size == 32) { "frostStateDigest must be 32-byte SHA-256" }
        return cipher.computeMacHex(MAC_DOMAIN_V2, canonicalPayloadV2(anchorId, epoch, frostStateDigest))
    }

    fun verifyMac(
        cipher: DatabaseSecretCipher,
        anchorId: String,
        epoch: Long,
        frostStateDigest: ByteArray,
        providedMac: String,
    ): Boolean {
        if (epoch < PlatformStateEpochSnapshot.INITIAL_EPOCH) return false
        if (frostStateDigest.size != 32) return false
        return cipher.verifyMacHex(MAC_DOMAIN_V2, canonicalPayloadV2(anchorId, epoch, frostStateDigest), providedMac)
    }

    fun verifyLegacyV1Mac(
        cipher: DatabaseSecretCipher,
        anchorId: String,
        epoch: Long,
        providedMac: String,
    ): Boolean {
        if (epoch < PlatformStateEpochSnapshot.INITIAL_EPOCH) return false
        return cipher.verifyMacHex(MAC_DOMAIN_LEGACY_V1, "$anchorId:$epoch".encodeToByteArray(), providedMac)
    }

    private fun canonicalPayloadV2(
        anchorId: String,
        epoch: Long,
        frostStateDigest: ByteArray,
    ): ByteArray {
        val anchorBytes = anchorId.encodeToByteArray()
        return Buffer()
            .writeInt(anchorBytes.size)
            .write(anchorBytes)
            .writeLong(epoch)
            .writeInt(frostStateDigest.size)
            .write(frostStateDigest)
            .readByteArray()
    }

    fun computeFrostStateDigest(connection: SQLiteConnection): ByteArray {
        val hasTable = connection.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'FrostSigningSessionLedger' LIMIT 1",
        ).use { it.step() }
        if (!hasTable) return EMPTY_FROST_STATE_DIGEST.copyOf()
        return connection.prepare(FROST_DIGEST_QUERY).use { stmt ->
            computeFrostStateDigestFromStatement(stmt)
        }
    }

    suspend fun computeFrostStateDigest(connection: PooledConnection): ByteArray =
        connection.usePrepared(FROST_DIGEST_QUERY) { stmt ->
            computeFrostStateDigestFromStatement(stmt)
        }

    fun computeFrostStateDigestHex(connection: SQLiteConnection): String =
        computeFrostStateDigest(connection).toHex()

    suspend fun computeFrostStateDigestHex(connection: PooledConnection): String =
        computeFrostStateDigest(connection).toHex()

    private fun computeFrostStateDigestFromStatement(stmt: SQLiteStatement): ByteArray {
        val rows = ArrayList<Pair<String, String>>()
        while (stmt.step()) {
            val id = stmt.getText(0)
            if (stmt.isNull(1)) {
                throw DatabaseStateRollbackException(
                    "Unauthenticated FrostSigningSession ($id) detected during state-epoch digest verification",
                )
            }
            val mac = stmt.getText(1)
            if (mac.isEmpty()) {
                throw DatabaseStateRollbackException(
                    "Empty FrostSigningSession.stateAuthMac ($id) detected during state-epoch digest verification",
                )
            }
            rows += id to mac
        }
        if (rows.isEmpty()) return EMPTY_FROST_STATE_DIGEST.copyOf()
        val buf = Buffer()
        buf.writeInt(rows.size)
        for ((id, mac) in rows) {
            val idBytes = id.encodeToByteArray()
            val macBytes = mac.encodeToByteArray()
            buf.writeInt(idBytes.size)
            buf.write(idBytes)
            buf.writeInt(macBytes.size)
            buf.write(macBytes)
        }
        return Digest.sha256().hash(buf.readByteArray())
    }

    /**
     * Authenticates every `FrostSigningSession` row and its ordered `FrostSigningItem` batch
     * directly against [cipher] before upgrading a legacy v1 `DatabaseStateEpoch` MAC to v2,
     * guaranteeing pre-upgrade row tampering can never be laundered into a fresh v2 digest.
     */
    fun verifyAllFrostSessionsRawOrThrow(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ) {
        val hasSessionTable = connection.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'FrostSigningSession' LIMIT 1",
        ).use { it.step() }
        if (!hasSessionTable) return

        data class RawSession(
            val view: FrostSigningStateAuth.SessionAuthView,
            val stateAuthMac: String?,
        )
        val sessions = ArrayList<RawSession>()
        connection.prepare(
            "SELECT `id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `dkgSessionId`, " +
                "`threshold`, `participantCount`, `signerId`, `derivationPath`, `generation`, " +
                "`subject`, `stage`, `signerIds`, `signApprovedAt`, `signDeclinedAt`, `ownPartialSignedAt`, `stateAuthMac` " +
                "FROM `FrostSigningSession` ORDER BY `id` ASC, `userPublicKey` ASC",
        ).use { stmt ->
            while (stmt.step()) {
                sessions += RawSession(
                    view = FrostSigningStateAuth.SessionAuthView(
                        id = stmt.getText(0),
                        chatRoomId = stmt.getText(1),
                        coordinatorPublicKey = stmt.getText(2),
                        userPublicKey = stmt.getText(3),
                        dkgSessionId = stmt.getText(4),
                        threshold = stmt.getLong(5).toInt(),
                        participantCount = stmt.getLong(6).toInt(),
                        signerId = stmt.getLong(7).toInt(),
                        derivationPath = if (stmt.isNull(8)) null else stmt.getText(8),
                        generation = if (stmt.isNull(9)) null else stmt.getLong(9).toInt(),
                        subjectName = stmt.getText(10),
                        stageName = stmt.getText(11),
                        signerIds = if (stmt.isNull(12)) null else stmt.getText(12),
                        signApprovedAtEpochSec = if (stmt.isNull(13)) null else stmt.getLong(13),
                        signDeclinedAtEpochSec = if (stmt.isNull(14)) null else stmt.getLong(14),
                        ownPartialSignedAtEpochSec = if (stmt.isNull(15)) null else stmt.getLong(15),
                    ),
                    stateAuthMac = if (stmt.isNull(16)) null else stmt.getText(16),
                )
            }
        }
        if (sessions.isEmpty()) return

        connection.prepare(
            "SELECT `itemIndex`, `eventId`, `unsignedEventJson`, `nonceRandom`, `aggregatedNonce`, `signature` " +
                "FROM `FrostSigningItem` WHERE `sessionId` = ? AND `userPublicKey` = ? ORDER BY `itemIndex` ASC",
        ).use { itemStmt ->
            for (s in sessions) {
                val mac = s.stateAuthMac
                if (mac.isNullOrEmpty()) {
                    throw DatabaseStateRollbackException(
                        "Unauthenticated FROST signing session ${s.view.id} detected during state-epoch verification",
                    )
                }
                itemStmt.reset()
                itemStmt.clearBindings()
                itemStmt.bindText(1, s.view.id)
                itemStmt.bindText(2, s.view.userPublicKey)
                val items = ArrayList<FrostSigningStateAuth.ItemAuthView>()
                while (itemStmt.step()) {
                    val idx = itemStmt.getLong(0).toInt()
                    val rowKey = "${s.view.id}:$idx"
                    val plainNonce = try {
                        cipher.decryptText(itemStmt.getText(3), "FrostSigningItem", "nonceRandom", rowKey)
                    } catch (e: DatabaseSecretDecryptionException) {
                        throw DatabaseStateRollbackException(
                            "FROST signing item nonce authentication failed for ${s.view.id}:$idx",
                            e,
                        )
                    }
                    items += FrostSigningStateAuth.ItemAuthView(
                        itemIndex = idx,
                        eventId = itemStmt.getText(1),
                        unsignedEventJson = itemStmt.getText(2),
                        aggregatedNonce = if (itemStmt.isNull(4)) null else itemStmt.getText(4),
                        signature = if (itemStmt.isNull(5)) null else itemStmt.getText(5),
                        nonceConsumed = plainNonce.isEmpty(),
                    )
                }
                val expectedMac = FrostSigningStateAuth.computeMac(cipher, s.view, items)
                if (expectedMac != mac) {
                    throw DatabaseStateRollbackException(
                        "FROST signing session state authentication failed for ${s.view.id}",
                    )
                }
            }
        }
    }

    /**
     * Synchronizes `FrostSigningSessionLedger` from already-authenticated `FrostSigningSession`
     * rows during one-time initialization, anchor-guarded legacy migration, or ambiguous-epoch
     * quarantine recovery. Caller MUST have verified all sessions via [verifyAllFrostSessionsRawOrThrow]
     * (or freshly computed and written all session MACs during quarantine).
     */
    fun syncFrostLedgerFromVerifiedSessions(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `FrostSigningSessionLedger` " +
                "(`sessionId` TEXT NOT NULL, `userPublicKey` TEXT NOT NULL, `stateAuthMac` TEXT NOT NULL, " +
                "PRIMARY KEY(`sessionId`, `userPublicKey`))",
        )
        connection.execSQL("DELETE FROM `FrostSigningSessionLedger`")
        val hasSessionTable = connection.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'FrostSigningSession' LIMIT 1",
        ).use { it.step() }
        if (!hasSessionTable) return
        connection.execSQL(
            "INSERT INTO `FrostSigningSessionLedger` (`sessionId`, `userPublicKey`, `stateAuthMac`) " +
                "SELECT `id`, `userPublicKey`, `stateAuthMac` FROM `FrostSigningSession` ORDER BY `id` ASC",
        )
    }

    /**
     * Verifies on cold open (and pre-quarantine recovery) that every `FrostSigningSession` and
     * `FrostSigningItem` passes DEK MAC verification AND that the live `FrostSigningSession` table
     * matches `FrostSigningSessionLedger` 1-to-1, catching selective row snapshot replay or row
     * deletion even when `FrostSigningSessionLedger` and `DatabaseStateEpoch` were left untouched.
     */
    fun verifySessionsMatchLedgerAndMacsOrThrow(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ) {
        verifyAllFrostSessionsRawOrThrow(connection, cipher)
        val hasSessionTable = connection.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'FrostSigningSession' LIMIT 1",
        ).use { it.step() }
        // Row for row, owner included: a session row is one profile's (docs/two-profiles-in-one-group.md).
        val sessions = ArrayList<Triple<String, String, String>>()
        if (hasSessionTable) {
            connection.prepare(
                "SELECT `id`, `userPublicKey`, `stateAuthMac` FROM `FrostSigningSession` ORDER BY `id` ASC, `userPublicKey` ASC",
            ).use { stmt ->
                while (stmt.step()) {
                    val mac = if (stmt.isNull(2)) "" else stmt.getText(2)
                    sessions += Triple(stmt.getText(0), stmt.getText(1), mac)
                }
            }
        }
        val hasLedgerTable = connection.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'FrostSigningSessionLedger' LIMIT 1",
        ).use { it.step() }
        val ledger = ArrayList<Triple<String, String, String>>()
        if (hasLedgerTable) {
            connection.prepare(
                "SELECT `sessionId`, `userPublicKey`, `stateAuthMac` FROM `FrostSigningSessionLedger` " +
                    "ORDER BY `sessionId` ASC, `userPublicKey` ASC",
            ).use { stmt ->
                while (stmt.step()) {
                    val mac = if (stmt.isNull(2)) "" else stmt.getText(2)
                    ledger += Triple(stmt.getText(0), stmt.getText(1), mac)
                }
            }
        }
        if (sessions != ledger) {
            throw DatabaseStateRollbackException(
                "FROST signing session table diverged from authenticated monotonic state ledger " +
                    "(possible pre-signing row replay or session deletion)",
            )
        }
    }

    fun readRow(connection: SQLiteConnection): DatabaseStateEpoch? {
        connection.prepare(
            "SELECT `id`, `epoch`, `stateMac` FROM `DatabaseStateEpoch` WHERE `id` = ${DatabaseStateEpoch.SINGLETON_ID} LIMIT 1",
        ).use { stmt ->
            if (!stmt.step()) return null
            return DatabaseStateEpoch(
                id = stmt.getLong(0).toInt(),
                epoch = stmt.getLong(1),
                stateMac = stmt.getText(2),
            )
        }
    }

    suspend fun readRow(connection: PooledConnection): DatabaseStateEpoch? =
        connection.usePrepared(
            "SELECT `id`, `epoch`, `stateMac` FROM `DatabaseStateEpoch` WHERE `id` = ${DatabaseStateEpoch.SINGLETON_ID} LIMIT 1",
        ) { stmt ->
            if (!stmt.step()) {
                null
            } else {
                DatabaseStateEpoch(
                    id = stmt.getLong(0).toInt(),
                    epoch = stmt.getLong(1),
                    stateMac = stmt.getText(2),
                )
            }
        }

    fun writeRow(connection: SQLiteConnection, epoch: Long, stateMac: String) {
        connection.prepare(
            "INSERT OR REPLACE INTO `DatabaseStateEpoch` (`id`, `epoch`, `stateMac`) VALUES (?, ?, ?)",
        ).use { stmt ->
            stmt.bindLong(1, DatabaseStateEpoch.SINGLETON_ID.toLong())
            stmt.bindLong(2, epoch)
            stmt.bindText(3, stateMac)
            stmt.step()
        }
    }
}

/**
 * Verifies or initializes the database's monotonic state epoch during `onDatabaseOpen` (H3).
 *
 * Durability prerequisite: file-backed connections must run with `PRAGMA synchronous = FULL`
 * (enforced by `SecureDeleteDriver`, overriding Room 3's WAL-mode `NORMAL` default) so an
 * `aux.db` commit advancing `DatabaseStateEpoch` to `C+1` is `fsync()`ed to disk before
 * `commitPlatformStateEpochAdvance(C+1)` durably retires `C` in external storage.
 *
 * Security boundary by platform:
 * - **Android (`AndroidKeyStore`) & iOS (`Keychain` `ThisDeviceOnly`):** The monotonic epoch root
 *   lives outside the app data directory in OS/hardware key storage, rejecting full-database +
 *   DEK snapshot rollbacks (even a 1-step rollback `N+1 -> N` after commit).
 * - **Desktop (JVM):** Uses an AEAD-authenticated sidecar `aux-db-state-epoch.anchor` under
 *   `JvmKeyStore` which rejects `aux.db`-only rollbacks and missing-anchor tampering for advanced
 *   DBs (`dbEpoch > 1`). Full-directory rollback/deletion on Desktop remains explicitly outside
 *   `JvmKeyStore`'s file-backed trust boundary until an OS keychain replaces `JvmKeyStore`.
 */
internal object DatabaseStateRollbackVerifier {
    fun verifyOrInitializeOnOpen(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
        anchorId: String,
        stateEpochV2AnchorId: String,
        keySource: DatabaseSecretKeySource,
    ): Long {
        if (keySource !is DatabaseSecretKeySource.PlatformKeyStore) {
            // Ephemeral in-memory / test key sources generate a throwaway DEK per open and have no
            // durable key identity across opens, so they must not persist ephemeral-MAC epoch rows
            // into a file-backed database that may subsequently be opened under PlatformKeyStore.
            return PlatformStateEpochSnapshot.INITIAL_EPOCH
        }

        val isEpochV2Anchored = isMigrationCompleteAnchored(
            stateEpochV2AnchorId,
            keySource.directory,
            keySource.keyName,
        )
        val dbRow = DatabaseStateEpochAuth.readRow(connection)
        var needsLegacyV1Upgrade = false
        if (dbRow != null) {
            val frostDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
            val v2Ok = DatabaseStateEpochAuth.verifyMac(
                cipher = cipher,
                anchorId = anchorId,
                epoch = dbRow.epoch,
                frostStateDigest = frostDigest,
                providedMac = dbRow.stateMac,
            )
            if (v2Ok) {
                DatabaseStateEpochAuth.verifySessionsMatchLedgerAndMacsOrThrow(connection, cipher)
            } else {
                if (!isEpochV2Anchored &&
                    DatabaseStateEpochAuth.verifyLegacyV1Mac(cipher, anchorId, dbRow.epoch, dbRow.stateMac)
                ) {
                    // One-time pre-v2 DatabaseStateEpoch upgrade: verify every individual FROST
                    // session/item MAC BEFORE trusting the table digest or sealing v2.
                    DatabaseStateEpochAuth.verifyAllFrostSessionsRawOrThrow(connection, cipher)
                    needsLegacyV1Upgrade = true
                } else {
                    throw DatabaseStateRollbackException(
                        "DatabaseStateEpoch authentication failed (possible FROST state replay or state-epoch tampering)",
                    )
                }
            }
        }

        val platform = loadPlatformStateEpoch(anchorId, keySource.directory, keySource.keyName)
        if (platform == null) {
            if (dbRow == null) {
                // First open on v58+ (fresh DB or clean v57 -> v60+ upgrade): initialize epoch = 1 with v2 FROST-bound MAC.
                DatabaseStateEpochAuth.verifyAllFrostSessionsRawOrThrow(connection, cipher)
                DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
                val initialDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                val initial = PlatformStateEpochSnapshot.INITIAL_EPOCH
                val mac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, initial, initialDigest)
                DatabaseStateEpochAuth.writeRow(connection, initial, mac)
                initPlatformStateEpoch(anchorId, initial, keySource.directory, keySource.keyName)
                recordMigrationCompleteAnchor(stateEpochV2AnchorId, keySource.directory, keySource.keyName)
                return initial
            }
            if (dbRow.epoch > PlatformStateEpochSnapshot.INITIAL_EPOCH) {
                throw DatabaseStateRollbackException(
                    "Platform monotonic state epoch missing for advanced database (dbEpoch=${dbRow.epoch})",
                )
            }
            // Coherent interrupted-initialization recovery: initial DB row (epoch=1) wrote before
            // platform state epoch initialization finished.
            if (needsLegacyV1Upgrade) {
                DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
                val upgradedDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                val upgradedMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, dbRow.epoch, upgradedDigest)
                DatabaseStateEpochAuth.writeRow(connection, dbRow.epoch, upgradedMac)
            }
            initPlatformStateEpoch(anchorId, dbRow.epoch, keySource.directory, keySource.keyName)
            if (!isEpochV2Anchored) {
                recordMigrationCompleteAnchor(stateEpochV2AnchorId, keySource.directory, keySource.keyName)
            }
            return dbRow.epoch
        }

        if (dbRow == null) {
            throw DatabaseStateRollbackException(
                "DatabaseStateEpoch row missing while platform monotonic epoch is ${platform.committedEpoch} " +
                    "(possible rollback to pre-v58 snapshot)",
            )
        }

        val dbEpoch = dbRow.epoch
        val pending = platform.pendingEpoch
        if (pending == null) {
            if (dbEpoch != platform.committedEpoch) {
                throw DatabaseStateRollbackException(
                    "Live MLS/FROST database state rollback or divergence detected: " +
                        "dbEpoch=$dbEpoch, platformEpoch=${platform.committedEpoch}",
                )
            }
            if (needsLegacyV1Upgrade) {
                DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
                val upgradedDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                val upgradedMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, dbEpoch, upgradedDigest)
                DatabaseStateEpochAuth.writeRow(connection, dbEpoch, upgradedMac)
            }
            if (!isEpochV2Anchored) {
                recordMigrationCompleteAnchor(stateEpochV2AnchorId, keySource.directory, keySource.keyName)
            }
            return dbEpoch
        }

        // Crash recovery for an interrupted [C, C+1] advance:
        // ONLY dbEpoch == pending (C+1) proves SQLite committed C+1 and crashed before platform
        // retired C. If dbEpoch == committed (C), the state is indistinguishable from a genuine
        // C+1 SQLite commit followed by a crash before platform finalization and restoration of
        // the pre-commit snapshot (which would resurrect wiped FROST nonces / MLS ratchets).
        // Therefore any dbEpoch != pending MUST fail closed (H3).
        if (dbEpoch == pending) {
            if (needsLegacyV1Upgrade) {
                DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
                val upgradedDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                val upgradedMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, pending, upgradedDigest)
                DatabaseStateEpochAuth.writeRow(connection, pending, upgradedMac)
            }
            // SQLite committed C+1 (either a normal advance or an interrupted quarantine recovery)
            // and crashed before platform retired C. Always run verified WAL+VACUUM scrubbing
            // BEFORE retiring C so an interrupted quarantine recovery or nonce-wipe commit cannot
            // leave residual secret bytes in freed pages or WAL, and a busy reader fails closed
            // without retiring C (H3).
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            connection.execSQL("VACUUM")
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            commitPlatformStateEpochAdvance(anchorId, pending, keySource.directory, keySource.keyName)
            if (!isEpochV2Anchored) {
                recordMigrationCompleteAnchor(stateEpochV2AnchorId, keySource.directory, keySource.keyName)
            }
            return pending
        }
        val isAmbiguous = dbEpoch == platform.committedEpoch
        throw DatabaseStateRollbackException(
            message = "Ambiguous or rolled-back live MLS/FROST database state during pending epoch advance: " +
                "dbEpoch=$dbEpoch, platformRange=[${platform.committedEpoch}, $pending]",
            isAmbiguousPendingRecovery = isAmbiguous,
        )
    }
}

internal expect fun loadPlatformStateEpoch(
    anchorId: String,
    dir: Path,
    keyName: String,
): PlatformStateEpochSnapshot?

internal expect fun initPlatformStateEpoch(
    anchorId: String,
    initialEpoch: Long,
    dir: Path,
    keyName: String,
)

internal expect fun beginPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    nextEpoch: Long,
    dir: Path,
    keyName: String,
)

internal expect fun commitPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    dir: Path,
    keyName: String,
)
