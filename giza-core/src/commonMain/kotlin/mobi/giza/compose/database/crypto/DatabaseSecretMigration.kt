package mobi.giza.compose.database.crypto

import androidx.room3.deferredTransaction
import androidx.room3.immediateTransaction
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.DatabaseStateEpoch
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.DatabaseSecretMigrationState
import mobi.giza.compose.security.DatabaseStateEpochAuth
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.DatabaseStateRollbackVerifier
import mobi.giza.compose.security.PlatformStateEpochSnapshot
import mobi.giza.compose.security.beginPlatformStateEpochAdvance
import mobi.giza.compose.security.commitPlatformStateEpochAdvance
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
    private val stateEpochMutex = Mutex()

    @Volatile
    private var cipher: DatabaseSecretCipher? = null

    @Volatile
    private var migrationState: DatabaseSecretMigrationState? = null

    @Volatile
    private var loadedFormatVersion: Int = DatabaseSecretKeyStore.VERSION_V2.toInt()

    @Volatile
    private var anchorId: String? = null

    @Volatile
    private var v2AnchorId: String? = null

    @Volatile
    private var stateEpochV2AnchorId: String? = null

    @Volatile
    private var groupDmSecretAnchorId: String? = null

    @Volatile
    private var ephemeralCommittedFrostDigestHex: String? = null

    @Volatile
    private var ephemeralStagedFrostDigestHex: String? = null

    @Volatile
    private var committedStateEpoch: Long = 0L

    @Volatile
    private var stagedStateEpoch: Long? = null

    @Volatile
    private var pendingFlushFailure: Boolean = false

    @Volatile
    private var pendingVerifiedScrubAndVacuumBeforeFinalize: Boolean = false

    @Volatile
    var lastAmbiguousRecoveryReport: AmbiguousEpochRecoveryReport? = null
        private set

    @Volatile
    internal var beforePlatformEpochCommitForTest: ((Long) -> Unit)? = null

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
                    anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(dek)
                    v2AnchorId = DatabaseSecretKeyStore.computeV2MigrationAnchorId(dek)
                    stateEpochV2AnchorId = DatabaseSecretKeyStore.computeStateEpochV2AnchorId(dek)
                    groupDmSecretAnchorId = DatabaseSecretKeyStore.computeGroupDmSecretMigrationAnchorId(dek)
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
                        loadedFormatVersion = loaded.formatVersion
                        anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
                        v2AnchorId = DatabaseSecretKeyStore.computeV2MigrationAnchorId(loaded.dek)
                        stateEpochV2AnchorId = DatabaseSecretKeyStore.computeStateEpochV2AnchorId(loaded.dek)
                        groupDmSecretAnchorId = DatabaseSecretKeyStore.computeGroupDmSecretMigrationAnchorId(loaded.dek)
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
        v2AnchorId = null
        stateEpochV2AnchorId = null
        groupDmSecretAnchorId = null
        ephemeralCommittedFrostDigestHex = null
        ephemeralStagedFrostDigestHex = null
        committedStateEpoch = 0L
        stagedStateEpoch = null
        pendingFlushFailure = false
        pendingVerifiedScrubAndVacuumBeforeFinalize = false
        lastAmbiguousRecoveryReport = null
        beforePlatformEpochCommitForTest = null
        cipher?.destroy()
        cipher = null
    }

    /**
     * Executes [block] AND verifies that the `FrostSigningSessionLedger` digest in that SAME SQLite
     * MVCC snapshot matches the authenticated `DatabaseStateEpoch` row anchored to
     * `committedStateEpoch..stagedStateEpoch`.
     *
     * Pinning one `deferredTransaction` on one reader connection (reading `DatabaseStateEpoch` and
     * `FrostSigningSessionLedger` first so SQLite's `BEGIN DEFERRED` immediately acquires its WAL
     * read-mark before [block] runs any DAO queries on the same connection) prevents a concurrent
     * writer committing mid-read from splitting one DAO call or `Flow` emission across two
     * snapshots (`T1` vs `T2`), while remaining completely lock-free with respect to writers.
     */
    suspend fun <T> withAuthenticatedFrostReadSnapshot(
        database: GizaDatabase,
        block: suspend (DatabaseSecretCipher) -> T,
    ): T {
        val activeNested = coroutineContext[ActiveMonotonicAdvanceContext]
        if (activeNested != null && activeNested.holder === this) {
            // Already authenticated on entry to the enclosing exclusive writer transaction.
            return block(ensureReady(database))
        }
        val activeCipher = ensureReady(database)
        if (keySource !is DatabaseSecretKeySource.PlatformKeyStore) {
            val committedBefore = ephemeralCommittedFrostDigestHex
            val stagedBefore = ephemeralStagedFrostDigestHex
            val (result, actualHex) = database.useReaderConnection { conn ->
                if (conn.inTransaction()) {
                    val snapHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(conn)
                    val out = block(activeCipher)
                    out to snapHex
                } else {
                    conn.deferredTransaction {
                        val snapHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(conn)
                        val out = block(activeCipher)
                        out to snapHex
                    }
                }
            }
            // Read staged BEFORE committed (reverse of writer's committed-then-null-staged order)
            // so finalizing a concurrent advance can never hide the in-flight digest between reads.
            val stagedAfter = ephemeralStagedFrostDigestHex
            val committedAfter = ephemeralCommittedFrostDigestHex
            val matches = actualHex == committedBefore ||
                (stagedBefore != null && actualHex == stagedBefore) ||
                actualHex == committedAfter ||
                (stagedAfter != null && actualHex == stagedAfter)
            if (!matches) {
                throw DatabaseStateRollbackException(
                    "FROST signing session state replay or unauthenticated row mutation detected",
                )
            }
            return result
        }

        val currentAnchorId = anchorId
            ?: throw DatabaseSecretKeyException("Database state epoch anchor is not initialized")
        val minEpoch = committedStateEpoch
        if (minEpoch < PlatformStateEpochSnapshot.INITIAL_EPOCH) {
            throw DatabaseStateRollbackException("Database monotonic state epoch is not initialized")
        }
        val (result, dbRow, frostDigest) = database.useReaderConnection { conn ->
            if (conn.inTransaction()) {
                val row = DatabaseStateEpochAuth.readRow(conn)
                val digest = DatabaseStateEpochAuth.computeFrostStateDigest(conn)
                val out = block(activeCipher)
                Triple(out, row, digest)
            } else {
                conn.deferredTransaction {
                    val row = DatabaseStateEpochAuth.readRow(conn)
                    val digest = DatabaseStateEpochAuth.computeFrostStateDigest(conn)
                    val out = block(activeCipher)
                    Triple(out, row, digest)
                }
            }
        }
        // Read stagedStateEpoch BEFORE committedStateEpoch (reverse of finalizePlatformEpochLocked's
        // `committedStateEpoch = targetEpoch; stagedStateEpoch = null` write order) so a concurrent
        // writer finalizing C+1 cannot produce a torn `(committed=C, staged=null)` upper bound.
        val stagedAfter = stagedStateEpoch
        val committedAfter = committedStateEpoch
        val maxEpoch = maxOf(committedAfter, stagedAfter ?: committedAfter)
        if (dbRow == null) {
            throw DatabaseStateRollbackException("DatabaseStateEpoch row missing during FROST state verification")
        }
        if (dbRow.epoch !in minEpoch..maxEpoch) {
            throw DatabaseStateRollbackException(
                "Live database state epoch mismatch during FROST read: dbEpoch=${dbRow.epoch}, expected=$minEpoch..$maxEpoch",
            )
        }
        if (!DatabaseStateEpochAuth.verifyMac(activeCipher, currentAnchorId, dbRow.epoch, frostDigest, dbRow.stateMac)) {
            throw DatabaseStateRollbackException(
                "FROST signing session state does not match authenticated DatabaseStateEpoch (possible state replay)",
            )
        }
        return result
    }

    /**
     * Verifies that the live `FrostSigningSessionLedger` digest in SQLite matches the authenticated
     * monotonic `DatabaseStateEpoch` row (anchored to `committedStateEpoch..stagedStateEpoch`),
     * catching selective FROST row restoration, splicing, or deletion even when `DatabaseStateEpoch`
     * was left untouched at the current epoch (H2 residual).
     */
    suspend fun verifyFrostStateBoundToCurrentEpoch(database: GizaDatabase) {
        withAuthenticatedFrostReadSnapshot(database) { }
    }

    internal fun currentCommittedStateEpoch(): Long = committedStateEpoch

    internal fun currentAnchorIdForTest(): String? = anchorId

    private class ActiveMonotonicAdvanceContext(
        val holder: DatabaseSecretCipherHolder,
        var advanceRequested: Boolean = false,
        var verifiedScrubRequested: Boolean = false,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ActiveMonotonicAdvanceContext>
    }

    /**
     * Executes [block] inside an atomic SQLite transaction paired with a crash-safe `[N, N+1]`
     * monotonic state-epoch ratchet in platform key storage (AndroidKeyStore key-alias ratcheting,
     * iOS Keychain `ThisDeviceOnly` state, JVM authenticated epoch sidecar) to detect live
     * MLS / FROST state rollbacks (H3).
     *
     * Durability invariant: `SecureDeleteDriver` enforces `PRAGMA synchronous = FULL` on all
     * file-backed connections (overriding Room 3's WAL-mode `NORMAL` default) so the SQLite
     * `COMMIT` of `dbEpoch = N+1` is `fsync()`ed before `commitPlatformStateEpochAdvance(N+1)`
     * retires `N` in external platform storage. Without `FULL`, a sudden OS reboot after
     * `commitPlatformStateEpochAdvance` could lose `N+1` from the unsynced WAL while the
     * external anchor already persisted steady-state `N+1`.
     *
     * Lock ordering invariant: ALWAYS acquires SQLite writer connection BEFORE [stateEpochMutex]
     * so concurrent outside-tx and nested `@Transaction` callers can never AB-BA deadlock.
     * Re-entrant calls on the same coroutine/holder piggyback on the active transaction/lock.
     */
    suspend fun <T> withMonotonicStateAdvance(
        database: GizaDatabase,
        shouldAdvance: (T) -> Boolean = { true },
        requireVerifiedScrubBeforeFinalize: Boolean = false,
        allowDeferredScrubInOuterTx: Boolean = false,
        block: suspend () -> T,
    ): T {
        val activeNested = coroutineContext[ActiveMonotonicAdvanceContext]
        if (activeNested != null && activeNested.holder === this) {
            if (requireVerifiedScrubBeforeFinalize && !allowDeferredScrubInOuterTx) {
                throw DatabaseSecretKeyException(
                    "Verified WAL+VACUUM scrub cannot execute inside a nested monotonic state advance",
                )
            }
            val out = block()
            val nestedAdvanced = shouldAdvance(out)
            if (nestedAdvanced) {
                activeNested.advanceRequested = true
            }
            if (requireVerifiedScrubBeforeFinalize && (nestedAdvanced || activeNested.advanceRequested)) {
                activeNested.verifiedScrubRequested = true
            }
            return out
        }

        val activeCipher = ensureReady(database)
        val isPersistent = keySource is DatabaseSecretKeySource.PlatformKeyStore
        val currentAnchorId = anchorId
            ?: throw DatabaseSecretKeyException("Database state epoch anchor is not initialized")
        return database.useWriterConnection { transactor ->
            val insideOuterTx = transactor.inTransaction()
            if (insideOuterTx && requireVerifiedScrubBeforeFinalize && !allowDeferredScrubInOuterTx) {
                throw DatabaseSecretKeyException(
                    "Verified WAL+VACUUM scrub cannot execute inside an enclosing database transaction",
                )
            }
            stateEpochMutex.withLock {
                if (committedStateEpoch < PlatformStateEpochSnapshot.INITIAL_EPOCH) {
                    throw DatabaseStateRollbackException("Database monotonic state epoch is not initialized")
                }
                val advanceCtx = ActiveMonotonicAdvanceContext(this)
                if (!isPersistent) {
                    if (!insideOuterTx && ephemeralStagedFrostDigestHex != null) {
                        val reconciledHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                        if (reconciledHex == ephemeralStagedFrostDigestHex) {
                            ephemeralCommittedFrostDigestHex = reconciledHex
                        } else if (reconciledHex != ephemeralCommittedFrostDigestHex) {
                            throw DatabaseStateRollbackException(
                                "Ephemeral FROST state digest diverged during deferred flush",
                            )
                        }
                        ephemeralStagedFrostDigestHex = null
                    }
                    val out = if (insideOuterTx) {
                        val preHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                        val expectedCommitted = ephemeralCommittedFrostDigestHex
                        val expectedStaged = ephemeralStagedFrostDigestHex
                        if (preHex != expectedCommitted && (expectedStaged == null || preHex != expectedStaged)) {
                            throw DatabaseStateRollbackException(
                                "FROST signing session state replay or unauthenticated mutation detected inside transaction",
                            )
                        }
                        val res = withContext(advanceCtx) { block() }
                        val postHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                        ephemeralStagedFrostDigestHex = postHex
                        if (shouldAdvance(res) || advanceCtx.advanceRequested) {
                            committedStateEpoch += 1L
                        }
                        res
                    } else {
                        var committedPostHex: String? = null
                        try {
                            val res = transactor.immediateTransaction {
                                val preHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                                if (preHex != ephemeralCommittedFrostDigestHex) {
                                    throw DatabaseStateRollbackException(
                                        "FROST signing session state replay or unauthenticated mutation detected",
                                    )
                                }
                                val innerRes = withContext(advanceCtx) { block() }
                                val postHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                                ephemeralStagedFrostDigestHex = postHex
                                committedPostHex = postHex
                                innerRes
                            }
                            val finalPostHex = committedPostHex ?: ephemeralCommittedFrostDigestHex
                            ephemeralCommittedFrostDigestHex = finalPostHex
                            ephemeralStagedFrostDigestHex = null
                            val advanceEpoch = shouldAdvance(res) || advanceCtx.advanceRequested
                            if (advanceEpoch) {
                                committedStateEpoch += 1L
                            }
                            if (advanceEpoch && (requireVerifiedScrubBeforeFinalize || advanceCtx.verifiedScrubRequested)) {
                                verifyWalTruncateAndVacuumUnderWriterLock(transactor)
                            }
                            res
                        } catch (err: Throwable) {
                            ephemeralStagedFrostDigestHex = null
                            throw err
                        }
                    }
                    return@withLock out
                }

                val persistentSource = keySource
                if (!insideOuterTx) {
                    coroutineContext.ensureActive()
                    withContext(NonCancellable) {
                        flushPendingStateEpochCommitUnderWriterLock(
                            database = database,
                            transactor = transactor,
                            activeCipher = activeCipher,
                            currentAnchorId = currentAnchorId,
                        )
                    }
                }
                val baseEpoch = committedStateEpoch
                val targetEpoch = baseEpoch + 1L

                if (insideOuterTx) {
                    if (pendingFlushFailure) {
                        throw DatabaseStateRollbackException(
                            "Refusing nested transaction write while prior monotonic state-epoch finalization failed",
                        )
                    }
                    val dbRow = database.databaseStateEpochDao().get()
                        ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row missing inside transaction")
                    val preDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
                    if (!DatabaseStateEpochAuth.verifyMac(activeCipher, currentAnchorId, dbRow.epoch, preDigest, dbRow.stateMac)) {
                        throw DatabaseStateRollbackException("DatabaseStateEpoch MAC verification failed inside transaction")
                    }
                    val allowExistingTarget = stagedStateEpoch == targetEpoch
                    if (dbRow.epoch != baseEpoch && !(allowExistingTarget && dbRow.epoch == targetEpoch)) {
                        throw DatabaseStateRollbackException(
                            "Live database state epoch mismatch inside transaction: dbEpoch=${dbRow.epoch}, expected=$baseEpoch" +
                                if (allowExistingTarget) "..$targetEpoch" else "",
                        )
                    }
                    val out = withContext(advanceCtx) { block() }
                    val postDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
                    val frostChanged = !postDigest.contentEquals(preDigest)
                    val advanceEpoch = shouldAdvance(out) || advanceCtx.advanceRequested
                    coroutineContext.ensureActive()
                    withContext(NonCancellable) {
                        if (advanceEpoch) {
                            // Stage [baseEpoch, targetEpoch] in platform storage ONLY after block()
                            // succeeds and requests an advance, immediately before writing targetEpoch
                            // into SQLite so no-ops and pre-write failures never leave a pending epoch.
                            if (requireVerifiedScrubBeforeFinalize || advanceCtx.verifiedScrubRequested) {
                                pendingVerifiedScrubAndVacuumBeforeFinalize = true
                            }
                            if (stagedStateEpoch != targetEpoch) {
                                beginPlatformStateEpochAdvance(
                                    anchorId = currentAnchorId,
                                    committedEpoch = baseEpoch,
                                    nextEpoch = targetEpoch,
                                    dir = persistentSource.directory,
                                    keyName = persistentSource.keyName,
                                )
                                stagedStateEpoch = targetEpoch
                            }
                            if (dbRow.epoch != targetEpoch || frostChanged) {
                                val nextMac = DatabaseStateEpochAuth.computeMac(
                                    activeCipher,
                                    currentAnchorId,
                                    targetEpoch,
                                    postDigest,
                                )
                                database.databaseStateEpochDao().upsert(
                                    DatabaseStateEpoch(
                                        id = DatabaseStateEpoch.SINGLETON_ID,
                                        epoch = targetEpoch,
                                        stateMac = nextMac,
                                    ),
                                )
                            }
                        } else if (frostChanged) {
                            val resealedMac = DatabaseStateEpochAuth.computeMac(
                                activeCipher,
                                currentAnchorId,
                                dbRow.epoch,
                                postDigest,
                            )
                            database.databaseStateEpochDao().upsert(
                                DatabaseStateEpoch(
                                    id = DatabaseStateEpoch.SINGLETON_ID,
                                    epoch = dbRow.epoch,
                                    stateMac = resealedMac,
                                ),
                            )
                        }
                    }
                    return@withLock out
                }

                coroutineContext.ensureActive()
                val out = withContext(NonCancellable) {
                    var shouldFinalizeEpoch = false
                    val txOut = transactor.immediateTransaction {
                        val dbRow = database.databaseStateEpochDao().get()
                            ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row missing during state advance")
                        val preDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
                        if (!DatabaseStateEpochAuth.verifyMac(activeCipher, currentAnchorId, dbRow.epoch, preDigest, dbRow.stateMac)) {
                            throw DatabaseStateRollbackException("DatabaseStateEpoch MAC verification failed during state advance")
                        }
                        if (dbRow.epoch != baseEpoch) {
                            throw DatabaseStateRollbackException(
                                "Live database state epoch mismatch: dbEpoch=${dbRow.epoch}, expected=$baseEpoch",
                            )
                        }
                        val result = withContext(advanceCtx) { block() }
                        val postDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
                        val frostChanged = !postDigest.contentEquals(preDigest)
                        val advanceEpoch = shouldAdvance(result) || advanceCtx.advanceRequested
                        if (advanceEpoch) {
                            // Stage [baseEpoch, targetEpoch] in platform storage ONLY after block()
                            // succeeds and immediately before writing DatabaseStateEpoch + SQLite COMMIT,
                            // minimizing the ambiguous crash window and preventing no-op/exception churn.
                            if (stagedStateEpoch != targetEpoch) {
                                beginPlatformStateEpochAdvance(
                                    anchorId = currentAnchorId,
                                    committedEpoch = baseEpoch,
                                    nextEpoch = targetEpoch,
                                    dir = persistentSource.directory,
                                    keyName = persistentSource.keyName,
                                )
                                stagedStateEpoch = targetEpoch
                            }
                            val nextMac = DatabaseStateEpochAuth.computeMac(
                                activeCipher,
                                currentAnchorId,
                                targetEpoch,
                                postDigest,
                            )
                            database.databaseStateEpochDao().upsert(
                                DatabaseStateEpoch(
                                    id = DatabaseStateEpoch.SINGLETON_ID,
                                    epoch = targetEpoch,
                                    stateMac = nextMac,
                                ),
                            )
                            shouldFinalizeEpoch = true
                        } else if (frostChanged) {
                            val resealedMac = DatabaseStateEpochAuth.computeMac(
                                activeCipher,
                                currentAnchorId,
                                baseEpoch,
                                postDigest,
                            )
                            database.databaseStateEpochDao().upsert(
                                DatabaseStateEpoch(
                                    id = DatabaseStateEpoch.SINGLETON_ID,
                                    epoch = baseEpoch,
                                    stateMac = resealedMac,
                                ),
                            )
                        }
                        result
                    }
                    // Only reached after SQLite COMMIT succeeded without throwing.
                    if (shouldFinalizeEpoch && (requireVerifiedScrubBeforeFinalize || advanceCtx.verifiedScrubRequested)) {
                        // Keep platform in pending [C, C+1] (do NOT retire C) until verified WAL
                        // truncation + VACUUM + WAL truncation complete. If an active reader blocks
                        // truncation or the process crashes here, platform stays [C, C+1] with
                        // dbEpoch == C+1 so both in-process retries and cold reopen (`verifyOrInitializeOnOpen`)
                        // enforce verified WAL+VACUUM scrubbing before retiring C (M13 / Kimi-P1 #1).
                        pendingVerifiedScrubAndVacuumBeforeFinalize = true
                        try {
                            verifyWalTruncateAndVacuumUnderWriterLock(transactor)
                            pendingVerifiedScrubAndVacuumBeforeFinalize = false
                        } catch (err: Throwable) {
                            pendingFlushFailure = true
                            throw err
                        }
                    }
                    if (shouldFinalizeEpoch) {
                        finalizePlatformEpochLocked(
                            persistentSource = persistentSource,
                            currentAnchorId = currentAnchorId,
                            targetEpoch = targetEpoch,
                        )
                    }
                    txOut
                }
                coroutineContext.ensureActive()
                out
            }
        }
    }

    /**
     * Runs `PRAGMA wal_checkpoint(TRUNCATE)` -> `VACUUM` -> `PRAGMA wal_checkpoint(TRUNCATE)` on
     * [transactor] with bounded retries for transient concurrent-reader contention, throwing
     * [DatabaseSecretKeyException] if un-truncated WAL frames remain or `VACUUM` is blocked.
     */
    private suspend fun verifyWalTruncateAndVacuumUnderWriterLock(
        transactor: androidx.room3.Transactor,
        maxAttempts: Int = 5,
    ) {
        suspend fun checkpointTruncateVerified(phase: String) {
            val attempts = maxAttempts.coerceAtLeast(1)
            for (attempt in 1..attempts) {
                val truncated = transactor.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement ->
                    if (!statement.step()) {
                        false
                    } else {
                        val busy = statement.getLong(0)
                        val logFrames = statement.getLong(1)
                        val checkpointedFrames = statement.getLong(2)
                        busy == 0L && logFrames <= 0L && checkpointedFrames <= 0L
                    }
                }
                if (truncated) return
                if (attempt < attempts) {
                    kotlinx.coroutines.delay(25L * attempt)
                }
            }
            throw DatabaseSecretKeyException(
                "Unable to guarantee WAL scrub during wipeData: wal_checkpoint(TRUNCATE) remained busy $phase",
            )
        }

        checkpointTruncateVerified("before VACUUM")
        try {
            transactor.usePrepared("VACUUM") { it.step() }
        } catch (err: Throwable) {
            throw DatabaseSecretKeyException(
                "Unable to guarantee database page compaction during wipeData: VACUUM failed (${err.message})",
                err,
            )
        }
        checkpointTruncateVerified("after VACUUM")
    }

    /**
     * Common fail-latched platform epoch finalizer shared by both direct outside-transaction
     * commits and deferred outer-`@Transaction` flushes. Sets [pendingFlushFailure] on ANY
     * platform-commit failure (preventing any subsequent nested write from reusing the same epoch)
     * and clears it ONLY after [commitPlatformStateEpochAdvance] succeeds.
     */
    private fun finalizePlatformEpochLocked(
        persistentSource: DatabaseSecretKeySource.PlatformKeyStore,
        currentAnchorId: String,
        targetEpoch: Long,
    ) {
        try {
            beforePlatformEpochCommitForTest?.invoke(targetEpoch)
            commitPlatformStateEpochAdvance(
                anchorId = currentAnchorId,
                committedEpoch = targetEpoch,
                dir = persistentSource.directory,
                keyName = persistentSource.keyName,
            )
            committedStateEpoch = targetEpoch
            stagedStateEpoch = null
            pendingFlushFailure = false
        } catch (err: Throwable) {
            pendingFlushFailure = true
            throw err
        }
    }

    /**
     * Finalizes any platform monotonic epoch that was deferred because the caller was executing
     * inside an enclosing Room `@Transaction` (e.g., `NostrDao.storeNostrEvent`,
     * `NostrDao.reopenGiftWrap`).
     *
     * - If the outer transaction committed (`dbEpoch == staged`), retires `N` in platform storage
     *   and returns `true`.
     * - If the outer transaction threw and rolled back in this live process (`dbEpoch == N`),
     *   commits a pure metadata epoch bump `N -> N+1` in SQLite and retires `N` in platform
     *   storage so hardware state never decrements, pre-rollback snapshots at `N` are permanently
     *   invalidated, and the database is never left in an ambiguous `[N, N+1]` state on disk;
     *   returns `false` to indicate the outer transaction rolled back.
     */
    suspend fun flushPendingStateEpochCommit(database: GizaDatabase): Boolean = withContext(NonCancellable) {
        if (keySource !is DatabaseSecretKeySource.PlatformKeyStore) {
            if (ephemeralStagedFrostDigestHex == null) return@withContext true
            ensureReady(database)
            return@withContext database.useWriterConnection { transactor ->
                if (transactor.inTransaction()) return@useWriterConnection false
                stateEpochMutex.withLock {
                    val stagedHex = ephemeralStagedFrostDigestHex ?: return@withLock true
                    val actualHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(transactor)
                    return@withLock when (actualHex) {
                        stagedHex -> {
                            ephemeralCommittedFrostDigestHex = stagedHex
                            ephemeralStagedFrostDigestHex = null
                            true
                        }
                        ephemeralCommittedFrostDigestHex -> {
                            ephemeralStagedFrostDigestHex = null
                            false
                        }
                        else -> {
                            throw DatabaseStateRollbackException(
                                "Ephemeral FROST state digest diverged during deferred flush",
                            )
                        }
                    }
                }
            }
        }
        if (stagedStateEpoch == null) return@withContext true
        val activeCipher = ensureReady(database)
        val currentAnchorId = anchorId ?: return@withContext false
        database.useWriterConnection { transactor ->
            if (transactor.inTransaction()) return@useWriterConnection false
            stateEpochMutex.withLock {
                flushPendingStateEpochCommitUnderWriterLock(
                    database = database,
                    transactor = transactor,
                    activeCipher = activeCipher,
                    currentAnchorId = currentAnchorId,
                )
            }
        }
    }

    private suspend fun flushPendingStateEpochCommitUnderWriterLock(
        database: GizaDatabase,
        transactor: androidx.room3.Transactor,
        activeCipher: DatabaseSecretCipher,
        currentAnchorId: String,
    ): Boolean {
        val staged = stagedStateEpoch ?: return true
        val persistentSource = keySource as? DatabaseSecretKeySource.PlatformKeyStore ?: return true
        val dbRow = database.databaseStateEpochDao().get()
            ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row missing during deferred epoch flush")
        val currentDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
        if (!DatabaseStateEpochAuth.verifyMac(activeCipher, currentAnchorId, dbRow.epoch, currentDigest, dbRow.stateMac)) {
            throw DatabaseStateRollbackException("DatabaseStateEpoch MAC verification failed during deferred epoch flush")
        }
        return when (dbRow.epoch) {
            staged -> {
                if (pendingVerifiedScrubAndVacuumBeforeFinalize) {
                    try {
                        verifyWalTruncateAndVacuumUnderWriterLock(transactor)
                        pendingVerifiedScrubAndVacuumBeforeFinalize = false
                    } catch (err: Throwable) {
                        pendingFlushFailure = true
                        throw err
                    }
                }
                pendingVerifiedScrubAndVacuumBeforeFinalize = false
                finalizePlatformEpochLocked(
                    persistentSource = persistentSource,
                    currentAnchorId = currentAnchorId,
                    targetEpoch = staged,
                )
                true
            }
            committedStateEpoch -> {
                // Live-process outer-@Transaction rollback: SQLite cleanly rolled back to
                // committedStateEpoch while platform already staged [committedStateEpoch, staged].
                // Bump SQLite's metadata epoch strictly forward to `staged` and retire the old
                // platform epoch so cold reopen never sees an ambiguous [C, C+1] with dbEpoch=C.
                transactor.immediateTransaction {
                    val latest = database.databaseStateEpochDao().get()
                        ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row missing during rollback finalization")
                    val latestDigest = DatabaseStateEpochAuth.computeFrostStateDigest(transactor)
                    if (!DatabaseStateEpochAuth.verifyMac(activeCipher, currentAnchorId, latest.epoch, latestDigest, latest.stateMac)) {
                        throw DatabaseStateRollbackException("DatabaseStateEpoch MAC verification failed during rollback finalization")
                    }
                    if (latest.epoch != committedStateEpoch) {
                        throw DatabaseStateRollbackException(
                            "Live database state epoch diverged during rollback finalization: " +
                                "dbEpoch=${latest.epoch}, expected=$committedStateEpoch",
                        )
                    }
                    val nextMac = DatabaseStateEpochAuth.computeMac(activeCipher, currentAnchorId, staged, latestDigest)
                    database.databaseStateEpochDao().upsert(
                        DatabaseStateEpoch(
                            id = DatabaseStateEpoch.SINGLETON_ID,
                            epoch = staged,
                            stateMac = nextMac,
                        ),
                    )
                }
                pendingVerifiedScrubAndVacuumBeforeFinalize = false
                finalizePlatformEpochLocked(
                    persistentSource = persistentSource,
                    currentAnchorId = currentAnchorId,
                    targetEpoch = staged,
                )
                false
            }
            else -> {
                throw DatabaseStateRollbackException(
                    "Live database state epoch diverged during deferred flush: " +
                        "dbEpoch=${dbRow.epoch}, expected=$committedStateEpoch..$staged",
                )
            }
        }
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
                    val currentAnchorId = requireNotNull(anchorId) { "Ephemeral DEK missing anchor id" }
                    val currentStateEpochV2AnchorId = requireNotNull(stateEpochV2AnchorId) {
                        "Ephemeral DEK missing state-epoch v2 anchor id"
                    }
                    val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, activeCipher)
                    val migratedGroupDm = DatabaseSecretMigration.migrateGroupDmPlaintextRows(connection, activeCipher)
                    val backfilledFrost = DatabaseSecretMigration.backfillFrostSigningSessionAuth(connection, activeCipher)
                    if (migrated > 0 || migratedGroupDm > 0 || backfilledFrost > 0) {
                        logger.i(
                            "Encrypted $migrated legacy and $migratedGroupDm Group DM plaintext row(s); " +
                                "sealed $backfilledFrost FROST session(s) in ephemeral database",
                        )
                    }
                    DatabaseStateEpochAuth.verifyAllFrostSessionsRawOrThrow(connection, activeCipher)
                    DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
                    ephemeralCommittedFrostDigestHex = DatabaseStateEpochAuth.computeFrostStateDigestHex(connection)
                    ephemeralStagedFrostDigestHex = null
                    committedStateEpoch = DatabaseStateRollbackVerifier.verifyOrInitializeOnOpen(
                        connection = connection,
                        cipher = activeCipher,
                        anchorId = currentAnchorId,
                        stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                        keySource = keySource,
                    )
                    stagedStateEpoch = null
                    migrationState = DatabaseSecretMigrationState.COMPLETE_V2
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
                if (cipher == null || migrationState != DatabaseSecretMigrationState.COMPLETE_V2) {
                    val reloaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                    if (reloaded != null) {
                        try {
                            val reloadedAnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(reloaded.dek)
                            val reloadedV2AnchorId = DatabaseSecretKeyStore.computeV2MigrationAnchorId(reloaded.dek)
                            val reloadedStateEpochV2AnchorId =
                                DatabaseSecretKeyStore.computeStateEpochV2AnchorId(reloaded.dek)
                            val reloadedGroupDmSecretAnchorId =
                                DatabaseSecretKeyStore.computeGroupDmSecretMigrationAnchorId(reloaded.dek)
                            if (cipher == null) {
                                cipher = DatabaseSecretCipher(reloaded.dek)
                                anchorId = reloadedAnchorId
                                v2AnchorId = reloadedV2AnchorId
                                stateEpochV2AnchorId = reloadedStateEpochV2AnchorId
                                groupDmSecretAnchorId = reloadedGroupDmSecretAnchorId
                                migrationState = reloaded.migrationState
                                loadedFormatVersion = reloaded.formatVersion
                            } else {
                                if (reloadedAnchorId != anchorId) {
                                    throw DatabaseSecretKeyException(
                                        "Database key file changed unexpectedly while waiting for initialization lock",
                                    )
                                }
                                v2AnchorId = reloadedV2AnchorId
                                stateEpochV2AnchorId = reloadedStateEpochV2AnchorId
                                groupDmSecretAnchorId = reloadedGroupDmSecretAnchorId
                                migrationState = reloaded.migrationState
                                loadedFormatVersion = reloaded.formatVersion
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
                val activeCipher = requireCipher()
                val currentAnchorId = requireNotNull(anchorId) { "Loaded DEK missing migration anchor id" }
                val currentStateEpochV2AnchorId = requireNotNull(stateEpochV2AnchorId) {
                    "Loaded DEK missing state-epoch v2 anchor id"
                }
                lastAmbiguousRecoveryReport = null
                committedStateEpoch = try {
                    DatabaseStateRollbackVerifier.verifyOrInitializeOnOpen(
                        connection = connection,
                        cipher = activeCipher,
                        anchorId = currentAnchorId,
                        stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                        keySource = source,
                    )
                } catch (err: DatabaseStateRollbackException) {
                    if (!err.isAmbiguousPendingRecovery) throw err
                    // Exact authenticated [C, C+1] + dbEpoch == C state: run bounded conservative
                    // quarantine (wiping live FROST nonces / failing in-flight signing sessions,
                    // quarantining live MLS room states so pre-removal epochs can never be reopened,
                    // clearing non-COMPLETE Confederation secrets, scrubbing disk, and retiring C)
                    // so honest pre-commit crashes recover without bricking while zero one-time
                    // secrets or removed-member epoch keys can ever be reused.
                    val report = DatabaseStateRollbackRecovery.recoverAmbiguousPendingEpoch(connection, source)
                    lastAmbiguousRecoveryReport = report
                    logger.w(
                        "Recovered ambiguous pending state epoch ${report.previousEpoch} -> ${report.recoveredEpoch}: " +
                            "abortedFrostSessions=${report.abortedFrostSessions}, " +
                            "wipedFrostNonces=${report.wipedFrostNonces}, " +
                            "quarantinedMlsRooms=${report.quarantinedMlsRooms}, " +
                            "clearedSenderRatchets=${report.clearedSenderRatchets}, " +
                            "clearedRetainedEpochSecrets=${report.clearedRetainedEpochSecrets}, " +
                            "clearedPublishObligations=${report.clearedPublishObligations}, " +
                            "clearedConfederationCeremonies=${report.clearedConfederationCeremonies}",
                    )
                    DatabaseStateRollbackVerifier.verifyOrInitializeOnOpen(
                        connection = connection,
                        cipher = activeCipher,
                        anchorId = currentAnchorId,
                        stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                        keySource = source,
                    )
                }
                upgradeGroupDmSecretsAfterStateVerification(connection, source)
                stagedStateEpoch = null
                pendingFlushFailure = false
                pendingVerifiedScrubAndVacuumBeforeFinalize = false
                initialized = true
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
            val currentV2AnchorId = requireNotNull(v2AnchorId) { "Loaded DEK missing v2 migration anchor id" }
            val currentStateEpochV2AnchorId = requireNotNull(stateEpochV2AnchorId) {
                "Loaded DEK missing state-epoch v2 anchor id"
            }
            if (migrationState == DatabaseSecretMigrationState.COMPLETE_V2) {
                // Always verify encrypted envelopes on COMPLETE_V2 reopen (H4).
                DatabaseSecretMigration.validateNoMalformedEncryptedRows(connection)
                val appId = DatabaseSecretMigration.readApplicationId(connection)
                if (appId == DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1) {
                    throw DatabaseSecretDecryptionException(
                        "Downgraded SQLite application_id (GZE1) detected in v2 encryption-complete database",
                    )
                }
                if (DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection)) {
                    throw DatabaseSecretDecryptionException(
                        "Unexpected plaintext secret row detected in encryption-complete database",
                    )
                }
                if (DatabaseSecretMigration.hasAnyUnauthenticatedFrostSigningSession(connection)) {
                    throw DatabaseSecretDecryptionException(
                        "Unauthenticated FROST signing session detected in encryption-complete database",
                    )
                }
                if (!DatabaseSecretMigration.isV2OrLaterApplicationId(appId)) {
                    DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
                }
                if (!isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)) {
                    recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                }
                if (!isMigrationCompleteAnchored(currentV2AnchorId, source.directory, source.keyName)) {
                    recordMigrationCompleteAnchor(currentV2AnchorId, source.directory, source.keyName)
                }
                if (loadedFormatVersion == DatabaseSecretKeyStore.VERSION_V1.toInt()) {
                    val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                        ?: throw DatabaseSecretKeyException("Database key file vanished during v2 upgrade")
                    try {
                        DatabaseSecretKeyStore.write(
                            dir = source.directory,
                            dek = loaded.dek,
                            migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                            keyName = source.keyName,
                        )
                        loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
                    } finally {
                        loaded.dek.fill(0)
                    }
                }
                return
            }

            if (migrationState == DatabaseSecretMigrationState.COMPLETE) {
                // Always verify encrypted envelopes on legacy COMPLETE reopen (H4).
                DatabaseSecretMigration.validateNoMalformedEncryptedRows(connection)
                val v2Anchored = isMigrationCompleteAnchored(currentV2AnchorId, source.directory, source.keyName)
                val appId = DatabaseSecretMigration.readApplicationId(connection)
                val hasPlaintext = DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection)
                val hasUnauthFrost = DatabaseSecretMigration.hasAnyUnauthenticatedFrostSigningSession(connection)

                // Authenticated persistent v2 completion check: once v2 upgrade has been anchored
                // in platform KeyStore / Keychain, NEVER re-enter compatibility migration or FROST
                // MAC backfill. Only the exact coherent interrupted-seal crash shape (GZE2 already
                // stamped, zero plaintext rows, zero unauthenticated FROST sessions, crash between
                // recording v2 anchor and sealing COMPLETE_V2) may finish sealing COMPLETE_V2.
                if (v2Anchored) {
                    if (!DatabaseSecretMigration.isV2OrLaterApplicationId(appId) || hasPlaintext || hasUnauthFrost) {
                        throw DatabaseSecretKeyException(
                            "Refusing downgraded v1 COMPLETE key state: v2 security upgrade already anchored",
                        )
                    }
                    val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                        ?: throw DatabaseSecretKeyException("Database key file vanished during v2 seal recovery")
                    try {
                        DatabaseSecretKeyStore.write(
                            dir = source.directory,
                            dek = loaded.dek,
                            migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                            keyName = source.keyName,
                        )
                    } finally {
                        loaded.dek.fill(0)
                    }
                    if (!isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)) {
                        recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                    }
                    migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                    loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
                    return
                }

                if (DatabaseSecretMigration.isV2OrLaterApplicationId(appId)) {
                    // DB was already stamped GZE2 before crashing prior to recording v2 anchor /
                    // sealing COMPLETE_V2: require zero plaintext and zero unauthenticated FROST rows
                    // and NEVER re-run backfill.
                    if (hasPlaintext) {
                        throw DatabaseSecretDecryptionException(
                            "Unexpected plaintext secret row detected in encryption-complete database",
                        )
                    }
                    if (hasUnauthFrost) {
                        throw DatabaseSecretDecryptionException(
                            "Unauthenticated FROST signing session detected in encryption-complete database",
                        )
                    }
                } else {
                    // One-time v56 (COMPLETE / GZE1) -> v57 (COMPLETE_V2 / GZE2) security upgrade:
                    // 1. Fail closed if any v56-encrypted column contains unexpected plaintext (H4).
                    if (DatabaseSecretMigration.hasAnyPlaintextSecretRowExcludingCommitFramedBytes(connection)) {
                        throw DatabaseSecretDecryptionException(
                            "Unexpected plaintext secret row detected in encryption-complete database",
                        )
                    }
                    // 2. Verify DEK matches existing encrypted rows before migrating or backfilling.
                    DatabaseSecretMigration.verifyCipherMatchesExistingEncryptedRow(connection, existingCipher)
                    // 3. Encrypt any legacy plaintext MarmotCommitResult.framedCommitBytes (H5)
                    //    and seal/wipe FrostSigningSession clear-field MACs + consumed nonces (H2).
                    val migratedFramed = DatabaseSecretMigration.migrateLegacyFramedCommitBytesOnly(
                        connection,
                        existingCipher,
                    )
                    val backfilledFrost = DatabaseSecretMigration.backfillFrostSigningSessionAuth(
                        connection,
                        existingCipher,
                    )
                    reconcileStateEpochAfterOneTimeFrostBackfill(
                        connection = connection,
                        cipher = existingCipher,
                        anchorId = currentAnchorId,
                        stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                        source = source,
                        backfilledFrost = backfilledFrost,
                    )
                    scrubAfterMigration(connection)
                    if (migratedFramed > 0 || backfilledFrost > 0) {
                        logger.i(
                            "Completed v57 security upgrade: encrypted $migratedFramed legacy framedCommitBytes row(s) " +
                                "and authenticated $backfilledFrost FROST signing session(s)",
                        )
                    }
                    if (appId != DatabaseSecretMigration.COMPLETE_APPLICATION_ID) {
                        DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
                    }
                }
                // Record v1 & v2 platform anchors FIRST before writing COMPLETE_V2 so even a crash
                // immediately after sealing cannot leave v2 unanchored against COMPLETE(v1) + GZE1 rollback.
                if (!isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)) {
                    recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                }
                recordMigrationCompleteAnchor(currentV2AnchorId, source.directory, source.keyName)
                val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                    ?: throw DatabaseSecretKeyException("Database key file vanished during v2 upgrade")
                try {
                    DatabaseSecretKeyStore.write(
                        dir = source.directory,
                        dek = loaded.dek,
                        migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                        keyName = source.keyName,
                    )
                } finally {
                    loaded.dek.fill(0)
                }
                migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
                return
            }

            // Resume an interrupted legacy upgrade whose DEK was persisted with PENDING state.
            val hasPlaintextExcludingFramed =
                DatabaseSecretMigration.hasAnyPlaintextSecretRowExcludingCommitFramedBytes(connection)
            val hasPlaintextFramed = DatabaseSecretMigration.hasAnyPlaintextCommitFramedBytes(connection)
            val hasPlaintext = hasPlaintextExcludingFramed || hasPlaintextFramed
            val hasUnauthFrost = DatabaseSecretMigration.hasAnyUnauthenticatedFrostSigningSession(connection)
            val hasEncrypted = DatabaseSecretMigration.hasAnyEncryptedSecretRow(connection)
            val appId = DatabaseSecretMigration.readApplicationId(connection)
            val v1Anchored = isMigrationCompleteAnchored(currentAnchorId, source.directory, source.keyName)
            val v2Anchored = isMigrationCompleteAnchored(currentV2AnchorId, source.directory, source.keyName)
            val isV2Completed = DatabaseSecretMigration.isV2OrLaterApplicationId(appId) || v2Anchored
            val isV1OnlyCompleted = !isV2Completed &&
                (appId == DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1 || v1Anchored)

            DatabaseSecretMigration.validateNoMalformedEncryptedRows(connection)

            if (isV2Completed) {
                // Once v2 (GZE2 or v2 platform anchor) has ever completed, NEVER run plaintext
                // migration or FROST MAC backfill under a PENDING key file. Reject any plaintext
                // or unauthenticated FROST session (including tampered FROST rows with stateAuthMac = NULL
                // and zero plaintext injection).
                if (hasPlaintext || hasUnauthFrost || !DatabaseSecretMigration.isV2OrLaterApplicationId(appId)) {
                    throw DatabaseSecretKeyException(
                        "Refusing PENDING replay against v2-completed database: unexpected plaintext, " +
                            "unauthenticated FROST session, or downgraded application_id",
                    )
                }
                if (hasEncrypted) {
                    DatabaseSecretMigration.verifyCipherMatchesExistingEncryptedRow(connection, existingCipher)
                }
                scrubAfterMigration(connection)
                if (!v1Anchored) {
                    recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                }
                if (!v2Anchored) {
                    recordMigrationCompleteAnchor(currentV2AnchorId, source.directory, source.keyName)
                }
                val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                    ?: throw DatabaseSecretKeyException("Database key file vanished during migration seal recovery")
                try {
                    DatabaseSecretKeyStore.write(
                        dir = source.directory,
                        dek = loaded.dek,
                        migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                        keyName = source.keyName,
                    )
                } finally {
                    loaded.dek.fill(0)
                }
                migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
                return
            }

            if (isV1OnlyCompleted) {
                // Legitimate interrupted base-v56 crash after stamping GZE1 and/or recording the v1
                // platform anchor, before sealing aux-db-dek.enc to COMPLETE: base v56 already
                // encrypted all v56 columns, so any plaintext outside MarmotCommitResult.framedCommitBytes
                // is an injection/replay and must fail closed. Verify DEK matches existing encrypted
                // rows before upgrading framedCommitBytes / FROST MACs into COMPLETE_V2.
                if (hasPlaintextExcludingFramed) {
                    throw DatabaseSecretKeyException(
                        "Refusing to migrate plaintext rows under PENDING key state: database or platform " +
                            "anchor already indicates prior v56 encryption completion",
                    )
                }
                if (hasEncrypted) {
                    DatabaseSecretMigration.verifyCipherMatchesExistingEncryptedRow(connection, existingCipher)
                }
                val migratedFramed = if (hasPlaintextFramed) {
                    DatabaseSecretMigration.migrateLegacyFramedCommitBytesOnly(connection, existingCipher)
                } else {
                    0
                }
                val backfilledFrost = DatabaseSecretMigration.backfillFrostSigningSessionAuth(connection, existingCipher)
                reconcileStateEpochAfterOneTimeFrostBackfill(
                    connection = connection,
                    cipher = existingCipher,
                    anchorId = currentAnchorId,
                    stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                    source = source,
                    backfilledFrost = backfilledFrost,
                )
                scrubAfterMigration(connection)
                if (migratedFramed > 0) {
                    logger.i("Completed resumed v56->v57 migration for $migratedFramed legacy framedCommitBytes row(s)")
                }
                DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
                if (!v1Anchored) {
                    recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
                }
                recordMigrationCompleteAnchor(currentV2AnchorId, source.directory, source.keyName)
                val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                    ?: throw DatabaseSecretKeyException("Database key file vanished during migration")
                try {
                    DatabaseSecretKeyStore.write(
                        dir = source.directory,
                        dek = loaded.dek,
                        migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                        keyName = source.keyName,
                    )
                } finally {
                    loaded.dek.fill(0)
                }
                migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
                return
            }

            // Pre-marker PENDING resume (appId == 0, no v1 or v2 anchor):
            // A single-transaction legacy migration can never leave a mix of encrypted and plaintext
            // rows across v56-encrypted columns. The sole legitimate mixed shape is a base-v56 crash
            // right after COMMIT (leaving only newly-added v57 framedCommitBytes in plaintext).
            if (hasPlaintextExcludingFramed && hasEncrypted) {
                throw DatabaseSecretKeyException(
                    "Refusing to migrate mixed plaintext/encrypted rows under PENDING key state",
                )
            }
            if (hasEncrypted) {
                DatabaseSecretMigration.verifyCipherMatchesExistingEncryptedRow(connection, existingCipher)
            }
            val migrated = when {
                hasPlaintextExcludingFramed ->
                    DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, existingCipher)
                hasPlaintextFramed ->
                    DatabaseSecretMigration.migrateLegacyFramedCommitBytesOnly(connection, existingCipher)
                else -> 0
            }
            val backfilledFrost = DatabaseSecretMigration.backfillFrostSigningSessionAuth(connection, existingCipher)
            reconcileStateEpochAfterOneTimeFrostBackfill(
                connection = connection,
                cipher = existingCipher,
                anchorId = currentAnchorId,
                stateEpochV2AnchorId = currentStateEpochV2AnchorId,
                source = source,
                backfilledFrost = backfilledFrost,
            )
            // Always run verified scrub before sealing COMPLETE_V2 even if migrated == 0 (covers a
            // prior crash after COMMIT and before VACUUM / WAL truncation / COMPLETE sealing).
            scrubAfterMigration(connection)
            if (migrated > 0) {
                logger.i("Completed resumed at-rest encryption migration for $migrated row(s)")
            }

            DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
            recordMigrationCompleteAnchor(currentAnchorId, source.directory, source.keyName)
            recordMigrationCompleteAnchor(currentV2AnchorId, source.directory, source.keyName)

            // Reload DEK bytes from the authenticated PENDING file to re-seal as COMPLETE_V2.
            val loaded = DatabaseSecretKeyStore.loadExisting(source.directory, source.keyName)
                ?: throw DatabaseSecretKeyException("Database key file vanished during migration")
            try {
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = loaded.dek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                    keyName = source.keyName,
                )
            } finally {
                loaded.dek.fill(0)
            }
            migrationState = DatabaseSecretMigrationState.COMPLETE_V2
            loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
            return
        }

        // aux-db-dek.enc does NOT exist yet. Refuse to generate a fresh DEK if the database
        // already contains any encrypted-like secret row (including truncated/corrupt/future-version
        // envelopes) or is already stamped with a post-migration application_id.
        val missingKeyAppId = DatabaseSecretMigration.readApplicationId(connection)
        if (
            DatabaseSecretMigration.hasAnyEncryptedSecretRow(connection) ||
            DatabaseSecretMigration.hasAnyEncryptedGroupDmSecretRow(connection) ||
            missingKeyAppId == DatabaseSecretMigration.COMPLETE_APPLICATION_ID ||
            missingKeyAppId == DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V2 ||
            missingKeyAppId == DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V1
        ) {
            throw DatabaseSecretKeyException(
                "Database contains encrypted secrets or is marked encryption-complete, but " +
                    "${DatabaseSecretKeyStore.FILE_NAME} is missing; refusing to generate a replacement key",
            )
        }

        val hasLegacyPlaintext = DatabaseSecretMigration.hasAnyPlaintextSecretRow(connection) ||
            DatabaseSecretMigration.hasAnyUnauthenticatedFrostSigningSession(connection)
        val freshDek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
        try {
            val freshAnchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(freshDek)
            val freshV2AnchorId = DatabaseSecretKeyStore.computeV2MigrationAnchorId(freshDek)
            val freshStateEpochV2AnchorId = DatabaseSecretKeyStore.computeStateEpochV2AnchorId(freshDek)
            val freshGroupDmSecretAnchorId = DatabaseSecretKeyStore.computeGroupDmSecretMigrationAnchorId(freshDek)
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
                v2AnchorId = freshV2AnchorId
                stateEpochV2AnchorId = freshStateEpochV2AnchorId
                groupDmSecretAnchorId = freshGroupDmSecretAnchorId
                migrationState = DatabaseSecretMigrationState.PENDING
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()

                val migrated = DatabaseSecretMigration.migrateLegacyPlaintextRows(connection, freshCipher)
                val backfilledFrost = DatabaseSecretMigration.backfillFrostSigningSessionAuth(connection, freshCipher)
                reconcileStateEpochAfterOneTimeFrostBackfill(
                    connection = connection,
                    cipher = freshCipher,
                    anchorId = freshAnchorId,
                    stateEpochV2AnchorId = freshStateEpochV2AnchorId,
                    source = source,
                    backfilledFrost = backfilledFrost,
                )
                scrubAfterMigration(connection)
                if (migrated > 0) {
                    logger.i("Migrated $migrated legacy plaintext secret row(s) to at-rest encryption")
                }

                DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
                recordMigrationCompleteAnchor(freshAnchorId, source.directory, source.keyName)
                recordMigrationCompleteAnchor(freshV2AnchorId, source.directory, source.keyName)

                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                    keyName = source.keyName,
                )
                migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
            } else {
                // Either a fresh install OR an existing legacy DB whose last secret row was
                // previously deleted (potentially leaving plaintext bytes in SQLite free pages or
                // WAL). Scrub & verify WAL truncation BEFORE sealing COMPLETE_V2 so residual legacy
                // bytes can never survive upgrade.
                scrubAfterMigration(connection)
                DatabaseSecretKeyStore.write(
                    dir = source.directory,
                    dek = freshDek,
                    migrationState = DatabaseSecretMigrationState.COMPLETE_V2,
                    keyName = source.keyName,
                )
                DatabaseSecretMigration.stampV2CompleteApplicationId(connection)
                recordMigrationCompleteAnchor(freshAnchorId, source.directory, source.keyName)
                recordMigrationCompleteAnchor(freshV2AnchorId, source.directory, source.keyName)
                cipher = freshCipher
                anchorId = freshAnchorId
                v2AnchorId = freshV2AnchorId
                stateEpochV2AnchorId = freshStateEpochV2AnchorId
                groupDmSecretAnchorId = freshGroupDmSecretAnchorId
                migrationState = DatabaseSecretMigrationState.COMPLETE_V2
                loadedFormatVersion = DatabaseSecretKeyStore.VERSION_V2.toInt()
            }
        } catch (err: Throwable) {
            if (!initialized) {
                cipher?.destroy()
                cipher = null
                anchorId = null
                v2AnchorId = null
                stateEpochV2AnchorId = null
                groupDmSecretAnchorId = null
            }
            throw err
        } finally {
            freshDek.fill(0)
        }
    }

    /** Explicit GZE2 -> GZE3 generation, run only after DEK and monotonic state are authenticated. */
    private fun upgradeGroupDmSecretsAfterStateVerification(
        connection: SQLiteConnection,
        source: DatabaseSecretKeySource.PlatformKeyStore,
    ) {
        val activeCipher = requireCipher()
        val currentGroupAnchorId = requireNotNull(groupDmSecretAnchorId) { "Group DM migration anchor is not initialized" }
        val appId = DatabaseSecretMigration.readApplicationId(connection)
        val hasPlaintext = DatabaseSecretMigration.hasAnyPlaintextGroupDmSecretRow(connection)
        val hasEncrypted = DatabaseSecretMigration.hasAnyEncryptedGroupDmSecretRow(connection)
        val anchored = isMigrationCompleteAnchored(currentGroupAnchorId, source.directory, source.keyName)
        DatabaseSecretMigration.validateNoMalformedGroupDmEncryptedRows(connection)

        when (appId) {
            DatabaseSecretMigration.COMPLETE_APPLICATION_ID -> {
                if (hasPlaintext) {
                    throw DatabaseSecretDecryptionException(
                        "Unexpected plaintext Group DM secret row detected in GZE3 database",
                    )
                }
                if (hasEncrypted) {
                    DatabaseSecretMigration.verifyCipherMatchesExistingGroupDmEncryptedRow(connection, activeCipher)
                }
                // Coherent crash after stamping GZE3 but before recording its anchor.
                if (!anchored) {
                    recordMigrationCompleteAnchor(currentGroupAnchorId, source.directory, source.keyName)
                }
                return
            }

            DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V2 -> {
                if (anchored) {
                    throw DatabaseSecretKeyException(
                        "Refusing GZE2 downgrade after Group DM secret encryption was anchored",
                    )
                }
                if (hasPlaintext && hasEncrypted) {
                    throw DatabaseSecretKeyException(
                        "Refusing mixed plaintext/encrypted Group DM rows during GZE3 upgrade",
                    )
                }
                if (hasEncrypted) {
                    DatabaseSecretMigration.verifyCipherMatchesExistingGroupDmEncryptedRow(connection, activeCipher)
                }
                val migrated = DatabaseSecretMigration.migrateGroupDmPlaintextRows(connection, activeCipher)
                // Always scrub, including post-commit and empty/deleted-row crash states.
                scrubAfterMigration(connection)
                DatabaseSecretMigration.stampCompleteApplicationId(connection)
                // Stamp first: GZE2 + anchor is always treated as a hostile downgrade.
                recordMigrationCompleteAnchor(currentGroupAnchorId, source.directory, source.keyName)
                if (migrated > 0) logger.i("Encrypted $migrated Group DM plaintext row(s) during GZE3 upgrade")
                return
            }

            else -> throw DatabaseSecretKeyException(
                "Unexpected application_id $appId during Group DM secret encryption upgrade",
            )
        }
    }

    /**
     * Synchronizes `FrostSigningSessionLedger` (and any pre-existing `DatabaseStateEpoch.stateMac`
     * at its unchanged epoch) immediately after an anchor-guarded one-time legacy FROST MAC
     * backfill (`!v2Anchored` / `PENDING`). Strictly no-ops once `stateEpochV2AnchorId` is
     * anchored in platform storage so post-upgrade tampering can never re-seal the ledger.
     */
    private fun reconcileStateEpochAfterOneTimeFrostBackfill(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
        anchorId: String,
        stateEpochV2AnchorId: String,
        source: DatabaseSecretKeySource.PlatformKeyStore,
        backfilledFrost: Int,
    ) {
        if (backfilledFrost <= 0) return
        if (isMigrationCompleteAnchored(stateEpochV2AnchorId, source.directory, source.keyName)) {
            return
        }
        DatabaseStateEpochAuth.verifyAllFrostSessionsRawOrThrow(connection, cipher)
        DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)
        val existingEpochRow = DatabaseStateEpochAuth.readRow(connection) ?: return
        val digest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
        val updatedMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, existingEpochRow.epoch, digest)
        DatabaseStateEpochAuth.writeRow(connection, existingEpochRow.epoch, updatedMac)
    }

    private fun scrubAfterMigration(connection: SQLiteConnection) {
        DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
        connection.execSQL("VACUUM")
        DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
    }
}

