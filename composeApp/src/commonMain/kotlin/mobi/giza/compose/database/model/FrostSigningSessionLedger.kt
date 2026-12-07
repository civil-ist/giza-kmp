package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * Per-session authenticated state ledger whose canonical SHA-256 table digest is bound into
 * `DatabaseStateEpoch.stateMac` (`giza-db-state-epoch-v2`) and anchored out-of-DB in platform
 * monotonic epoch storage (H2 residual + H3).
 *
 * Keeping the monotonic ledger in its own table (without `ON DELETE CASCADE` from
 * `FrostSigningSession`) simultaneously guarantees:
 * 1. Replaying a pre-signing `FrostSigningSession` / `FrostSigningItem` row snapshot or deleting
 *    a `FrostSigningSession` row while leaving `DatabaseStateEpoch` untouched is immediately
 *    detected as a `DatabaseStateRollbackException` on both cold open and live DAO reads/writes.
 * 2. Corrupting one session's `FrostSigningSession.stateAuthMac` in-place fails that poisoned
 *    session closed (`DatabaseSecretDecryptionException`) without bricking healthy sibling
 *    sessions in the same room during live recovery/resumption.
 */
@Entity
data class FrostSigningSessionLedger(
    @PrimaryKey
    val sessionId: String,
    val stateAuthMac: String,
)
