package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.LocalBroadcastNostrEventRequest
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

@Dao
interface BroadcastNostrEventRequestDao {
    @Query("SELECT * FROM BroadcastNostrEventRequest")
    suspend fun  getAllBroadcastNostrEventRequests(): List<BroadcastNostrEventRequest>

    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE id = :id")
    suspend fun getBroadcastNostrEventRequestById(id: Long): BroadcastNostrEventRequest?

    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE nostrEventId = :nostrEventId ORDER BY createdAt ASC")
    suspend fun  getFirstBroadcastNostrEventRequestByNostrEventId(nostrEventId: String): BroadcastNostrEventRequest?

    /** Every relay's request for one event: the obligation's scope, as rows. */
    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE nostrEventId = :nostrEventId ORDER BY createdAt ASC, id ASC")
    suspend fun getBroadcastNostrEventRequestsByNostrEventId(nostrEventId: String): List<BroadcastNostrEventRequest>

    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE status = :status ORDER BY updatedAt ASC, id ASC")
    suspend fun getBroadcastNostrEventRequestsByStatus(status: String): List<BroadcastNostrEventRequest>

    @Query("SELECT id FROM BroadcastNostrEventRequest WHERE status IN (:statuses)")
    suspend fun getBroadcastNostrEventRequestIdsByStatuses(statuses: List<String>): List<Long>

    @Query("SELECT id FROM BroadcastNostrEventRequest WHERE id IN (:ids) AND status = 'failed'")
    suspend fun getFailedBroadcastNostrEventRequestIdsIn(ids: List<Long>): List<Long>

    // See NegentropySynchronizeRequestDao: the old `createdAt > :createdAt` bound a
    // once-evaluated `Clock.System.now()` for the life of the Flow. Because Instants are
    // persisted at second resolution, that hid every broadcast enqueued in the observer's
    // own start second — i.e. the entire profile-creation burst — plus everything left
    // pending by a previous session. Nothing else drains this table, so those events were
    // never sent to any relay.
    //
    // A transaction so the request and its event are read from one snapshot: a relation is a second
    // SELECT, and without one the two could see different commits (Curare's F8).
    @Transaction
    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE status = :status ORDER BY createdAt ASC, id ASC LIMIT 1")
    fun observeBroadcastNostrEventRequestsByStatus(status: String): Flow<LocalBroadcastNostrEventRequest?>

    /**
     * Oldest `pending` request per `relayURL` so broadcasts to one stalled/dead relay never
     * head-of-line block sends queued for live relays while preserving per-relay FIFO order.
     */
    @Transaction
    @Query(
        "SELECT id, nostrEventId, unsignedNostrEventId, status, relayURL, createdAt, updatedAt " +
            "FROM (" +
            "  SELECT id, nostrEventId, unsignedNostrEventId, status, relayURL, createdAt, updatedAt, " +
            "    ROW_NUMBER() OVER (PARTITION BY relayURL ORDER BY createdAt ASC, id ASC) AS rn " +
            "  FROM BroadcastNostrEventRequest " +
            "  WHERE status = 'pending'" +
            ") " +
            "WHERE rn = 1 " +
            "ORDER BY createdAt ASC, id ASC"
    )
    fun observePendingBroadcastHeadPerRelay(): Flow<List<LocalBroadcastNostrEventRequest>>

    /**
     * Atomically claims a single `pending` broadcast row for in-flight execution. Returns `1` if
     * transitioned from `pending` -> `processing`, or `0` if already claimed/terminal.
     */
    @Query(
        "UPDATE BroadcastNostrEventRequest " +
            "SET status = 'processing', updatedAt = :updatedAt " +
            "WHERE id = :id AND status = 'pending'"
    )
    suspend fun claimPendingBroadcastRequest(
        id: Long,
        updatedAt: Instant,
    ): Int

    @Query("SELECT * FROM BroadcastNostrEventRequest WHERE nostrEventId = :nostrEventId")
    fun observeBroadcastNostrEventRequestByNostrEventId(nostrEventId: String): Flow<BroadcastNostrEventRequest?>

