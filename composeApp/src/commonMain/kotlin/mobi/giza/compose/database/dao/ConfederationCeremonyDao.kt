package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage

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

    /** Heard signing proposals that have not yet opened a local attempt on this device. */
    @Query("SELECT * FROM ConfederationSigningHeard WHERE kind = :proposalKind AND sessionId NOT IN (SELECT id FROM ConfederationSigningAttempt) ORDER BY heardAt ASC")
    suspend fun getUnopenedHeardProposals(proposalKind: Kind): List<mobi.giza.compose.database.model.ConfederationSigningHeard>

    /**
     * Forgets what was heard for attempts that have ended here, and, heard before [cutoff], what
     * belongs to no attempt this device holds. Returns how many went.
     */
    @Query(
        "DELETE FROM ConfederationSigningHeard WHERE " +
            "sessionId IN (SELECT id FROM ConfederationSigningAttempt WHERE stage IN ('COMPLETE', 'FAILED')) " +
            "OR (heardAt < :cutoff AND (sessionId IS NULL OR sessionId NOT IN (SELECT id FROM ConfederationSigningAttempt)))"
    )
    suspend fun sweepHeard(cutoff: kotlin.time.Instant): Int

    /** Files a key ceremony message heard by any path; a repeat changes nothing (docs/confederation-dkg-inboxes.md, Phase 2). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCeremonyHeard(heard: mobi.giza.compose.database.model.ConfederationCeremonyHeard): Long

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
    suspend fun insertCarry(carry: mobi.giza.compose.database.model.ConfederationCarry): Long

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

    /** Forgets what was carried, or seen carried, before [cutoff]. */
    @Query("DELETE FROM ConfederationCarry WHERE doneAt IS NOT NULL AND doneAt < :cutoff")
    suspend fun sweepCarries(cutoff: kotlin.time.Instant): Int
}
