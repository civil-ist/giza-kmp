package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage

data class ConfederationCeremonyIngressLimits(
    val proposalRows: Int = 1_024,
    val proposalBytes: Long = 32 * 1024 * 1024L,
    val globalRows: Int = 4_096,
    val globalBytes: Long = 64 * 1024 * 1024L,
)

@Dao
interface ConfederationCeremonyDao {
    @Query("SELECT * FROM ConfederationCeremony WHERE id = :id")
    suspend fun getCeremony(id: String): ConfederationCeremony?

    @Query("SELECT * FROM ConfederationCeremony WHERE id = :id")
    fun observeCeremony(id: String): Flow<ConfederationCeremony?>

    /** The newest ceremony for a proposal on this device: one per proposal is what runs. */
    @Query("SELECT * FROM ConfederationCeremony WHERE proposalId = :proposalId ORDER BY attempt DESC, createdAt DESC LIMIT 1")
    suspend fun getLatestForProposal(proposalId: HexKey): ConfederationCeremony?

    @Query("SELECT * FROM ConfederationCeremony WHERE proposalId = :proposalId ORDER BY attempt DESC, createdAt DESC LIMIT 1")
    fun observeLatestForProposal(proposalId: HexKey): Flow<ConfederationCeremony?>

    @Query("SELECT * FROM ConfederationCeremony WHERE userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED')")
    suspend fun getRunning(userPublicKey: HexKey): List<ConfederationCeremony>

    @Query("SELECT id FROM ConfederationCeremony WHERE userPublicKey = :userPublicKey AND stage = 'COMPLETE' ORDER BY createdAt ASC")
    suspend fun getCompletedIds(userPublicKey: HexKey): List<String>

    @Upsert
    suspend fun upsert(ceremony: ConfederationCeremony)

    @Query("SELECT * FROM ConfederationCeremonyMessage WHERE sessionId = :sessionId")
    suspend fun getMessages(sessionId: String): List<ConfederationCeremonyMessage>

    @Query("SELECT * FROM ConfederationCeremonyMessage WHERE sessionId = :sessionId")
    fun observeMessages(sessionId: String): Flow<List<ConfederationCeremonyMessage>>

    @Query("SELECT * FROM ConfederationCeremonyMessage WHERE sessionId = :sessionId AND senderPublicKey = :sender AND kind = :kind")
    suspend fun getMessage(sessionId: String, sender: HexKey, kind: Kind): ConfederationCeremonyMessage?

    /** Once per sender and kind: a person's message for a step is the same bytes every time it is sent. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: ConfederationCeremonyMessage): Long

    @Transaction
    suspend fun insertMessageOrConflict(message: ConfederationCeremonyMessage): ConfederationCeremonyMessage? {
        if (insertMessage(message) != -1L) return null
        return getMessage(message.sessionId, message.senderPublicKey, message.kind)
            ?.takeIf { it.payload != message.payload }
    }

    @Query("SELECT * FROM Confederation WHERE id = :id")
    suspend fun getConfederation(id: HexKey): mobi.giza.compose.database.model.Confederation?

    @Query("SELECT * FROM Confederation WHERE proposalId = :proposalId")
    suspend fun getConfederationForProposal(proposalId: HexKey): mobi.giza.compose.database.model.Confederation?

    @Query("SELECT * FROM Confederation ORDER BY createdAt DESC")
    fun observeConfederations(): Flow<List<mobi.giza.compose.database.model.Confederation>>

    @Query("SELECT c.* FROM Confederation c JOIN ConfederationMember m ON m.confederationId = c.id WHERE m.groupPublicKey = :groupPublicKey ORDER BY c.createdAt DESC")
    fun observeConfederationsOf(groupPublicKey: HexKey): Flow<List<mobi.giza.compose.database.model.Confederation>>

    /** The confederations this device holds a record of that [groupPublicKey] is a member of. */
    @Query("SELECT confederationId FROM ConfederationMember WHERE groupPublicKey = :groupPublicKey")
    suspend fun getConfederationIdsOfGroup(groupPublicKey: HexKey): List<HexKey>