    /**
     * A request is flipped to "processing" before the publish is attempted, and an abrupt exit
     * leaves it there; those interrupted "processing" rows are always recovered on startup.
     * In-session retries handle "failed" rows whenever their relay connects, so startup only
     * resurrects recent "failed" rows (`createdAt >= :failedSince`) instead of re-flooding ancient
     * dead-relay failures across the queue on every launch. Never touches "rejected".
     */
    @Query(
        "UPDATE BroadcastNostrEventRequest SET status = 'pending' " +
            "WHERE (status = 'processing' AND createdAt <= :staleBefore) " +
            "OR (status = 'failed' AND createdAt <= :staleBefore AND createdAt >= :failedSince)"
    )
    suspend fun requeueStaleBroadcastNostrEventRequests(
        staleBefore: Instant,
        failedSince: Instant = Instant.fromEpochSeconds(0),
    ): Int

    /**
     * Requeue specific in-session retry candidates that are still in `failed`.
     *
     * Constraining on `status = 'failed'` keeps an in-session retry sweep from ever
     * overwriting a row that concurrently reached `published`, `processing`, or `rejected`.
     */
    @Query(
        "UPDATE BroadcastNostrEventRequest " +
            "SET status = 'pending', updatedAt = :updatedAt " +
            "WHERE id IN (:ids) AND status = 'failed'"
    )
    suspend fun requeueFailedBroadcastNostrEventRequestsByIds(
        ids: List<Long>,
        updatedAt: Instant,
    ): Int

    /** Every relay attempt queued for [chatMessageId], the sender's own copy included. */
    @Query(
        "SELECT BroadcastNostrEventRequest.* FROM BroadcastNostrEventRequest " +
            "JOIN ChatMessageBroadcastNostrEventRequestRelation " +
            "ON ChatMessageBroadcastNostrEventRequestRelation.broadcastNostrEventRequestId = BroadcastNostrEventRequest.id " +
            "WHERE ChatMessageBroadcastNostrEventRequestRelation.chatMessageId = :chatMessageId"
    )
    suspend fun getByChatMessageId(chatMessageId: Long): List<BroadcastNostrEventRequest>

    /**
     * Puts [chatMessageId]'s refused and failed attempts back on the queue, the same signed event
     * to the same relay (docs/delivery-receipts.md, D7). A relay that refused once may refuse
     * again; this is for the person who has reason to think it won't.
     */
    @Query(
        "UPDATE BroadcastNostrEventRequest SET status = 'pending', updatedAt = :updatedAt " +
            "WHERE status IN ('rejected', 'failed') AND id IN (" +
            "SELECT broadcastNostrEventRequestId FROM ChatMessageBroadcastNostrEventRequestRelation " +
            "WHERE chatMessageId = :chatMessageId)"
    )
    suspend fun requeueRefusedForChatMessage(chatMessageId: Long, updatedAt: Instant): Int

    @Upsert
    suspend fun upsert(broadcastNostrEventRequest: BroadcastNostrEventRequest): Long

    /**
     * Updates an existing request's status in place without ever resurrecting a deleted row.
     * Returns `1` if the row still existed and was updated, or `0` if it was already deleted.
     */
    @Query(
        "UPDATE BroadcastNostrEventRequest " +
            "SET status = :status, updatedAt = :updatedAt " +
            "WHERE id = :id"
    )
    suspend fun updateStatusById(
        id: Long,
        status: String,
        updatedAt: Instant,
    ): Int

    @Query(
        "DELETE FROM BroadcastNostrEventRequest WHERE status IN ('pending', 'processing', 'failed') " +
            "AND nostrEventId IN (" +
            "SELECT marmotGroupEventId FROM MarmotInnerEvent " +
            "WHERE publicKey = :publicKey AND kind = :kind AND marmotGroupEventId IS NOT NULL)"
    )
    suspend fun deleteUnfinishedByMarmotSenderAndKind(publicKey: HexKey, kind: Int): Int

    @Query(
        "DELETE FROM BroadcastNostrEventRequest WHERE status IN ('pending', 'processing', 'failed') " +
            "AND nostrEventId IN (:nostrEventIds)"
    )
    suspend fun deleteUnfinishedByNostrEventIds(nostrEventIds: List<String>): Int

    @Insert
    suspend fun insert(broadcastNostrEventRequests: List<BroadcastNostrEventRequest>): LongArray
}