/**
 * Row-level legacy plaintext detection, malformed-envelope validation, and atomic upgrade
 * migration for all 16 MLS/FROST secret-bearing tables (27 columns) plus FROST session
 * clear-field MAC backfills in `GizaDatabase`.
 */
object DatabaseSecretMigration {
    /** Legacy v56 `PRAGMA application_id` marker (`"GZE1"`). */
    const val COMPLETE_APPLICATION_ID_V1: Long = 0x475A4531L

    /** Base v57+ `PRAGMA application_id` marker (`"GZE2"`). */
    const val COMPLETE_APPLICATION_ID_V2: Long = 0x475A4532L

    /** Current marker (`"GZE3"`): base V2 plus Group DM rumor/partial encryption. */
    const val COMPLETE_APPLICATION_ID: Long = 0x475A4533L

    internal fun isV2OrLaterApplicationId(applicationId: Long): Boolean =
        applicationId == COMPLETE_APPLICATION_ID_V2 || applicationId == COMPLETE_APPLICATION_ID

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

    /**
     * Post-V2 Group DM encryption generation. Kept separate so an existing GZE2/COMPLETE_V2
     * profile can migrate these formerly clear columns explicitly instead of failing V2 checks.
     */
    internal val GROUP_DM_TEXT_TABLE_SPECS: List<TextTableSpec> = listOf(
        TextTableSpec(
            table = "GroupDmMessage",
            pkColumns = listOf(PkColumn("chatRoomId"), PkColumn("rumorId")),
            secretColumns = listOf("rumorJson"),
        ),
        TextTableSpec(
            table = "GroupEcdhPartial",
            pkColumns = listOf(PkColumn("roundId"), PkColumn("participantId", isInteger = true)),
            secretColumns = listOf("partial"),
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
            table = "MarmotConvergenceWindow",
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
            secretColumns = listOf("preCommitExporterSecret", "framedCommitBytes", "rejectedObligationBytes"),
        ),
        BlobTableSpec(
            table = "MarmotDeviceGroupBlob",
            pkColumns = listOf(PkColumn("ownerPublicKey"), PkColumn("name")),
            secretColumns = listOf("bytes"),
        ),
        BlobTableSpec(
            table = "MarmotDeviceGroupState",
            pkColumns = listOf(PkColumn("ownerPublicKey"), PkColumn("nostrGroupId")),
            secretColumns = listOf("state", "senderRatchet", "convergenceWindow"),
        ),
        BlobTableSpec(
            table = "MarmotDeviceGroupRetainedEpoch",
            pkColumns = listOf(PkColumn("ownerPublicKey"), PkColumn("nostrGroupId"), PkColumn("epoch", isInteger = true)),
            secretColumns = listOf("record"),
        ),
    )

