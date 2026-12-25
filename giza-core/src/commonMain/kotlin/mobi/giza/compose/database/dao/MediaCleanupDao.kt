package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import kotlin.time.Instant
import mobi.giza.compose.database.model.MediaCleanup

/** Blossom copies this device uploaded and may still have to delete. docs/p2p-media-webtorrent.md, D9. */
@Dao
interface MediaCleanupDao {
    @Upsert
    suspend fun upsert(cleanup: MediaCleanup)

    @Query("DELETE FROM MediaCleanup WHERE server = :server AND ciphertextSha256 = :ciphertextSha256")
    suspend fun delete(server: String, ciphertextSha256: String)

    @Query("SELECT * FROM MediaCleanup WHERE nextAttemptAt <= :now ORDER BY nextAttemptAt")
    suspend fun getDue(now: Instant): List<MediaCleanup>

    @Query("SELECT * FROM MediaCleanup")
    suspend fun getAll(): List<MediaCleanup>

    /** Live attachments of this device's own that name the copy, and so keep it. */
    @Query(
        "SELECT COUNT(*) FROM ChatAttachment WHERE isOwn = 1 AND ciphertextSha256 = :ciphertextSha256 " +
            "AND blossomServer = :server AND removalStartedAt IS NULL",
    )
    suspend fun countLiveOwners(server: String, ciphertextSha256: String): Int
}
