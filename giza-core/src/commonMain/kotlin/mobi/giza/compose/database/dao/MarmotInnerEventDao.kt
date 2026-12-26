package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.nostr.groupdm.GroupDmManifest
import kotlinx.coroutines.flow.Flow

@Dao
interface MarmotInnerEventDao {

    /**
     * Everything this key has queued for the group and not yet sent, oldest first.
     *
     * A backlog, not a head. The only exit from this queue is a successful send: the
     * row is stamped with the group event it became, in the same transaction that
     * writes that event. So a row that cannot be sent does not leave, and while the
     * notary was handed one row at a time that row *was* the queue -- a message that
     * will never encrypt (a room whose MLS state is gone, a direct message to a key
     * that is no longer a member) sat at the head and every message queued behind it
     * waited on it forever. Not just in its own room, either: the filter is the
     * sender's key, so one wedged room silenced every group this device belongs to.
     * Nothing reports it; the messages simply stay unsealed, which is what they are.
     *
     * Handing over the whole backlog lets the caller fail one row without losing the
     * rest. It must still work through them in order and one at a time: each send
     * ratchets the room's MLS state forward and saves it, and the next send in that
     * room is encrypted against what the last one left behind.
     *
     * `id` breaks the tie because `createdAt` is stored to the second and a burst of
     * sends shares one. Ordering that is only ever "some row with this timestamp"
     * would let two passes disagree about what comes next.
     */
    @Query(
        "SELECT * FROM MarmotInnerEvent WHERE publicKey = :publicKey AND marmotGroupEventId IS NULL " +
            "AND deletedAt IS NULL AND viewedAt IS NULL ORDER BY createdAt ASC, id ASC"
    )
    fun observeUnprocessedMarmotInnerEvents(publicKey: String): Flow<List<MarmotInnerEvent>>

    @Upsert
    suspend fun upsert(marmotInnerEvent: MarmotInnerEvent)

    /**
     * One row by its id, for a caller that has to know whether an id is taken
     * before it writes one.
     *
     * An outbound row's id is a hash over the fields the rumor will be assembled
     * from, `created_at` among them and stored to the second -- so re-publishing
     * the same message inside the same second as the first copy computes the
     * same id. Upserting it would put an already-sent row back on the queue with
     * `marmotGroupEventId` cleared, which double-sends it and loses its mapping
     * to the group event it became. `FrostSigningManager.broadcast` checks here
     * first.
     */
    @Query("SELECT * FROM MarmotInnerEvent WHERE id = :id")
    suspend fun getById(id: String): MarmotInnerEvent?

    @Query(
        "SELECT publicKey FROM MarmotInnerEvent WHERE marmotGroupEventId = :groupEventId " +
            "AND kind = :kind LIMIT 1"
    )
    suspend fun getPublicKeyByGroupEventIdAndKind(groupEventId: HexKey, kind: Int): HexKey?

    /**
     * A room's inner events of the given kinds, oldest first.
     *
     * Used to replay a protocol backlog: a session's messages are stored as they
     * decrypt, but one that arrives before the proposal opening its session has
     * nowhere to be filed at the time.
     */
    @Query("SELECT * FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind IN (:kinds) ORDER BY createdAt ASC")
    suspend fun getByChatRoomAndKinds(chatRoomId: String, kinds: List<Int>): List<MarmotInnerEvent>

