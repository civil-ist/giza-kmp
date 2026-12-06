package mobi.giza.compose.database.crypto

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import mobi.giza.compose.extensions.toHex
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseSecretKeyStore
import mobi.giza.compose.security.DatabaseStateEpochAuth
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.commitPlatformStateEpochAdvance
import mobi.giza.compose.security.loadPlatformStateEpoch
import mobi.giza.compose.security.withDatabaseKeyDirectoryLock

/**
 * Structured outcome of an explicit, bounded conservative recovery from an ambiguous `[C, C+1]`
 * pending state-epoch crash where `dbEpoch == C`.
 */
data class AmbiguousEpochRecoveryReport(
    val previousEpoch: Long,
    val recoveredEpoch: Long,
    val abortedFrostSessions: Int,
    val wipedFrostNonces: Int,
    val advancedMlsGroups: Int,
    val clearedCorruptMlsGroups: Int,
    val clearedConfederationCeremonies: Int,
)

/**
 * Explicit, bounded, authenticated conservative recovery for the exact ambiguous 1-step pending
 * state-epoch crash (`platform = [C, C+1]`, `dbEpoch == C`, valid `DatabaseStateEpoch` MAC).
 *
 * Normal database open (`DatabaseStateRollbackVerifier.verifyOrInitializeOnOpen`) ALWAYS fails
 * closed on this state because an honest crash between `beginPlatformStateEpochAdvance` and
 * SQLite `COMMIT` is indistinguishable on disk from an adversarial restore of snapshot `C` after
 * a `C+1` SQLite commit that crashed before platform finalization.
 *
 * When invoked explicitly by a recovery flow, this helper:
 * 1. Verifies the persisted DEK, `DatabaseStateEpoch` MAC, and exact `[C, C+1]` + `dbEpoch == C`
 *    precondition (rejecting steady-state rollbacks, multi-step rollbacks, missing rows, and
 *    tampered MACs with [DatabaseStateRollbackException]).
 * 2. Inside ONE atomic SQLite `BEGIN IMMEDIATE` transaction, runs conservative one-time-secret
 *    quarantine so even if `C+1` had committed and been rolled back to `C`, zero one-time secrets
 *    can ever be reused:
 *    - Wipes every live `FrostSigningItem.nonceRandom`, transitions every non-terminal
 *      `FrostSigningSession` to `FAILED`, and reseals `stateAuthMac` under the DEK.
 *    - Clears ephemeral `dealerSeeds` / `recoveryNonces` and marks non-`COMPLETE`
 *      `ConfederationCeremony` rows `FAILED`.
 *    - Fast-forwards every live `ChatRoom.mlsGroupState` own sender ratchet by +1 generation
 *      (after applying any stored `MarmotSenderRatchet`) so the potentially-used generation `g`
 *      can never be reused, and deletes superseded `MarmotSenderRatchet` rows.
 *    - Advances `DatabaseStateEpoch` strictly forward to `C+1` with a fresh DEK-keyed MAC.
 * 3. Scrubs freed SQLite pages / WAL (`checkpointTruncateOrThrow` + `VACUUM` + checkpoint) so
 *    wiped nonces do not linger on disk.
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
        try {
            cipher = DatabaseSecretCipher(loaded.dek)
            anchorId = DatabaseSecretKeyStore.computeMigrationAnchorId(loaded.dek)
        } finally {
            loaded.dek.fill(0)
        }

        try {
            val dbRow = DatabaseStateEpochAuth.readRow(connection)
                ?: throw DatabaseStateRollbackException(
                    "Cannot run bounded recovery: DatabaseStateEpoch row is missing",
                    isAmbiguousPendingRecovery = false,
                )
            if (!DatabaseStateEpochAuth.verifyMac(cipher, anchorId, dbRow.epoch, dbRow.stateMac)) {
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

            // Prepare MLS own-sender ratchet advances and FROST quarantine updates atomically.
            var abortedFrostSessions = 0
            var wipedFrostNonces = 0
            var advancedMlsGroups = 0
            var clearedCorruptMlsGroups = 0
            var clearedConfederationCeremonies = 0

            connection.execSQL("BEGIN IMMEDIATE")
            try {
                // Re-verify inside the write transaction.
                val lockedRow = DatabaseStateEpochAuth.readRow(connection)
                    ?: throw DatabaseStateRollbackException("DatabaseStateEpoch row vanished during recovery")
                if (lockedRow.epoch != platform.committedEpoch ||
                    !DatabaseStateEpochAuth.verifyMac(cipher, anchorId, lockedRow.epoch, lockedRow.stateMac)
                ) {
                    throw DatabaseStateRollbackException("DatabaseStateEpoch changed unexpectedly during recovery")
                }

                // 1. Conservative FROST quarantine: wipe every live nonce and fail every non-terminal session.
                val frostResult = quarantineFrostSigningSessions(connection, cipher)
                abortedFrostSessions = frostResult.first
                wipedFrostNonces = frostResult.second

                // 2. Conservative Confederation ceremony quarantine: wipe ephemeral seeds/nonces on non-COMPLETE ceremonies.
                clearedConfederationCeremonies = quarantineConfederationCeremonies(connection)

                // 3. Conservative MLS own-sender ratchet fast-forward (+1 generation) so generation g is never reused.
                val mlsResult = advanceMlsSenderRatchets(connection, cipher)
                advancedMlsGroups = mlsResult.first
                clearedCorruptMlsGroups = mlsResult.second

                // 4. Advance DatabaseStateEpoch strictly forward to pending (C+1).
                val nextMac = DatabaseStateEpochAuth.computeMac(cipher, anchorId, pending)
                DatabaseStateEpochAuth.writeRow(connection, pending, nextMac)

                connection.execSQL("COMMIT")
            } catch (err: Throwable) {
                runCatching { connection.execSQL("ROLLBACK") }
                throw err
            }

            // Scrub freed pages & WAL so wiped FROST nonces / pre-advance MLS ratchets do not linger on disk.
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)
            connection.execSQL("VACUUM")
            DatabaseSecretMigration.checkpointTruncateOrThrow(connection)

            // Retire C in platform storage strictly forward to C+1.
            commitPlatformStateEpochAdvance(anchorId, pending, keySource.directory, keySource.keyName)

            AmbiguousEpochRecoveryReport(
                previousEpoch = platform.committedEpoch,
                recoveredEpoch = pending,
                abortedFrostSessions = abortedFrostSessions,
                wipedFrostNonces = wipedFrostNonces,
                advancedMlsGroups = advancedMlsGroups,
                clearedCorruptMlsGroups = clearedCorruptMlsGroups,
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
            "UPDATE `FrostSigningSession` SET `stage` = ?, `failureReason` = ?, `stateAuthMac` = ? WHERE `id` = ?",
        ).use { updateSessionStmt ->
            connection.prepare(
                "UPDATE `FrostSigningItem` SET `nonceRandom` = ? WHERE `sessionId` = ? AND `itemIndex` = ?",
            ).use { updateItemStmt ->
                for (s in sessions) {
                    val items = mutableListOf<ItemRow>()
                    connection.prepare(
                        "SELECT `itemIndex`, `eventId`, `unsignedEventJson`, `nonceRandom`, `aggregatedNonce`, `signature` " +
                            "FROM `FrostSigningItem` WHERE `sessionId` = ? ORDER BY `itemIndex` ASC",
                    ).use { itemStmt ->
                        itemStmt.bindText(1, s.id)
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
                            updateItemStmt.bindLong(3, item.itemIndex.toLong())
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

    private fun advanceMlsSenderRatchets(
        connection: SQLiteConnection,
        cipher: DatabaseSecretCipher,
    ): Pair<Int, Int> {
        val rooms = mutableListOf<Pair<String, String>>()
        connection.prepare(
            "SELECT `id`, `mlsGroupState` FROM `ChatRoom` WHERE `mlsGroupState` IS NOT NULL",
        ).use { stmt ->
            while (stmt.step()) {
                rooms += stmt.getText(0) to stmt.getText(1)
            }
        }
        if (rooms.isEmpty()) {
            // Clear any orphaned sender ratchet rows just in case.
            connection.execSQL("DELETE FROM `MarmotSenderRatchet`")
            return 0 to 0
        }

        val ratchets = mutableMapOf<String, ByteArray>()
        connection.prepare("SELECT `chatRoomId`, `record` FROM `MarmotSenderRatchet`").use { stmt ->
            while (stmt.step()) {
                ratchets[stmt.getText(0)] = stmt.getBlob(1)
            }
        }

        var advanced = 0
        var clearedCorrupt = 0
        connection.prepare("UPDATE `ChatRoom` SET `mlsGroupState` = ? WHERE `id` = ?").use { updateRoomStmt ->
            connection.prepare("DELETE FROM `MarmotSenderRatchet` WHERE `chatRoomId` = ?").use { deleteRatchetStmt ->
                for ((roomId, encryptedState) in rooms) {
                    val plainStateHex = cipher.decryptText(encryptedState, "ChatRoom", "mlsGroupState", roomId)
                    val plainRatchetBytes = ratchets[roomId]?.let { enc ->
                        cipher.decryptBytes(enc, "MarmotSenderRatchet", "record", roomId)
                    }

                    val updatedStateHex = runCatching {
                        val decodedState = MlsGroupState.decodeTls(plainStateHex.hexToByteArray())
                        val group = MlsGroup.restore(decodedState, MarmotGroupPolicy)
                        if (plainRatchetBytes != null) {
                            OwnSenderRatchet.decodeTlsOrNull(plainRatchetBytes)?.let { ratchet ->
                                group.restoreOwnSenderRatchet(ratchet)
                            }
                        }
                        // Consume 1 application sender generation (discarding ciphertext) so any
                        // generation that could have been committed at C+1 is never reused.
                        group.encrypt(byteArrayOf(0))
                        group.saveState().encodeTls().toHex()
                    }.getOrNull()

                    updateRoomStmt.reset()
                    updateRoomStmt.clearBindings()
                    if (updatedStateHex != null) {
                        val reEncrypted = cipher.encryptText(updatedStateHex, "ChatRoom", "mlsGroupState", roomId)
                        updateRoomStmt.bindText(1, reEncrypted)
                        advanced++
                    } else {
                        // Fail safe on unreadable/corrupt MLS state so stale ratchet material cannot be reused.
                        updateRoomStmt.bindNull(1)
                        clearedCorrupt++
                    }
                    updateRoomStmt.bindText(2, roomId)
                    updateRoomStmt.step()

                    deleteRatchetStmt.reset()
                    deleteRatchetStmt.clearBindings()
                    deleteRatchetStmt.bindText(1, roomId)
                    deleteRatchetStmt.step()
                }
            }
        }
        return advanced to clearedCorrupt
    }
}
