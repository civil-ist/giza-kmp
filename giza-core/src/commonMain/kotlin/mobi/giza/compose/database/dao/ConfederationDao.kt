package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationInvitee
import mobi.giza.compose.database.model.ConfederationSigning
import mobi.giza.compose.nostr.confederation.ConfederationKinds

@Dao
abstract class ConfederationDao {
    @Query("SELECT * FROM ConfederationEvent WHERE id = :id")
    abstract suspend fun getEvent(id: HexKey): ConfederationEvent?

    /** A proposal and everything said about it. */
    @Query("SELECT * FROM ConfederationEvent WHERE proposalId = :proposalId ORDER BY eventCreatedAt ASC, id ASC")
    abstract suspend fun getEventsForProposal(proposalId: HexKey): List<ConfederationEvent>

    @Query("SELECT * FROM ConfederationEvent WHERE proposalId = :proposalId ORDER BY eventCreatedAt ASC, id ASC")
    abstract fun observeEventsForProposal(proposalId: HexKey): Flow<List<ConfederationEvent>>

    /** Every proposal naming [groupPublicKey], its own included, newest first. */
    @Query(
        "SELECT e.* FROM ConfederationEvent e JOIN ConfederationInvitee i ON i.proposalId = e.id " +
            "WHERE i.groupPublicKey = :groupPublicKey AND e.kind = ${ConfederationKinds.PROPOSAL} " +
            "ORDER BY e.eventCreatedAt DESC, e.id DESC"
    )
    abstract fun observeProposalsNaming(groupPublicKey: HexKey): Flow<List<ConfederationEvent>>

    @Query(
        "SELECT e.* FROM ConfederationEvent e JOIN ConfederationInvitee i ON i.proposalId = e.id " +
            "WHERE i.groupPublicKey = :groupPublicKey AND e.kind = ${ConfederationKinds.PROPOSAL} " +
            "ORDER BY e.eventCreatedAt DESC, e.id DESC"
    )
    abstract suspend fun getProposalsNaming(groupPublicKey: HexKey): List<ConfederationEvent>

    /** Every proposal naming [groupPublicKey] and everything said about each, as it changes. */
    @Query(
        "SELECT * FROM ConfederationEvent WHERE proposalId IN " +
            "(SELECT proposalId FROM ConfederationInvitee WHERE groupPublicKey = :groupPublicKey) " +
            "ORDER BY eventCreatedAt ASC, id ASC"
    )
    abstract fun observeEventsNaming(groupPublicKey: HexKey): Flow<List<ConfederationEvent>>

    /** Every proposal this device holds, for the relay filter and the coordinator's sweep. */
    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.PROPOSAL} ORDER BY eventCreatedAt DESC, id DESC")
    abstract suspend fun getProposals(): List<ConfederationEvent>

    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.PROPOSAL} ORDER BY eventCreatedAt DESC, id DESC")
    abstract fun observeProposals(): Flow<List<ConfederationEvent>>

    /** Files an event once. An id is the hash of the event, so a second copy is the same one. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertEvent(event: ConfederationEvent): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertInvitees(invitees: List<ConfederationInvitee>)

    /** Files [event] and, for a proposal, the groups it names. Whether it was new. */
    @Transaction
    open suspend fun record(event: ConfederationEvent, invitees: List<HexKey> = emptyList()): Boolean {
        val inserted = insertEvent(event) != -1L
        if (invitees.isNotEmpty()) insertInvitees(invitees.map { ConfederationInvitee(event.id, it) })
        return inserted
    }

    /** Events this device signed for and still owes to relays (D9), oldest first. */
    @Query("SELECT * FROM ConfederationEvent WHERE ownSessionId IS NOT NULL AND publishedAt IS NULL ORDER BY eventCreatedAt ASC, id ASC")
    abstract fun observeUnpublished(): Flow<List<ConfederationEvent>>

    @Query("UPDATE ConfederationEvent SET ownSessionId = :sessionId WHERE id = :id AND ownSessionId IS NULL")
    abstract suspend fun markOwn(id: HexKey, sessionId: String)

    @Query("UPDATE ConfederationEvent SET publishedAt = :at WHERE id = :id")
    abstract suspend fun markPublished(id: HexKey, at: kotlin.time.Instant)

    /** Everything filed about [confederationId]'s profile: changes, answers, vouchers, signed kind:0s. */
    @Query("SELECT * FROM ConfederationEvent WHERE confederationId = :confederationId ORDER BY eventCreatedAt ASC, id ASC")
    abstract suspend fun getEventsForConfederation(confederationId: HexKey): List<ConfederationEvent>

    @Query("SELECT * FROM ConfederationEvent WHERE confederationId = :confederationId ORDER BY eventCreatedAt ASC, id ASC")
    abstract fun observeEventsForConfederation(confederationId: HexKey): Flow<List<ConfederationEvent>>

    @Query("DELETE FROM ConfederationEvent WHERE id = :id")
    abstract suspend fun deleteEvent(id: HexKey)

    /** The posts [confederationId] has signed that this device holds, newest first (docs/confederation-room-removal.md, D8). */
    @Query("SELECT * FROM ConfederationEvent WHERE confederationId = :confederationId AND kind = 1 ORDER BY eventCreatedAt DESC, id DESC")
    abstract fun observePosts(confederationId: HexKey): Flow<List<ConfederationEvent>>

    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.CHARTER} AND pubKey = :confederationId")
    abstract suspend fun getChartersOf(confederationId: HexKey): List<ConfederationEvent>

    /** The charters [confederationId] has signed that this device holds. */
    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.CHARTER} AND pubKey = :confederationId")
    abstract fun observeChartersOf(confederationId: HexKey): Flow<List<ConfederationEvent>>

    /** Every confederation that has signed a charter this device holds. */
    @Query("SELECT DISTINCT pubKey FROM ConfederationEvent WHERE kind = ${ConfederationKinds.CHARTER}")
    abstract fun observeCharterAuthors(): Flow<List<HexKey>>

    /** The charters [confederationId] has signed that this device holds, newest first. */
    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.CHARTER} AND pubKey = :confederationId ORDER BY eventCreatedAt DESC, id DESC")
    abstract suspend fun getCharters(confederationId: HexKey): List<ConfederationEvent>

    /** Every charter naming [groupPublicKey] among its groups that this device holds, newest first. */
    @Query(
        "SELECT e.* FROM ConfederationEvent e JOIN ConfederationInvitee i ON i.proposalId = e.id " +
            "WHERE i.groupPublicKey = :groupPublicKey AND e.kind = ${ConfederationKinds.CHARTER} " +
            "ORDER BY e.eventCreatedAt DESC, e.id DESC"
    )
    abstract suspend fun getChartersNaming(groupPublicKey: HexKey): List<ConfederationEvent>

    /** Every profile change this device holds, for the follow-through's sweep. */
    @Query("SELECT * FROM ConfederationEvent WHERE kind = ${ConfederationKinds.CHANGE} ORDER BY eventCreatedAt DESC, id DESC")
    abstract suspend fun getChanges(): List<ConfederationEvent>

    @Query("SELECT * FROM ConfederationSigning WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey")
    abstract suspend fun getSigning(sessionId: String, userPublicKey: HexKey): ConfederationSigning?

    @Upsert
    abstract suspend fun upsertSigning(signing: ConfederationSigning)
}
