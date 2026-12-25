package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import kotlin.time.Instant
import mobi.giza.compose.database.model.TorrentCleanup

/** Torrents this device's engine may be running. docs/p2p-media-webtorrent.md, D9. */
@Dao
interface TorrentCleanupDao {
    @Upsert
    suspend fun upsert(cleanup: TorrentCleanup)

    @Query("DELETE FROM TorrentCleanup WHERE infoHash = :infoHash")
    suspend fun delete(infoHash: String)

    @Query("DELETE FROM TorrentCleanup")
    suspend fun deleteAll()

    @Query("SELECT * FROM TorrentCleanup WHERE nextAttemptAt <= :now ORDER BY nextAttemptAt")
    suspend fun getDue(now: Instant): List<TorrentCleanup>

    @Query("SELECT * FROM TorrentCleanup")
    suspend fun getAll(): List<TorrentCleanup>

    /**
     * Live attachments that want [infoHash] running: still seeding, still to be fetched, or this
     * device's own in a message not yet sent. [ChatAttachmentDao.getSeeding]'s test, and a fetch's.
     */
    @Query(
        "SELECT COUNT(*) FROM ChatAttachment WHERE infoHash = :infoHash AND removalStartedAt IS NULL AND (" +
            "(seedingEndsAt > :now AND (isOwn = 1 OR state = 'AVAILABLE')) OR (isOwn = 1 AND ${ChatAttachmentDao.UNSENT}) " +
            "OR state IN ('PENDING', 'FETCHING'))",
    )
    suspend fun countWanting(infoHash: String, now: Instant): Int
}
