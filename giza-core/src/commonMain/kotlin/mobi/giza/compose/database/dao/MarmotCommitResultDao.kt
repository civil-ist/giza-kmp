package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.MarmotCommitResult
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

@Dao
interface MarmotCommitResultDao {
    @Query("SELECT * FROM MarmotCommitResult WHERE id = :nostrEventId")
    suspend fun getMarmotCommitRequestById(nostrEventId: HexKey): MarmotCommitResult?

    @Query("SELECT * FROM MarmotCommitResult WHERE obligationId = :obligationId LIMIT 1")
    suspend fun getByObligationId(obligationId: HexKey): MarmotCommitResult?

    @Query("SELECT * FROM MarmotCommitResult WHERE obligationId = :obligationId ORDER BY updatedAt DESC, id ASC")
    suspend fun getAllByObligationId(obligationId: HexKey): List<MarmotCommitResult>

    /**
     * Durably marks the exact commit row [nostrEventId] as confirmed/installed inside
     * the same transaction as MLS state installation without touching any colliding legacy
     * same-prior rows that happen to share `obligationId`.
     */
    @Query(
        "UPDATE MarmotCommitResult " +
            "SET confirmedAt = :confirmedAt, updatedAt = :confirmedAt " +
            "WHERE id = :nostrEventId AND confirmedAt IS NULL"
    )
    suspend fun markConfirmedById(
        nostrEventId: HexKey,
        confirmedAt: Instant,
    ): Int

    /**
     * Durably records that post-publish Welcome/invite follow-through for [nostrEventId] has
     * completed so neither a retry after a crash before `PUBLISHED` status persistence nor a
     * second relay's `OK` can duplicate Welcome payloads or transcript announcements.
     */
    @Query(
        "UPDATE MarmotCommitResult " +
            "SET viewedAt = :completedAt, updatedAt = :completedAt " +
            "WHERE id = :nostrEventId AND viewedAt IS NULL"
    )
    suspend fun markPublishFollowThroughCompleted(
        nostrEventId: HexKey,
        completedAt: Instant,
    ): Int

    /**
     * Durably marks the commit row associated with [obligationId] as confirmed/installed inside
     * the same transaction as MLS state installation so crashes before receipt/Welcome or retries
     * after a subsequent commit advances the group never misclassify it as superseded (M9/M10).
     */
    @Query(
        "UPDATE MarmotCommitResult " +
            "SET confirmedAt = :confirmedAt, updatedAt = :confirmedAt " +
            "WHERE obligationId = :obligationId AND confirmedAt IS NULL"
    )
    suspend fun markConfirmedByObligationId(
        obligationId: HexKey,
        confirmedAt: Instant,
    ): Int

    @Query(
        "UPDATE MarmotCommitResult " +
            "SET rejectedObligationBytes = NULL, updatedAt = :updatedAt " +
            "WHERE id = :nostrEventId AND rejectedObligationBytes IS NOT NULL"
    )
    suspend fun clearRejectedObligationBytes(
        nostrEventId: HexKey,
        updatedAt: Instant,
    ): Int

    @Query(
        "UPDATE MarmotCommitResult " +
            "SET deletedAt = :supersededAt, rejectedObligationBytes = NULL, updatedAt = :supersededAt " +
            "WHERE id = :nostrEventId"
    )
    suspend fun markSuperseded(
        nostrEventId: HexKey,
        supersededAt: Instant,
    ): Int

    @Upsert
    suspend fun upsert(marmotCommitResult: MarmotCommitResult)
}