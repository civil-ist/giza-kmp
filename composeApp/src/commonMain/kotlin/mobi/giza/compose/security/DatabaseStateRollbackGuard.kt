package mobi.giza.compose.security

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import mobi.giza.compose.database.crypto.DatabaseSecretMigration
import mobi.giza.compose.database.model.DatabaseStateEpoch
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
 */
internal object DatabaseStateEpochAuth {
    private const val MAC_DOMAIN: String = "giza-db-state-epoch-v1"

    fun computeMac(
        cipher: DatabaseSecretCipher,
        anchorId: String,
        epoch: Long,
    ): String {
        require(epoch >= PlatformStateEpochSnapshot.INITIAL_EPOCH) { "epoch must be >= 1" }
        return cipher.computeMacHex(MAC_DOMAIN, "$anchorId:$epoch".encodeToByteArray())
    }

    fun verifyMac(
        cipher: DatabaseSecretCipher,
        anchorId: String,
        epoch: Long,
        providedMac: String,
    ): Boolean {
        if (epoch < PlatformStateEpochSnapshot.INITIAL_EPOCH) return false
        return cipher.verifyMacHex(MAC_DOMAIN, "$anchorId:$epoch".encodeToByteArray(), providedMac)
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
        keySource: DatabaseSecretKeySource,
    ): Long {
        if (keySource !is DatabaseSecretKeySource.PlatformKeyStore) {
            // Ephemeral in-memory / test key sources generate a throwaway DEK per open and have no
            // durable key identity across opens, so they must not persist ephemeral-MAC epoch rows
            // into a file-backed database that may subsequently be opened under PlatformKeyStore.
            return PlatformStateEpochSnapshot.INITIAL_EPOCH
        }

        val dbRow = DatabaseStateEpochAuth.readRow(connection)
        if (dbRow != null) {
            if (!DatabaseStateEpochAuth.verifyMac(cipher, anchorId, dbRow.epoch, dbRow.stateMac)) {
                throw DatabaseStateRollbackException(
                    "DatabaseStateEpoch authentication failed (possible state-epoch tampering)",
                )
            }
        }

        val platform = loadPlatformStateEpoch(anchorId, keySource.directory, keySource.keyName)
        if (platform == null) {
            if (dbRow == null) {
                // First open on v58 (fresh DB or clean v57 -> v58 upgrade): initialize epoch = 1.
                val initial = PlatformStateEpochSnapshot.INITIAL_EPOCH
                val mac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, initial)
                DatabaseStateEpochAuth.writeRow(connection, initial, mac)
                initPlatformStateEpoch(anchorId, initial, keySource.directory, keySource.keyName)
                return initial
            }
            if (dbRow.epoch > PlatformStateEpochSnapshot.INITIAL_EPOCH) {
                throw DatabaseStateRollbackException(
                    "Platform monotonic state epoch missing for advanced database (dbEpoch=${dbRow.epoch})",
                )
            }
            // Coherent interrupted-initialization recovery: initial DB row (epoch=1) wrote before
            // platform state epoch initialization finished.
            initPlatformStateEpoch(anchorId, dbRow.epoch, keySource.directory, keySource.keyName)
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
            return dbEpoch
        }

        // Crash recovery for an interrupted [C, C+1] advance:
        // ONLY dbEpoch == pending (C+1) proves SQLite committed C+1 and crashed before platform
        // retired C. If dbEpoch == committed (C), the state is indistinguishable from a genuine
        // C+1 SQLite commit followed by a crash before platform finalization and restoration of
        // the pre-commit snapshot (which would resurrect wiped FROST nonces / MLS ratchets).
        // Therefore any dbEpoch != pending MUST fail closed (H3).
        if (dbEpoch == pending) {
            // SQLite committed C+1 (either a normal advance or an interrupted quarantine recovery)
            // and crashed before platform retired C. Always run verified WAL+VACUUM scrubbing
            // BEFORE retiring C so an interrupted quarantine recovery or nonce-wipe commit cannot
            // leave residual secret bytes in freed pages or WAL, and a busy reader fails closed
            // without retiring C (H3).
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            connection.execSQL("VACUUM")
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            commitPlatformStateEpochAdvance(anchorId, pending, keySource.directory, keySource.keyName)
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
