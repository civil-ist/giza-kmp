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
        "SELECT COUNT(*) FROM MarmotCommitResult " +
            "WHERE chatRoomId = :chatRoomId AND rejectedObligationBytes IS NOT NULL"
    )
    suspend fun countRejectedObligationsForRoom(chatRoomId: HexKey): Int

    @Query(
        "UPDATE MarmotCommitResult " +
            "SET rejectedObligationBytes = NULL, updatedAt = :updatedAt " +
            "WHERE chatRoomId = :chatRoomId AND rejectedObligationBytes IS NOT NULL"
    )
    suspend fun clearRejectedObligationBytesForRoom(
        chatRoomId: HexKey,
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