    internal fun readApplicationId(connection: SQLiteConnection): Long =
        connection.prepare("PRAGMA application_id").use { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }

    internal fun stampV2CompleteApplicationId(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA application_id = $COMPLETE_APPLICATION_ID_V2")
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

    internal fun hasAnyEncryptedGroupDmSecretRow(connection: SQLiteConnection): Boolean {
        for (spec in GROUP_DM_TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> textEncryptedLikeExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) return true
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

    internal fun hasAnyPlaintextGroupDmSecretRow(connection: SQLiteConnection): Boolean {
        for (spec in GROUP_DM_TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> textPlaintextExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) return true
        }
        return false
    }

    /**
     * Checks for plaintext across all v56-encrypted columns (every secret column except
     * `MarmotCommitResult.framedCommitBytes`, which was newly added to at-rest encryption in v57).
     */
    internal fun hasAnyPlaintextSecretRowExcludingCommitFramedBytes(connection: SQLiteConnection): Boolean {
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val where = spec.secretColumns.joinToString(" OR ") { col -> textPlaintextExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val cols = if (spec.table == "MarmotCommitResult") {
                spec.secretColumns.filter { it != "framedCommitBytes" }
            } else {
                spec.secretColumns
            }
            if (cols.isEmpty()) continue
            val where = cols.joinToString(" OR ") { col -> blobPlaintextExpr(col) }
            if (existsQuery(connection, "SELECT 1 FROM `${spec.table}` WHERE $where LIMIT 1")) {
                return true
            }
        }
        return false
    }

    internal fun hasAnyPlaintextCommitFramedBytes(connection: SQLiteConnection): Boolean {
        if (!tableExists(connection, "MarmotCommitResult")) return false
        return existsQuery(
            connection,
            "SELECT 1 FROM `MarmotCommitResult` WHERE ${blobPlaintextExpr("framedCommitBytes")} LIMIT 1",
        )
    }

    /**
     * One-time v56 -> v57 migration encrypting any legacy plaintext `MarmotCommitResult.framedCommitBytes`
     * rows (which could retain a leaked `preCommitExporterSecret` from an earlier field mapping bug, H5).
     */
    internal fun migrateLegacyFramedCommitBytesOnly(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Int {
        if (!tableExists(connection, "MarmotCommitResult")) return 0
        val spec = BlobTableSpec(
            table = "MarmotCommitResult",
            pkColumns = listOf(PkColumn("id")),
            secretColumns = listOf("framedCommitBytes"),
        )
        if (!existsQuery(connection, "SELECT 1 FROM `MarmotCommitResult` WHERE ${blobPlaintextExpr("framedCommitBytes")} LIMIT 1")) {
            return 0
        }
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            val migrated = migrateBlobTable(connection, spec, cipher)
            connection.execSQL("COMMIT")
            return migrated
        } catch (err: Throwable) {
            runCatching { connection.execSQL("ROLLBACK") }
            throw err
        }
    }

    internal fun hasAnyUnauthenticatedFrostSigningSession(connection: SQLiteConnection): Boolean {
        if (!tableExists(connection, "FrostSigningSession")) return false
        return existsQuery(connection, "SELECT 1 FROM `FrostSigningSession` WHERE `stateAuthMac` IS NULL LIMIT 1")
    }

    /**
     * Backfills `FrostSigningSession.stateAuthMac` (and `ownPartialSignedAt` + wiped
     * `FrostSigningItem.nonceRandom` for already-signed or terminal/declined sessions) on all
     * pre-v57 sessions whose `stateAuthMac` is `NULL` (H2).
     */
    internal fun backfillFrostSigningSessionAuth(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Int {
        if (!tableExists(connection, "FrostSigningSession") || !tableExists(connection, "FrostSigningItem")) {
            return 0
        }
        if (!hasAnyUnauthenticatedFrostSigningSession(connection)) return 0

        data class RawSessionRow(
            val id: String,
            val chatRoomId: String,
            val coordinatorPublicKey: String,
            val userPublicKey: String,
            val dkgSessionId: String,
            val threshold: Int,
            val participantCount: Int,
            val signerId: Int,
            val derivationPath: String?,
            val generation: Int?,
            val subjectName: String,
            val stageName: String,
            val signerIds: String?,
            val signApprovedAt: Long?,
            val signDeclinedAt: Long?,
            val ownPartialSignedAt: Long?,
        )
        data class RawItemRow(
            val itemIndex: Int,
            val eventId: String,
            val unsignedEventJson: String,
            val encryptedNonceRandom: String,
            val aggregatedNonce: String?,
            val signature: String?,
        )

        val sessions = mutableListOf<RawSessionRow>()
        connection.prepare(
            "SELECT `id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `dkgSessionId`, " +
                "`threshold`, `participantCount`, `signerId`, `derivationPath`, `generation`, " +
                "`subject`, `stage`, `signerIds`, `signApprovedAt`, `signDeclinedAt`, `ownPartialSignedAt` " +
                "FROM `FrostSigningSession` WHERE `stateAuthMac` IS NULL",
        ).use { stmt ->
            while (stmt.step()) {
                sessions += RawSessionRow(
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
                    signApprovedAt = if (stmt.isNull(13)) null else stmt.getLong(13),
                    signDeclinedAt = if (stmt.isNull(14)) null else stmt.getLong(14),
                    ownPartialSignedAt = if (stmt.isNull(15)) null else stmt.getLong(15),
                )
            }
        }
        if (sessions.isEmpty()) return 0

        val hasMessagesTable = tableExists(connection, "FrostSignerMessage")
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            connection.prepare(
                "UPDATE `FrostSigningSession` SET `ownPartialSignedAt` = ?, `stateAuthMac` = ? WHERE `id` = ? AND `userPublicKey` = ?",
            ).use { updateSessionStmt ->
                connection.prepare(
                    "UPDATE `FrostSigningItem` SET `nonceRandom` = ? WHERE `sessionId` = ? AND `userPublicKey` = ? AND `itemIndex` = ?",
                ).use { updateItemStmt ->
                    for (s in sessions) {
                        var ownPartialTs = s.ownPartialSignedAt
                        if (ownPartialTs == null && hasMessagesTable) {
                            connection.prepare(
                                "SELECT `createdAt` FROM `FrostSignerMessage` " +
                                    "WHERE `sessionId` = ? AND `userPublicKey` = ? AND `signerPublicKey` = ? AND `kind` = ? LIMIT 1",
                            ).use { msgStmt ->
                                msgStmt.bindText(1, s.id)
                                msgStmt.bindText(2, s.userPublicKey)
                                msgStmt.bindText(3, s.userPublicKey)
                                msgStmt.bindLong(4, FrostSigningEvents.PARTIAL_SIGNATURE.toLong())
                                if (msgStmt.step()) {
                                    ownPartialTs = if (msgStmt.isNull(0)) 1L else msgStmt.getLong(0)
                                }
                            }
                        }

                        val items = mutableListOf<RawItemRow>()
                        connection.prepare(
                            "SELECT `itemIndex`, `eventId`, `unsignedEventJson`, `nonceRandom`, `aggregatedNonce`, `signature` " +
                                "FROM `FrostSigningItem` WHERE `sessionId` = ? AND `userPublicKey` = ? ORDER BY `itemIndex` ASC",
                        ).use { itemStmt ->
                            itemStmt.bindText(1, s.id)
                            itemStmt.bindText(2, s.userPublicKey)
                            while (itemStmt.step()) {
                                items += RawItemRow(
                                    itemIndex = itemStmt.getLong(0).toInt(),
                                    eventId = itemStmt.getText(1),
                                    unsignedEventJson = itemStmt.getText(2),
                                    encryptedNonceRandom = itemStmt.getText(3),
                                    aggregatedNonce = if (itemStmt.isNull(4)) null else itemStmt.getText(4),
                                    signature = if (itemStmt.isNull(5)) null else itemStmt.getText(5),
                                )
                            }
                        }

                        val shouldWipeNonce = ownPartialTs != null ||
                            s.signDeclinedAt != null ||
                            s.stageName == "COMPLETE" ||
                            s.stageName == "FAILED"

                        val itemViews = items.map { item ->
                            val rowKey = "${s.id}:${item.itemIndex}"
                            val plainNonce = cipher.decryptText(
                                item.encryptedNonceRandom,
                                "FrostSigningItem",
                                "nonceRandom",
                                rowKey,
                            )
                            val effectiveConsumed = if (shouldWipeNonce && plainNonce.isNotEmpty()) {
                                val wipedEncrypted = cipher.encryptText(
                                    FrostSigningStateAuth.WIPED_NONCE_SENTINEL,
                                    "FrostSigningItem",
                                    "nonceRandom",
                                    rowKey,
                                )
                                updateItemStmt.reset()
                                updateItemStmt.clearBindings()
                                updateItemStmt.bindText(1, wipedEncrypted)
                                updateItemStmt.bindText(2, s.id)
                                updateItemStmt.bindText(3, s.userPublicKey)
                                updateItemStmt.bindLong(4, item.itemIndex.toLong())
                                updateItemStmt.step()
                                true
                            } else {
                                plainNonce.isEmpty()
                            }
                            FrostSigningStateAuth.ItemAuthView(
                                itemIndex = item.itemIndex,
                                eventId = item.eventId,
                                unsignedEventJson = item.unsignedEventJson,
                                aggregatedNonce = item.aggregatedNonce,
                                signature = item.signature,
                                nonceConsumed = effectiveConsumed,
                            )
                        }

                        val sessionView = FrostSigningStateAuth.SessionAuthView(
                            id = s.id,
                            chatRoomId = s.chatRoomId,
                            coordinatorPublicKey = s.coordinatorPublicKey,
                            userPublicKey = s.userPublicKey,
                            dkgSessionId = s.dkgSessionId,
                            threshold = s.threshold,
                            participantCount = s.participantCount,
                            signerId = s.signerId,
                            derivationPath = s.derivationPath,
                            generation = s.generation,
                            subjectName = s.subjectName,
                            stageName = s.stageName,
                            signerIds = s.signerIds,
                            signApprovedAtEpochSec = s.signApprovedAt,
                            signDeclinedAtEpochSec = s.signDeclinedAt,
                            ownPartialSignedAtEpochSec = ownPartialTs,
                        )
                        val mac = FrostSigningStateAuth.computeMac(cipher, sessionView, itemViews)
                        updateSessionStmt.reset()
                        updateSessionStmt.clearBindings()
                        if (ownPartialTs == null) {
                            updateSessionStmt.bindNull(1)
                        } else {
                            updateSessionStmt.bindLong(1, ownPartialTs)
                        }
                        updateSessionStmt.bindText(2, mac)
                        updateSessionStmt.bindText(3, s.id)
                        updateSessionStmt.bindText(4, s.userPublicKey)
                        updateSessionStmt.step()
                    }
                }
            }
            connection.execSQL("COMMIT")
            return sessions.size
        } catch (err: Throwable) {
            runCatching { connection.execSQL("ROLLBACK") }
            throw err
        }
    }

    /**
     * Verifies that [cipher] authenticates and decrypts at least one existing encrypted secret row
     * (if any exist in the database) before performing any compatibility migration or backfill,
     * failing closed if the loaded DEK does not match the database's existing ciphertexts.
     */
    internal fun verifyCipherMatchesExistingEncryptedRow(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ) {
        for (spec in TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val selectCols = (spec.pkColumns.map { it.name } + spec.secretColumns).joinToString(", ") { "`$it`" }
            val whereEnc = spec.secretColumns.joinToString(" OR ") { col -> textEncryptedLikeExpr(col) }
            connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $whereEnc LIMIT 1").use { stmt ->
                if (stmt.step()) {
                    val pks = spec.pkColumns.mapIndexed { i, pk ->
                        if (pk.isInteger) PkValue.Integer(stmt.getLong(i)) else PkValue.Text(stmt.getText(i))
                    }
                    val rowKey = pks.joinToString(":") { it.asRowKeySegment() }
                    for (idx in spec.secretColumns.indices) {
                        val colIdx = spec.pkColumns.size + idx
                        if (stmt.isNull(colIdx)) continue
                        val raw = stmt.getText(colIdx)
                        if (DatabaseSecretCipher.isEncryptedText(raw)) {
                            cipher.decryptText(raw, spec.table, spec.secretColumns[idx], rowKey)
                            return
                        }
                    }
                }
            }
        }
        for (spec in BLOB_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val selectCols = (spec.pkColumns.map { it.name } + spec.secretColumns).joinToString(", ") { "`$it`" }
            val whereEnc = spec.secretColumns.joinToString(" OR ") { col -> blobEncryptedLikeExpr(col) }
            connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $whereEnc LIMIT 1").use { stmt ->
                if (stmt.step()) {
                    val pks = spec.pkColumns.mapIndexed { i, pk ->
                        if (pk.isInteger) PkValue.Integer(stmt.getLong(i)) else PkValue.Text(stmt.getText(i))
                    }
                    val rowKey = pks.joinToString(":") { it.asRowKeySegment() }
                    for (idx in spec.secretColumns.indices) {
                        val colIdx = spec.pkColumns.size + idx
                        if (stmt.isNull(colIdx)) continue
                        val raw = stmt.getBlob(colIdx)
                        if (DatabaseSecretCipher.isEncryptedBytes(raw)) {
                            cipher.decryptBytes(raw, spec.table, spec.secretColumns[idx], rowKey)
                            return
                        }
                    }
                }
            }
        }
    }

    /**
     * Fails closed if any row carries the `giza-aead-v` or `GIZAENC1` envelope magic (regardless of
     * SQLite storage class) with a mismatched storage class (`CAST(... AS BLOB/TEXT)`), truncation,
     * corruption, or unsupported version byte.
     */
    internal fun verifyCipherMatchesExistingGroupDmEncryptedRow(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ) {
        for (spec in GROUP_DM_TEXT_TABLE_SPECS) {
            if (!tableExists(connection, spec.table)) continue
            val selectCols = (spec.pkColumns.map { it.name } + spec.secretColumns).joinToString(", ") { "`$it`" }
            val whereEnc = spec.secretColumns.joinToString(" OR ") { col -> textEncryptedLikeExpr(col) }
            connection.prepare("SELECT $selectCols FROM `${spec.table}` WHERE $whereEnc LIMIT 1").use { stmt ->
                if (!stmt.step()) return@use
                val pks = spec.pkColumns.mapIndexed { i, pk ->
                    if (pk.isInteger) PkValue.Integer(stmt.getLong(i)) else PkValue.Text(stmt.getText(i))
                }
                val rowKey = pks.joinToString(":") { it.asRowKeySegment() }
                for (idx in spec.secretColumns.indices) {
                    val colIdx = spec.pkColumns.size + idx
                    if (stmt.isNull(colIdx)) continue
                    val raw = stmt.getText(colIdx)
                    if (DatabaseSecretCipher.isEncryptedText(raw)) {
                        cipher.decryptText(raw, spec.table, spec.secretColumns[idx], rowKey)
                        return
                    }
                }
            }
        }
    }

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

    internal fun validateNoMalformedGroupDmEncryptedRows(connection: SQLiteConnection) {
        for (spec in GROUP_DM_TEXT_TABLE_SPECS) {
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
    }

    internal fun migrateGroupDmPlaintextRows(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Int {
        validateNoMalformedGroupDmEncryptedRows(connection)
        if (!hasAnyPlaintextGroupDmSecretRow(connection)) return 0
        var migratedCount = 0
        connection.execSQL("BEGIN IMMEDIATE")
        try {
            for (spec in GROUP_DM_TEXT_TABLE_SPECS) {
                if (!tableExists(connection, spec.table)) continue
                migratedCount += migrateTextTable(connection, spec, cipher)
            }
            connection.execSQL("COMMIT")
            return migratedCount
        } catch (err: Throwable) {
            runCatching { connection.execSQL("ROLLBACK") }
            throw err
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
