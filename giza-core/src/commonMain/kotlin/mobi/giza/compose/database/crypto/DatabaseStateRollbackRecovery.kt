package mobi.giza.compose.database.crypto

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.DatabaseStateEpochAuth
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.commitPlatformStateEpochAdvance
import mobi.giza.compose.security.isMigrationCompleteAnchored
import mobi.giza.compose.security.loadPlatformStateEpoch
import mobi.giza.compose.security.recordMigrationCompleteAnchor
import mobi.giza.compose.security.withDatabaseKeyDirectoryLock

/**
 * Structured outcome of bounded conservative quarantine recovery from an ambiguous `[C, C+1]`
 * pending state-epoch crash where `dbEpoch == C`.
 */
data class AmbiguousEpochRecoveryReport(
    val previousEpoch: Long,
    val recoveredEpoch: Long,
    val abortedFrostSessions: Int,
    val wipedFrostNonces: Int,
    val quarantinedMlsRooms: Int,
    val clearedSenderRatchets: Int,
    val clearedRetainedEpochSecrets: Int,
    val clearedPublishObligations: Int,
    val clearedConfederationCeremonies: Int,
)

/**
 * Bounded, authenticated conservative quarantine recovery for the exact ambiguous 1-step pending
 * state-epoch crash (`platform = [C, C+1]`, `dbEpoch == C`, valid `DatabaseStateEpoch` MAC).
 *
 * An honest crash between `beginPlatformStateEpochAdvance` and SQLite `COMMIT` is
 * indistinguishable on disk from an adversarial restore of snapshot `C` after a `C+1` SQLite
 * commit that crashed before platform finalization. To avoid permanently bricking the user's
 * database on an honest pre-commit crash while NEVER allowing one-time secret reuse or
 * disclosure to a member removed in `C+1`:
 *
 * 1. Verifies the persisted DEK, `DatabaseStateEpoch` MAC, and exact `[C, C+1]` + `dbEpoch == C`
 *    precondition (rejecting steady-state rollbacks, multi-step rollbacks, missing rows, and
 *    tampered MACs with [DatabaseStateRollbackException]).
 * 2. Inside ONE atomic SQLite `BEGIN IMMEDIATE` transaction, runs conservative quarantine:
 *    - **FROST:** Wipes every live `FrostSigningItem.nonceRandom`, transitions every non-terminal
 *      `FrostSigningSession` to `FAILED`, and reseals `stateAuthMac` under the DEK.
 *    - **Confederation ceremonies:** Clears ephemeral `dealerSeeds` / `recoveryNonces` and marks
 *      non-`COMPLETE` `ConfederationCeremony` rows `FAILED`.
 *    - **MLS rooms:** Quarantines all live MLS state (`ChatRoom.mlsGroupState = NULL`, clears
 *      `MarmotSenderRatchet`, `MarmotRetainedEpochSecret`, `MarmotConvergenceWindow`, and
 *      `MarmotPublishObligation`) so an
 *      ambiguous pre-removal epoch or pre-ratchet state can NEVER be reopened or used to send
 *      messages; rooms require authoritative MLS rejoin while DKG shares, chat room metadata,
 *      profiles, and message history survive intact.
 *    - **Monotonic epoch:** Advances `DatabaseStateEpoch` strictly forward to `C+1` with a fresh
 *      DEK-keyed MAC.
 * 3. Scrubs freed SQLite pages / WAL (`checkpointTruncateOrThrow` + `VACUUM` + checkpoint) so
 *    wiped FROST nonces and quarantined MLS epoch secrets do not linger on disk.
 * 4. Retires `C` in platform storage (`commitPlatformStateEpochAdvance(C+1)`), never decrementing
 *    hardware/keychain state.
 */
object DatabaseStateRollbackRecovery {
    private const val RECOVERY_FAILURE_REASON = "Aborted during interrupted state-epoch recovery"