    @Query(
        "SELECT * FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind IN (:kinds) " +
            "AND deletedAt IS NULL AND directMessageRecipientPublicKey IS NULL ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getExportableByChatRoomAndKinds(chatRoomId: String, kinds: List<Int>): List<MarmotInnerEvent>

    @Query(
        "SELECT MAX(createdAt) FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind IN (:kinds) " +
            "AND deletedAt IS NULL AND directMessageRecipientPublicKey IS NULL"
    )
    suspend fun newestCreatedAtByChatRoomAndKinds(chatRoomId: String, kinds: List<Int>): Instant?

    /**
     * How many of a room's inner events are of the given kinds, as it changes: what the group's Lightning
     * node watches to answer an invoice request the moment one arrives, rather than at its next poll.
     */
    @Query("SELECT COUNT(*) FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind IN (:kinds)")
    fun observeCountByChatRoomAndKinds(chatRoomId: String, kinds: List<Int>): Flow<Int>

    @Query("SELECT * FROM MarmotInnerEvent WHERE kind IN (:kinds) ORDER BY createdAt ASC")
    suspend fun getByKinds(kinds: List<Int>): List<MarmotInnerEvent>

    @Query("SELECT COUNT(*) FROM MarmotInnerEvent WHERE kind IN (:kinds)")
    fun observeCountByKinds(kinds: List<Int>): Flow<Int>

    @Query("SELECT DISTINCT marmotGroupEventId FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL")
    suspend fun getMarmotGroupEventIdsByChatRoomId(chatRoomId: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM MarmotInnerEvent WHERE marmotGroupEventId = :marmotGroupEventId)")
    suspend fun existsForMarmotGroupEventId(marmotGroupEventId: String): Boolean

    @Query("DELETE FROM MarmotInnerEvent WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        "DELETE FROM MarmotInnerEvent WHERE publicKey = :publicKey AND kind = :kind " +
            "AND marmotGroupEventId IS NULL"
    )
    suspend fun deleteUnpublishedByPublicKeyAndKind(publicKey: HexKey, kind: Int): Int

    @Query(
        "DELETE FROM MarmotInnerEvent WHERE id = :id AND publicKey = :publicKey AND kind = :kind " +
            "AND marmotGroupEventId IS NULL"
    )
    suspend fun deleteUnpublishedByIdAndPublicKeyAndKind(id: HexKey, publicKey: HexKey, kind: Int): Int

    /** Irreversibly removes purged inner payloads without breaking replay foreign keys. */
    @Query("UPDATE MarmotInnerEvent SET content = '', tags = '[]' WHERE id IN (:ids)")
    suspend fun sanitizePayloadsByIds(ids: List<String>): Int

    /** Removes duplicate encrypted outer copies while retaining ids for sync bookkeeping. */
    @Query("UPDATE NostrEvent SET content = '' WHERE id IN (:ids)")
    suspend fun sanitizeOuterNostrEventsByIds(ids: List<String>): Int

    @Query("UPDATE MarmotGroupEvent SET encryptedContent = '' WHERE id IN (:ids)")
    suspend fun sanitizeOuterGroupEventsByIds(ids: List<String>): Int

    @Query(
        "SELECT * FROM MarmotInnerEvent WHERE kind = :proposalKind " +
            "AND tags LIKE '%' || :sessionId || '%' ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getGroupDmProposals(sessionId: String, proposalKind: Int): List<MarmotInnerEvent>

    @Query("UPDATE MarmotGroupEvent SET encryptedContent = '' WHERE id = :groupEventId")
    suspend fun blankGroupEventPayload(groupEventId: String): Int

    @Query("UPDATE NostrEvent SET content = '' WHERE id = :groupEventId")
    suspend fun blankNostrEventPayload(groupEventId: String): Int

    @Transaction
    suspend fun sanitizeGroupDmProposals(sessionId: String, proposalKind: Int, at: Instant): Int {
        val proposals = getGroupDmProposals(sessionId, proposalKind)
        proposals.forEach { proposal ->
            proposal.marmotGroupEventId?.let { groupEventId ->
                blankGroupEventPayload(groupEventId)
                blankNostrEventPayload(groupEventId)
            }
            upsert(
                proposal.copy(
                    tags = proposal.tags.filterNot {
                        it.firstOrNull() == GroupDmManifest.MANIFEST_TAG ||
                            it.firstOrNull() == GroupDmManifest.SLOT_TAG
                    }.toTypedArray(),
                    content = "",
                    updatedAt = at,
                    deletedAt = at,
                )
            )
        }
        return proposals.size
    }

    @Query("SELECT * FROM MarmotInnerEvent WHERE chatRoomId = :chatRoomId AND kind IN (:kinds)")
    suspend fun getTransportByRoomAndKinds(chatRoomId: String, kinds: List<Int>): List<MarmotInnerEvent>

    @Transaction
    suspend fun sanitizeTransport(chatRoomId: String, kinds: List<Int>, at: Instant): Int {
        val events = getTransportByRoomAndKinds(chatRoomId, kinds)
        events.forEach { event ->
            event.marmotGroupEventId?.let { groupEventId ->
                blankGroupEventPayload(groupEventId)
                blankNostrEventPayload(groupEventId)
            }
            upsert(event.copy(tags = emptyArray(), content = "", updatedAt = at, deletedAt = at))
        }
        return events.size
    }

    @Query(
        "SELECT * FROM MarmotInnerEvent WHERE publicKey = :publicKey AND marmotGroupEventId IS NULL " +
            "AND deletedAt IS NULL AND viewedAt IS NULL ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getUnprocessedByPublicKey(publicKey: String): List<MarmotInnerEvent>

    @Query(
        "DELETE FROM MarmotInnerEvent WHERE id = :id " +
            "AND marmotGroupEventId IS NULL AND viewedAt IS NULL"
    )
    suspend fun deleteUnpublishedById(id: String): Int

    @Query("SELECT * FROM MarmotInnerEvent WHERE marmotGroupEventId = :groupEventId")
    suspend fun getByMarmotGroupEventId(groupEventId: HexKey): List<MarmotInnerEvent>

    @Query(
        "SELECT DISTINCT m.* FROM MarmotInnerEvent m " +
            "INNER JOIN BroadcastNostrEventRequest b ON b.nostrEventId = m.marmotGroupEventId " +
            "WHERE m.publicKey = :publicKey AND m.marmotGroupEventId IS NOT NULL " +
            "AND b.status IN ('pending', 'processing', 'failed')"
    )
    suspend fun getPublishedWithUnfinishedBroadcasts(publicKey: String): List<MarmotInnerEvent>
}