    @Upsert
    suspend fun upsertConfederation(confederation: mobi.giza.compose.database.model.Confederation)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<mobi.giza.compose.database.model.ConfederationMember>)

    @Query("SELECT * FROM ConfederationSigningAttempt WHERE id = :id")
    suspend fun getAttempt(id: String): mobi.giza.compose.database.model.ConfederationSigningAttempt?

    @Query("SELECT * FROM ConfederationSigningAttempt WHERE confederationId = :confederationId AND id = :id")
    suspend fun getAttempt(confederationId: HexKey, id: String): mobi.giza.compose.database.model.ConfederationSigningAttempt?

    @Query("SELECT * FROM ConfederationSigningAttempt WHERE id = :id")
    fun observeAttempt(id: String): Flow<mobi.giza.compose.database.model.ConfederationSigningAttempt?>

    @Query("SELECT * FROM ConfederationSigningAttempt WHERE confederationId = :confederationId ORDER BY createdAt DESC")
    fun observeAttempts(confederationId: HexKey): Flow<List<mobi.giza.compose.database.model.ConfederationSigningAttempt>>

    /** Every attempt [userPublicKey]'s device holds for [confederationId], oldest first. */
    @Query("SELECT * FROM ConfederationSigningAttempt WHERE confederationId = :confederationId AND userPublicKey = :userPublicKey ORDER BY createdAt ASC")
    suspend fun getAttempts(confederationId: HexKey, userPublicKey: HexKey): List<mobi.giza.compose.database.model.ConfederationSigningAttempt>

    @Query("SELECT * FROM ConfederationSigningAttempt WHERE userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED')")
    suspend fun getRunningAttempts(userPublicKey: HexKey): List<mobi.giza.compose.database.model.ConfederationSigningAttempt>

    @Upsert
    suspend fun upsertAttempt(attempt: mobi.giza.compose.database.model.ConfederationSigningAttempt)

    @Query("SELECT * FROM ConfederationSigningMessage WHERE attemptId = :attemptId AND senderPublicKey = :sender AND kind = :kind")
    suspend fun getSigningMessage(attemptId: String, sender: HexKey, kind: Kind): mobi.giza.compose.database.model.ConfederationSigningMessage?

    @Query("SELECT * FROM ConfederationSigningMessage WHERE attemptId = :attemptId")
    suspend fun getSigningMessages(attemptId: String): List<mobi.giza.compose.database.model.ConfederationSigningMessage>

    @Query("SELECT * FROM ConfederationSigningMessage WHERE attemptId = :attemptId")
    fun observeSigningMessages(attemptId: String): Flow<List<mobi.giza.compose.database.model.ConfederationSigningMessage>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSigningMessage(message: mobi.giza.compose.database.model.ConfederationSigningMessage): Long

    /** Files a signing message heard by any path; a repeat changes nothing. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHeard(heard: mobi.giza.compose.database.model.ConfederationSigningHeard): Long

    @Query("SELECT * FROM ConfederationSigningHeard WHERE sessionId = :sessionId ORDER BY heardAt ASC, kind ASC")
    suspend fun getHeardForSession(sessionId: String): List<mobi.giza.compose.database.model.ConfederationSigningHeard>

    @Query("SELECT * FROM ConfederationSigningHeard WHERE confederationId = :confederationId AND sessionId = :sessionId ORDER BY heardAt ASC, kind ASC")
    suspend fun getHeardForSession(confederationId: HexKey, sessionId: String): List<mobi.giza.compose.database.model.ConfederationSigningHeard>

    /** Heard signing proposals that have not yet opened a local attempt on this device. */
    @Query(
        "SELECT h.* FROM ConfederationSigningHeard h WHERE h.kind = :proposalKind AND NOT EXISTS " +
            "(SELECT 1 FROM ConfederationSigningAttempt a WHERE a.id = h.sessionId AND a.confederationId = h.confederationId) ORDER BY h.heardAt ASC"
    )
    suspend fun getUnopenedHeardProposals(proposalKind: Kind): List<mobi.giza.compose.database.model.ConfederationSigningHeard>

    /**
     * Forgets what was heard for attempts that have ended here, and, heard before [cutoff], what
     * belongs to no attempt this device holds. Returns how many went.
     */
    @Query(
        "DELETE FROM ConfederationSigningHeard WHERE " +
            "EXISTS (SELECT 1 FROM ConfederationSigningAttempt a WHERE a.id = sessionId " +
            "AND a.confederationId = ConfederationSigningHeard.confederationId AND a.stage IN ('COMPLETE', 'FAILED')) " +
            "OR (heardAt < :cutoff AND (sessionId IS NULL OR NOT EXISTS " +
            "(SELECT 1 FROM ConfederationSigningAttempt a WHERE a.id = sessionId " +
            "AND a.confederationId = ConfederationSigningHeard.confederationId)))"
    )
    suspend fun sweepHeard(cutoff: kotlin.time.Instant): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCeremonyHeardRow(heard: mobi.giza.compose.database.model.ConfederationCeremonyHeard): Long

    @Transaction
    suspend fun insertCeremonyHeard(
        heard: mobi.giza.compose.database.model.ConfederationCeremonyHeard,
        limits: ConfederationCeremonyIngressLimits = ConfederationCeremonyIngressLimits(),
    ): Long {
        if (getCeremonyHeard(heard.id) != null) return -1
        val bytes = heard.eventJson.encodeToByteArray().size.toLong()
        if (bytes > minOf(limits.proposalBytes, limits.globalBytes)) return -1
        val inserted = insertCeremonyHeardRow(heard)
        if (inserted < 0) return inserted
        pruneCeremonyHeardProposal(heard.proposalId, limits.proposalRows, limits.proposalBytes)
        pruneCeremonyHeardGlobal(limits.globalRows, limits.globalBytes)
        if (getCeremonyHeard(heard.id) == null) return -1
        if (ceremonyHeardProposalCount(heard.proposalId) > limits.proposalRows ||
            ceremonyHeardProposalBytes(heard.proposalId) > limits.proposalBytes ||
            ceremonyHeardGlobalCount() > limits.globalRows || ceremonyHeardGlobalBytes() > limits.globalBytes
        ) {
            deleteCeremonyHeard(heard.id)
            return -1
        }
        return inserted
    }

    @Query("SELECT * FROM ConfederationCeremonyHeard WHERE id = :id")
    suspend fun getCeremonyHeard(id: HexKey): mobi.giza.compose.database.model.ConfederationCeremonyHeard?

    @Query("SELECT COUNT(*) FROM ConfederationCeremonyHeard WHERE proposalId = :proposalId")
    suspend fun ceremonyHeardProposalCount(proposalId: HexKey): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(eventJson AS BLOB))), 0) FROM ConfederationCeremonyHeard WHERE proposalId = :proposalId")
    suspend fun ceremonyHeardProposalBytes(proposalId: HexKey): Long

    @Query("SELECT COUNT(*) FROM ConfederationCeremonyHeard")
    suspend fun ceremonyHeardGlobalCount(): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(eventJson AS BLOB))), 0) FROM ConfederationCeremonyHeard")
    suspend fun ceremonyHeardGlobalBytes(): Long

    @Query("SELECT DISTINCT proposalId FROM ConfederationCeremonyHeard")
    suspend fun getCeremonyHeardProposalIds(): List<HexKey>

    @Query(
        "SELECT id FROM ConfederationCeremonyHeard h WHERE h.proposalId = :proposalId AND NOT EXISTS " +
            "(SELECT 1 FROM ConfederationCeremony c WHERE c.id = h.sessionId AND c.stage NOT IN ('COMPLETE', 'FAILED')) " +
            "ORDER BY CASE WHEN EXISTS (SELECT 1 FROM ConfederationCeremony c WHERE c.id = h.sessionId) THEN 0 ELSE 1 END, " +
            "h.heardAt DESC, h.id DESC LIMIT 1"
    )
    suspend fun nextProposalCeremonyHeardToEvict(proposalId: HexKey): HexKey?

    @Query(
        "SELECT id FROM ConfederationCeremonyHeard h WHERE NOT EXISTS " +
            "(SELECT 1 FROM ConfederationCeremony c WHERE c.id = h.sessionId AND c.stage NOT IN ('COMPLETE', 'FAILED')) " +
            "ORDER BY CASE WHEN EXISTS (SELECT 1 FROM ConfederationCeremony c WHERE c.id = h.sessionId) THEN 0 ELSE 1 END, " +
            "h.heardAt DESC, h.id DESC LIMIT 1"
    )
    suspend fun nextGlobalCeremonyHeardToEvict(): HexKey?

    @Query("DELETE FROM ConfederationCeremonyHeard WHERE id = :id")
    suspend fun deleteCeremonyHeard(id: HexKey): Int

    @Query("DELETE FROM ConfederationCeremonyHeard WHERE proposalId = :proposalId AND pubKey NOT IN (:people)")
    suspend fun deleteCeremonyHeardOutsideRoster(proposalId: HexKey, people: List<HexKey>): Int

    private suspend fun pruneCeremonyHeardProposal(proposalId: HexKey, maxRows: Int, maxBytes: Long): Int {
        var removed = 0
        while (ceremonyHeardProposalCount(proposalId) > maxRows || ceremonyHeardProposalBytes(proposalId) > maxBytes) {
            val id = nextProposalCeremonyHeardToEvict(proposalId) ?: break
            removed += deleteCeremonyHeard(id)
        }
        return removed
    }

    private suspend fun pruneCeremonyHeardGlobal(maxRows: Int, maxBytes: Long): Int {
        var removed = 0
        while (ceremonyHeardGlobalCount() > maxRows || ceremonyHeardGlobalBytes() > maxBytes) {
            val id = nextGlobalCeremonyHeardToEvict() ?: break
            removed += deleteCeremonyHeard(id)
        }
        return removed
    }

    @Transaction
    suspend fun pruneCeremonyHeard(limits: ConfederationCeremonyIngressLimits = ConfederationCeremonyIngressLimits()): Int {
        var removed = 0
        getCeremonyHeardProposalIds().forEach { removed += pruneCeremonyHeardProposal(it, limits.proposalRows, limits.proposalBytes) }
        return removed + pruneCeremonyHeardGlobal(limits.globalRows, limits.globalBytes)
    }

    @Query("SELECT * FROM ConfederationCeremonyHeard WHERE sessionId = :sessionId ORDER BY heardAt ASC, kind ASC")
    suspend fun getCeremonyHeardForSession(sessionId: String): List<mobi.giza.compose.database.model.ConfederationCeremonyHeard>

    /**
     * Changes whenever a ceremony message is heard or a ceremony ends: what the device's own join
     * looks again on, for a retry somebody else started (docs/confederation-auto-join.md).
     */
    @Query(
        "SELECT (SELECT COUNT(*) FROM ConfederationCeremonyHeard) + " +
            "(SELECT COUNT(*) FROM ConfederationCeremony WHERE stage IN ('COMPLETE', 'FAILED'))"
    )
    fun observeCeremonyActivity(): Flow<Int>

    @Query("SELECT * FROM ConfederationCeremonyHeard WHERE proposalId = :proposalId ORDER BY heardAt ASC, kind ASC")
    suspend fun getCeremonyHeardForProposal(proposalId: HexKey): List<mobi.giza.compose.database.model.ConfederationCeremonyHeard>

    /**
     * Forgets what was heard for ceremonies that have ended here, and, heard before [cutoff], what
     * belongs to no ceremony this device holds. Returns how many went.
     */
    @Query(
        "DELETE FROM ConfederationCeremonyHeard WHERE " +
            "sessionId IN (SELECT id FROM ConfederationCeremony WHERE stage IN ('COMPLETE', 'FAILED')) " +
            "OR (heardAt < :cutoff AND sessionId NOT IN (SELECT id FROM ConfederationCeremony))"
    )
    suspend fun sweepCeremonyHeard(cutoff: kotlin.time.Instant): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCarryRow(carry: mobi.giza.compose.database.model.ConfederationCarry): Long

    @Transaction
    suspend fun insertCarry(
        carry: mobi.giza.compose.database.model.ConfederationCarry,
        limits: ConfederationCeremonyIngressLimits = ConfederationCeremonyIngressLimits(),
    ): Long {
        if (getCarry(carry.eventId, carry.groupRoomId, carry.direction) != null) return -1
        if (carry.scope != mobi.giza.compose.database.model.ConfederationCarry.CEREMONY) return insertCarryRow(carry)
        val bytes = carry.eventJson.encodeToByteArray().size.toLong()
        if (bytes > minOf(limits.proposalBytes, limits.globalBytes)) return -1
        val inserted = insertCarryRow(carry)
        if (inserted < 0) return inserted
        pruneCarryProposal(carry.confederationId, limits.proposalRows, limits.proposalBytes)
        pruneCarryGlobal(limits.globalRows, limits.globalBytes)
        if (getCarry(carry.eventId, carry.groupRoomId, carry.direction) == null) return -1
        if (carryProposalCount(carry.confederationId) > limits.proposalRows || carryProposalBytes(carry.confederationId) > limits.proposalBytes ||
            carryGlobalCount() > limits.globalRows || carryGlobalBytes() > limits.globalBytes
        ) {
            deleteCarry(carry.eventId, carry.groupRoomId, carry.direction)
            return -1
        }
        return inserted
    }

    @Query("SELECT * FROM ConfederationCarry WHERE eventId = :eventId AND groupRoomId = :groupRoomId AND direction = :direction")
    suspend fun getCarry(eventId: HexKey, groupRoomId: String, direction: String): mobi.giza.compose.database.model.ConfederationCarry?

    @Query("DELETE FROM ConfederationCarry WHERE eventId = :eventId AND groupRoomId = :groupRoomId AND direction = :direction AND doneAt IS NULL")
    suspend fun deletePendingCarry(eventId: HexKey, groupRoomId: String, direction: String): Int

    @Query("DELETE FROM ConfederationCarry WHERE eventId = :eventId AND groupRoomId = :groupRoomId AND direction = :direction")
    suspend fun deleteCarry(eventId: HexKey, groupRoomId: String, direction: String): Int

    @Query("SELECT COUNT(*) FROM ConfederationCarry WHERE scope = 'CEREMONY' AND confederationId = :proposalId")
    suspend fun carryProposalCount(proposalId: HexKey): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(eventJson AS BLOB))), 0) FROM ConfederationCarry WHERE scope = 'CEREMONY' AND confederationId = :proposalId")
    suspend fun carryProposalBytes(proposalId: HexKey): Long

    @Query("SELECT COUNT(*) FROM ConfederationCarry WHERE scope = 'CEREMONY'")
    suspend fun carryGlobalCount(): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(eventJson AS BLOB))), 0) FROM ConfederationCarry WHERE scope = 'CEREMONY'")
    suspend fun carryGlobalBytes(): Long

    @Query("SELECT DISTINCT confederationId FROM ConfederationCarry WHERE scope = 'CEREMONY'")
    suspend fun getCarryProposalIds(): List<HexKey>

    @Query(
        "SELECT c.* FROM ConfederationCarry c WHERE c.scope = 'CEREMONY' AND c.confederationId = :proposalId AND NOT (" +
            "c.doneAt IS NULL AND EXISTS (SELECT 1 FROM ConfederationCeremony r WHERE r.proposalId = c.confederationId " +
            "AND r.stage NOT IN ('COMPLETE', 'FAILED'))) ORDER BY CASE WHEN c.doneAt IS NOT NULL THEN 0 ELSE 1 END, " +
            "c.dueAt DESC, c.eventId DESC, c.groupRoomId DESC, c.direction DESC LIMIT 1"
    )
    suspend fun nextProposalCarryToEvict(proposalId: HexKey): mobi.giza.compose.database.model.ConfederationCarry?

    @Query(
        "SELECT c.* FROM ConfederationCarry c WHERE c.scope = 'CEREMONY' AND NOT (" +
            "c.doneAt IS NULL AND EXISTS (SELECT 1 FROM ConfederationCeremony r WHERE r.proposalId = c.confederationId " +
            "AND r.stage NOT IN ('COMPLETE', 'FAILED'))) ORDER BY CASE WHEN c.doneAt IS NOT NULL THEN 0 ELSE 1 END, " +
            "c.dueAt DESC, c.eventId DESC, c.groupRoomId DESC, c.direction DESC LIMIT 1"
    )
    suspend fun nextGlobalCarryToEvict(): mobi.giza.compose.database.model.ConfederationCarry?

    private suspend fun pruneCarryProposal(proposalId: HexKey, maxRows: Int, maxBytes: Long): Int {
        var removed = 0
        while (carryProposalCount(proposalId) > maxRows || carryProposalBytes(proposalId) > maxBytes) {
            val row = nextProposalCarryToEvict(proposalId) ?: break
            removed += deleteCarry(row.eventId, row.groupRoomId, row.direction)
        }
        return removed
    }

    private suspend fun pruneCarryGlobal(maxRows: Int, maxBytes: Long): Int {
        var removed = 0
        while (carryGlobalCount() > maxRows || carryGlobalBytes() > maxBytes) {
            val row = nextGlobalCarryToEvict() ?: break
            removed += deleteCarry(row.eventId, row.groupRoomId, row.direction)
        }
        return removed
    }

    @Transaction
    suspend fun pruneCarries(limits: ConfederationCeremonyIngressLimits = ConfederationCeremonyIngressLimits()): Int {
        var removed = 0
        getCarryProposalIds().forEach { removed += pruneCarryProposal(it, limits.proposalRows, limits.proposalBytes) }
        return removed + pruneCarryGlobal(limits.globalRows, limits.globalBytes)
    }

    @Query("UPDATE ConfederationCarry SET doneAt = :at WHERE eventId = :eventId AND groupRoomId = :groupRoomId AND direction = :direction AND doneAt IS NULL")
    suspend fun finishCarry(eventId: HexKey, groupRoomId: String, direction: String, at: kotlin.time.Instant): Int

    @Query("SELECT * FROM ConfederationCarry WHERE doneAt IS NULL AND dueAt <= :now ORDER BY dueAt ASC")
    suspend fun getDueCarries(now: kotlin.time.Instant): List<mobi.giza.compose.database.model.ConfederationCarry>

    /**
     * A ceremony's messages that this device's groups owe the other groups' inboxes and that nobody has
     * been seen carrying yet (docs/confederation-dkg-inboxes.md, Phase 6): what its screen says is
     * still waiting to cross.
     */
    @Query("SELECT * FROM ConfederationCarry WHERE scope = 'CEREMONY' AND confederationId = :proposalId AND direction = 'OUT' AND doneAt IS NULL")
    fun observeCeremonyCarriesWaiting(proposalId: HexKey): Flow<List<mobi.giza.compose.database.model.ConfederationCarry>>

    @Query("SELECT * FROM ConfederationCarry WHERE groupRoomId = :groupRoomId")
    suspend fun getCarries(groupRoomId: String): List<mobi.giza.compose.database.model.ConfederationCarry>

    @Query(
        "DELETE FROM ConfederationCarry WHERE doneAt IS NOT NULL AND " +
            "((scope = 'CEREMONY' AND doneAt < :ceremonyCutoff) OR (scope != 'CEREMONY' AND doneAt < :signingCutoff))"
    )
    suspend fun sweepCarries(signingCutoff: kotlin.time.Instant, ceremonyCutoff: kotlin.time.Instant): Int
}