    fun recoverAmbiguousPendingEpoch(
        connection: SQLiteConnection,
        keySource: DatabaseSecretKeySource.PlatformKeyStore,
    ): AmbiguousEpochRecoveryReport = withDatabaseKeyDirectoryLock(keySource.directory) {
        val loaded = DatabaseSecretKeyStore.loadExisting(keySource.directory, keySource.keyName)
            ?: throw DatabaseSecretKeyException("Cannot recover ambiguous state epoch: database DEK is missing")
        val cipher: DatabaseSecretCipher
        val anchorId: String
        val stateEpochV2AnchorId: String
        try {
            cipher = DatabaseSecretCipher(loaded.dek)
            anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
            stateEpochV2AnchorId = DatabaseSecretKeyStore.computeStateEpochV2AnchorId(loaded.dek)
        } finally {
            loaded.dek.fill(0)
        }

        try {
            val isEpochV2Anchored = isMigrationCompleteAnchored(
                stateEpochV2AnchorId,
                keySource.directory,
                keySource.keyName,
            )
            fun verifyEpochRowOrFalse(epoch: Long, stateMac: String): Boolean {
                val digest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                if (DatabaseStateEpochAuth.verifyMac(cipher, anchorId, epoch, digest, stateMac)) {
                    DatabaseStateEpochAuth.verifySessionsMatchLedgerAndMacsOrThrow(connection, cipher)
                    return true
                }
                if (!isEpochV2Anchored &&
                    DatabaseStateEpochAuth.verifyLegacyV1Mac(cipher, anchorId, epoch, stateMac)
                ) {
                    DatabaseStateEpochAuth.verifyAllFrostSessionsRawOrThrow(connection, cipher)
                    return true
                }
                return false
            }

            val dbRow = DatabaseStateEpochAuth.readRow(connection)
                ?: throw DatabaseStateRollbackException(
                    "Cannot run bounded recovery: DatabaseStateEpoch row is missing",
                    isAmbiguousPendingRecovery = false,
                )
            if (!verifyEpochRowOrFalse(dbRow.epoch, dbRow.stateMac)) {
                throw DatabaseStateRollbackException(
                    "Cannot run bounded recovery: DatabaseStateEpoch MAC authentication failed",
                    isAmbiguousPendingRecovery = false,
                )
            }
            val platform = loadPlatformStateEpoch(anchorId, keySource.directory, keySource.keyName)
                ?: throw DatabaseStateRollbackException(
                    "Cannot run bounded recovery: platform monotonic state epoch is missing",
                    isAmbiguousPendingRecovery = false,
                )
            val pending = platform.pendingEpoch
                ?: throw DatabaseStateRollbackException(
                    "Refusing bounded recovery: platform state epoch is steady-state " +
                        "(dbEpoch=${dbRow.epoch}, platformEpoch=${platform.committedEpoch})",
                    isAmbiguousPendingRecovery = false,
                )
            if (dbRow.epoch != platform.committedEpoch) {
                throw DatabaseStateRollbackException(
                    "Refusing bounded recovery: dbEpoch=${dbRow.epoch} does not match pending-base " +
                        "committedEpoch=${platform.committedEpoch} (platformRange=[${platform.committedEpoch}, $pending])",
                    isAmbiguousPendingRecovery = false,
                )
            }

            var abortedFrostSessions = 0
            var wipedFrostNonces = 0
            var quarantinedMlsRooms = 0
            var clearedSenderRatchets = 0
            var clearedRetainedEpochSecrets = 0
            var clearedPublishObligations = 0
            var clearedConfederationCeremonies = 0

            connection.execSQL("BEGIN IMMEDIATE")
            try {
                // Re-verify inside the write transaction.
                val lockedRow = DatabaseStateEpochAuth.readRow(connection)
                    ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row vanished during recovery")
                if (lockedRow.epoch != platform.committedEpoch ||
                    !verifyEpochRowOrFalse(lockedRow.epoch, lockedRow.stateMac)
                ) {
                    throw DatabaseStateRollbackException("DatabaseStateEpoch changed unexpectedly during recovery")
                }

                // 1. Conservative FROST quarantine: wipe every live nonce and fail every non-terminal session,
                //    then synchronize FrostSigningSessionLedger to the quarantined session MACs.
                val frostResult = quarantineFrostSigningSessions(connection, cipher)
                abortedFrostSessions = frostResult.first
                wipedFrostNonces = frostResult.second
                DatabaseStateEpochAuth.syncFrostLedgerFromVerifiedSessions(connection)

                // 2. Conservative Confederation ceremony quarantine: wipe ephemeral seeds/nonces on non-COMPLETE ceremonies.
                clearedConfederationCeremonies = quarantineConfederationCeremonies(connection)

                // 3. Conservative MLS room quarantine: never reopen potentially pre-removal or
                //    pre-ratchet MLS state; clear live MLS group state, sender ratchets, retained
                //    epoch secrets, and pending publish obligations so rooms require authoritative rejoin.
                val mlsResult = quarantineMlsRooms(connection)
                quarantinedMlsRooms = mlsResult.quarantinedRooms
                clearedSenderRatchets = mlsResult.clearedSenderRatchets
                clearedRetainedEpochSecrets = mlsResult.clearedRetainedSecrets
                clearedPublishObligations = mlsResult.clearedPublishObligations

                // 4. Advance DatabaseStateEpoch strictly forward to pending (C+1) bound to post-quarantine FROST digest.
                val postFrostDigest = DatabaseStateEpochAuth.computeFrostStateDigest(connection)
                val nextMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, pending, postFrostDigest)
                DatabaseStateEpochAuth.writeRow(connection, pending, nextMac)

                connection.execSQL("COMMIT")
            } catch (err: Throwable) {
                runCatching { connection.execSQL("ROLLBACK") }
                throw err
            }

            // Scrub freed pages & WAL so wiped FROST nonces / quarantined MLS keys do not linger on disk.
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            connection.execSQL("VACUUM")
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)

