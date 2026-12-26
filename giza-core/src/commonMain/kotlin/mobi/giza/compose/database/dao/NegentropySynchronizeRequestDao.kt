package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import kotlin.time.Instant
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import kotlinx.coroutines.flow.Flow

@Dao
interface NegentropySynchronizeRequestDao {
    // No `createdAt >` cut-off: a `Clock.System.now()` default is evaluated once, at
    // the call site, and Room binds it for the whole life of the Flow — which silently
    // stranded every request queued before (or within the same second as) the observer.
    @Query("SELECT * FROM NegentropySynchronizeRequest WHERE status = :status ORDER BY createdAt ASC, id ASC LIMIT 1")
    fun observeNegentropySynchronizeRequestsByStatus(status: String): Flow<NegentropySynchronizeRequest?>

    /** The same head-of-queue, for one identity; see `SynchronizeNostrEventRequestDao.observeSynchronizeNostrEventRequestsByStatusFor`. */
    @Query(
        "SELECT * FROM NegentropySynchronizeRequest " +
            "WHERE status = :status AND (ownerPublicKey = :ownerPublicKey OR ownerPublicKey IS NULL) " +
            "ORDER BY createdAt ASC, id ASC LIMIT 1"
    )
    fun observeNegentropySynchronizeRequestsByStatusFor(status: String, ownerPublicKey: String): Flow<NegentropySynchronizeRequest?>

    @Query("SELECT COUNT(*) FROM NegentropySynchronizeRequest WHERE purpose = :purpose AND status IN (:status)")
    fun observeNegentropySynchronizeRequestByPurposeAndStatusCount(purpose: String, status: List<String>): Flow<Int>

    @Upsert
    suspend fun upsert(negentropySynchronizeRequest: NegentropySynchronizeRequest)

    /**
     * Upsert rather than insert-or-ignore. `computeId` buckets by minute, so an identical
     * request re-queued inside the same minute collides — and with IGNORE the second one was
     * silently dropped even when the first had already run and come back empty. Re-arming the
     * row (fresh uuid, status back to "pending") is what makes a user-initiated retry actually
     * hit the network, while still collapsing duplicates into a single row.
     */
    @Upsert
    suspend fun insert(negentropySynchronizeRequests: List<NegentropySynchronizeRequest>)

    @Query("SELECT * FROM NegentropySynchronizeRequest")
    suspend fun getAll(): List<NegentropySynchronizeRequest>

    /**
     * Puts [purpose]'s requests that are neither pending nor settled, and unmoved since [cutoff], back
     * to pending, but for the [excluding] ones still held by an exchange.
     */
    @Query(
        "UPDATE NegentropySynchronizeRequest SET status = 'pending', updatedAt = :now " +
            "WHERE purpose = :purpose AND status NOT IN ('pending', 'complete', 'unresolved') AND updatedAt < :cutoff " +
            "AND id NOT IN (:excluding)"
    )
    suspend fun requeueStale(purpose: String, cutoff: Instant, now: Instant, excluding: List<String>): Int

    /** Sets the status of the attempt [uuid] names, and of nothing that asked for [id] again since. */
    @Query("UPDATE NegentropySynchronizeRequest SET status = :status, updatedAt = :updatedAt WHERE id = :id AND uuid = :uuid")
    suspend fun setStatus(id: String, uuid: String, status: String, updatedAt: Instant)
}