            // Retire C in platform storage strictly forward to C+1 and anchor v2 state-epoch MAC completion.
            commitPlatformStateEpochAdvance(anchorId, pending, keySource.directory, keySource.keyName)
            if (!isEpochV2Anchored) {
                recordMigrationCompleteAnchor(stateEpochV2AnchorId, keySource.directory, keySource.keyName)
            }

            AmbiguousEpochRecoveryReport(
                previousEpoch = platform.committedEpoch,
                recoveredEpoch = pending,
                abortedFrostSessions = abortedFrostSessions,
                wipedFrostNonces = wipedFrostNonces,
                quarantinedMlsRooms = quarantinedMlsRooms,
                clearedSenderRatchets = clearedSenderRatchets,
                clearedRetainedEpochSecrets = clearedRetainedEpochSecrets,
                clearedPublishObligations = clearedPublishObligations,
                clearedConfederationCeremonies = clearedConfederationCeremonies,
            )
        } finally {
            cipher.destroy()
        }
    }

    private fun quarantineFrostSigningSessions(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Pair<Int, Int> {
        data class SessionRow(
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
        data class ItemRow(
            val itemIndex: Int,
            val eventId: String,
            val unsignedEventJson: String,
            val encryptedNonceRandom: String,
            val aggregatedNonce: String?,
            val signature: String?,
        )

        val sessions = mutableListOf<SessionRow>()
        connection.prepare(
            "SELECT `id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, `dkgSessionId`, " +
                "`threshold`, `participantCount`, `signerId`, `derivationPath`, `generation`, " +
                "`subject`, `stage`, `signerIds`, `signApprovedAt`, `signDeclinedAt`, `ownPartialSignedAt` " +
                "FROM `FrostSigningSession`",
        ).use { stmt ->
            while (stmt.step()) {
                sessions += SessionRow(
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
        if (sessions.isEmpty()) return 0 to 0

        var abortedSessions = 0
        var wipedNonces = 0
        connection.prepare(
            "UPDATE `FrostSigningSession` SET `stage` = ?, `failureReason` = ?, `stateAuthMac` = ? WHERE `id` = ? AND `userPublicKey` = ?",
        ).use { updateSessionStmt ->
            connection.prepare(
                "UPDATE `FrostSigningItem` SET `nonceRandom` = ? WHERE `sessionId` = ? AND `userPublicKey` = ? AND `itemIndex` = ?",
            ).use { updateItemStmt ->
                for (s in sessions) {
                    val items = mutableListOf<ItemRow>()
                    connection.prepare(
                        "SELECT `itemIndex`, `eventId`, `unsignedEventJson`, `nonceRandom`, `aggregatedNonce`, `signature` " +
                            "FROM `FrostSigningItem` WHERE `sessionId` = ? AND `userPublicKey` = ? ORDER BY `itemIndex` ASC",
                    ).use { itemStmt ->
                        itemStmt.bindText(1, s.id)
                        itemStmt.bindText(2, s.userPublicKey)
                        while (itemStmt.step()) {
                            items += ItemRow(
                                itemIndex = itemStmt.getLong(0).toInt(),
                                eventId = itemStmt.getText(1),
                                unsignedEventJson = itemStmt.getText(2),
                                encryptedNonceRandom = itemStmt.getText(3),
                                aggregatedNonce = if (itemStmt.isNull(4)) null else itemStmt.getText(4),
                                signature = if (itemStmt.isNull(5)) null else itemStmt.getText(5),
                            )
                        }
                    }

                    val isNonTerminal = s.stageName != "COMPLETE" && s.stageName != "FAILED"
                    var sessionTouched = isNonTerminal
                    val itemViews = items.map { item ->
                        val rowKey = "${s.id}:${item.itemIndex}"
                        val plainNonce = cipher.decryptText(
                            item.encryptedNonceRandom,
                            "FrostSigningItem",
                            "nonceRandom",
                            rowKey,
                        )
                        if (plainNonce.isNotEmpty()) {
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
                            wipedNonces++
                            sessionTouched = true
                        }
                        FrostSigningStateAuth.ItemAuthView(
                            itemIndex = item.itemIndex,
                            eventId = item.eventId,
                            unsignedEventJson = item.unsignedEventJson,
                            aggregatedNonce = item.aggregatedNonce,
                            signature = item.signature,
                            nonceConsumed = true,
                        )
                    }

                    if (!sessionTouched) continue
                    val nextStage = if (isNonTerminal) "FAILED" else s.stageName
                    if (isNonTerminal) abortedSessions++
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
                        stageName = nextStage,
                        signerIds = s.signerIds,
                        signApprovedAtEpochSec = s.signApprovedAt,
                        signDeclinedAtEpochSec = s.signDeclinedAt,
                        ownPartialSignedAtEpochSec = s.ownPartialSignedAt,
                    )
                    val mac = FrostSigningStateAuth.computeMac(cipher, sessionView, itemViews)
                    updateSessionStmt.reset()
                    updateSessionStmt.clearBindings()
                    updateSessionStmt.bindText(1, nextStage)
                    updateSessionStmt.bindText(2, RECOVERY_FAILURE_REASON)
                    updateSessionStmt.bindText(3, mac)
                    updateSessionStmt.bindText(4, s.id)
                    updateSessionStmt.bindText(5, s.userPublicKey)
                    updateSessionStmt.step()
                }
            }
        }
        return abortedSessions to wipedNonces
    }

    private fun quarantineConfederationCeremonies(connection: SQLiteConnection): Int {
        var count = 0
        connection.prepare(
            "SELECT COUNT(*) FROM `ConfederationCeremony` WHERE `stage` != 'COMPLETE' AND (`dealerSeeds` IS NOT NULL OR `recoveryNonces` IS NOT NULL)",
        ).use { stmt ->
            if (stmt.step()) count = stmt.getLong(0).toInt()
        }
        if (count > 0) {
            connection.execSQL(
                "UPDATE `ConfederationCeremony` SET `dealerSeeds` = NULL, `recoveryNonces` = NULL, `stage` = 'FAILED' " +
                    "WHERE `stage` != 'COMPLETE' AND (`dealerSeeds` IS NOT NULL OR `recoveryNonces` IS NOT NULL)",
            )
        }
        return count
    }

    private data class MlsQuarantineCounts(
        val quarantinedRooms: Int,
        val clearedSenderRatchets: Int,
        val clearedRetainedSecrets: Int,
        val clearedPublishObligations: Int,
    )

    private fun quarantineMlsRooms(connection: SQLiteConnection): MlsQuarantineCounts {
        fun countQuery(sql: String): Int {
            connection.prepare(sql).use { stmt ->
                return if (stmt.step()) stmt.getLong(0).toInt() else 0
            }
        }

        val quarantinedRooms = countQuery("SELECT COUNT(*) FROM `ChatRoom` WHERE `mlsGroupState` IS NOT NULL")
        if (quarantinedRooms > 0) {
            connection.execSQL("UPDATE `ChatRoom` SET `mlsGroupState` = NULL WHERE `mlsGroupState` IS NOT NULL")
        }

        val clearedSenderRatchets = countQuery("SELECT COUNT(*) FROM `MarmotSenderRatchet`")
        if (clearedSenderRatchets > 0) {
            connection.execSQL("DELETE FROM `MarmotSenderRatchet`")
        }

        // A room's convergence window holds the private state of its recent epochs: it goes with
        // the state it extends.
        connection.execSQL("DELETE FROM `MarmotConvergenceWindow`")

        val clearedRetainedSecrets = countQuery("SELECT COUNT(*) FROM `MarmotRetainedEpochSecret`") +
            countQuery("SELECT COUNT(*) FROM `MarmotDeviceGroupRetainedEpoch`")
        if (clearedRetainedSecrets > 0) {
            connection.execSQL("DELETE FROM `MarmotRetainedEpochSecret`")
            connection.execSQL("DELETE FROM `MarmotDeviceGroupRetainedEpoch`")
        }

        val quarantinedDeviceGroups = countQuery("SELECT COUNT(*) FROM `MarmotDeviceGroupState`") +
            countQuery("SELECT COUNT(*) FROM `MarmotDeviceGroupBlob`")
        if (quarantinedDeviceGroups > 0) {
            connection.execSQL("DELETE FROM `MarmotDeviceGroupState`")
            connection.execSQL("DELETE FROM `MarmotDeviceGroupBlob`")
        }

        val clearedPublishObligations = countQuery("SELECT COUNT(*) FROM `MarmotPublishObligation`")
        if (clearedPublishObligations > 0) {
            connection.execSQL("DELETE FROM `MarmotPublishObligation`")
        }

        val clearedRejectedObligations = countQuery(
            "SELECT COUNT(*) FROM `MarmotCommitResult` WHERE `rejectedObligationBytes` IS NOT NULL",
        )
        if (clearedRejectedObligations > 0) {
            connection.execSQL(
                "UPDATE `MarmotCommitResult` SET `rejectedObligationBytes` = NULL WHERE `rejectedObligationBytes` IS NOT NULL",
            )
        }

        return MlsQuarantineCounts(
            quarantinedRooms = quarantinedRooms + quarantinedDeviceGroups,
            clearedSenderRatchets = clearedSenderRatchets,
            clearedRetainedSecrets = clearedRetainedSecrets,
            clearedPublishObligations = clearedPublishObligations + clearedRejectedObligations,
        )
    }
}
