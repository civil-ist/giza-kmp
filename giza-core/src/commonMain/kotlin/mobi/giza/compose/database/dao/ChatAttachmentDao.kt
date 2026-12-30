package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ChatAttachment

/** Files attached to chat messages. docs/p2p-media-webtorrent.md, Phase 2. */
@Dao
interface ChatAttachmentDao {

    @Query("SELECT * FROM ChatAttachment WHERE chatRoomId = :chatRoomId ORDER BY sentAt ASC, messageEventId ASC, position ASC")
    fun observeByChatRoomId(chatRoomId: String): Flow<List<ChatAttachment>>

    /** Attachments in [state], oldest first: the pending ones are what the runtime fetches (D10). */
    @Query("SELECT * FROM ChatAttachment WHERE state = :state ORDER BY sentAt ASC")
    fun observeByState(state: ChatAttachment.State): Flow<List<ChatAttachment>>

    /** Those that found no source, asked for again: a sender who was offline may be back (D13). */
    @Query("UPDATE ChatAttachment SET state = 'PENDING' WHERE state = 'UNAVAILABLE'")
    suspend fun requeueUnavailable(): Int

    /**
     * Those a fetch was under way for when the engine last stopped, with the process or with a
     * change of profile: nothing is fetching them now, so they go back to the queue.
     */
    @Query("UPDATE ChatAttachment SET state = 'PENDING' WHERE state = 'FETCHING' AND removalStartedAt IS NULL")
    suspend fun requeueInterrupted(): Int

    @Query("SELECT * FROM ChatAttachment WHERE messageEventId = :messageEventId ORDER BY position ASC")
    suspend fun getByMessage(messageEventId: HexKey): List<ChatAttachment>

    /** Every attachment a torrent serves: one, normally, but a resend of the same ciphertext shares it. */
    @Query("SELECT * FROM ChatAttachment WHERE infoHash = :infoHash")
    suspend fun getByInfoHash(infoHash: String): List<ChatAttachment>

    /**
     * What this device should still be seeding at [now] (D9): within its seeding time, or its own
     * in a group message still queued, whose seeding time starts only when it goes out.
     */
    @Query(
        "SELECT * FROM ChatAttachment WHERE infoHash IS NOT NULL AND (" +
            "(seedingEndsAt > :now AND (isOwn = 1 OR state = 'AVAILABLE')) OR (isOwn = 1 AND $UNSENT))",
    )
    suspend fun getSeeding(now: Instant): List<ChatAttachment>

    /**
     * Attachments whose seeding has ended, for the sweeper to stop and clear (D9). Not those of a
     * group message still queued: their times are provisional until it goes out, when
     * `MarmotOutboundDao` sets them from the event that carries it.
     */
    @Query("SELECT * FROM ChatAttachment WHERE seedingEndsAt IS NOT NULL AND seedingEndsAt <= :now AND NOT $UNSENT")
    suspend fun getSeedingEnded(now: Instant): List<ChatAttachment>

    /**
     * Attachments whose message has expired: everything of theirs goes (D9). Not those of a group
     * message still queued, which a re-key or the send itself gives the times it really has.
     */
    @Query("SELECT * FROM ChatAttachment WHERE messageExpiresAt IS NOT NULL AND messageExpiresAt <= :now AND NOT $UNSENT")
    suspend fun getMessageExpired(now: Instant): List<ChatAttachment>

    /** A room's attachments, for what deleting it has to take with it. */
    @Query("SELECT * FROM ChatAttachment WHERE chatRoomId = :chatRoomId")
    suspend fun getByChatRoomId(chatRoomId: String): List<ChatAttachment>

    /**
     * Attachments in a room a person deleted from this device. The room stays as a row, hidden;
     * its files, torrents and Blossom copies go (docs/p2p-media-webtorrent.md, D9).
     */
    @Query("SELECT ChatAttachment.* FROM ChatAttachment INNER JOIN ChatRoom ON ChatRoom.id = ChatAttachment.chatRoomId WHERE ChatRoom.deletedAt IS NOT NULL")
    suspend fun getInDeletedRooms(): List<ChatAttachment>

    /** How many attachments still name [ciphertextSha256]: the ciphertext on disk is theirs too while any do. */
    @Query("SELECT COUNT(*) FROM ChatAttachment WHERE ciphertextSha256 = :ciphertextSha256")
    suspend fun countByCiphertext(ciphertextSha256: String): Int

    /** How many attachments still keep their file at [localPath]: the same file sent twice shares one. */
    @Query("SELECT COUNT(*) FROM ChatAttachment WHERE localPath = :localPath")
    suspend fun countByLocalPath(localPath: String): Int

    /** How many attachments other than one, and not themselves going, name [ciphertextSha256]. */
    @Query("SELECT COUNT(*) FROM ChatAttachment WHERE ciphertextSha256 = :ciphertextSha256 AND removalStartedAt IS NULL AND NOT (messageEventId = :messageEventId AND position = :position)")
    suspend fun countOthersByCiphertext(ciphertextSha256: String, messageEventId: HexKey, position: Int): Int

    /** How many attachments other than one, and not themselves going, keep their file at [localPath]. */
    @Query("SELECT COUNT(*) FROM ChatAttachment WHERE localPath = :localPath AND removalStartedAt IS NULL AND NOT (messageEventId = :messageEventId AND position = :position)")
    suspend fun countOthersByLocalPath(localPath: String, messageEventId: HexKey, position: Int): Int

    /** How many attachments other than one, and not themselves going, are served by the torrent [infoHash]. */
    @Query("SELECT COUNT(*) FROM ChatAttachment WHERE infoHash = :infoHash AND removalStartedAt IS NULL AND NOT (messageEventId = :messageEventId AND position = :position)")
    suspend fun countOthersByInfoHash(infoHash: String, messageEventId: HexKey, position: Int): Int

    /** Marks an attachment as going, at [at], unless it already is: its files no longer count as used. */
    @Query("UPDATE ChatAttachment SET removalStartedAt = :at WHERE messageEventId = :messageEventId AND position = :position AND removalStartedAt IS NULL")
    suspend fun markRemovalStarted(messageEventId: HexKey, position: Int, at: Instant): Int

    /** Attachments that began to go and are still here, their Blossom copy not yet deleted. */
    @Query("SELECT * FROM ChatAttachment WHERE removalStartedAt IS NOT NULL")
    suspend fun getRemovalStarted(): List<ChatAttachment>

    /**
     * The expiry the carrying message went out with, once it did: a queued message can go out
     * later than it was written, and its files last as long as it does (D9).
     */
    @Query("UPDATE ChatAttachment SET messageExpiresAt = :messageExpiresAt, seedingEndsAt = :seedingEndsAt WHERE messageEventId = :messageEventId AND position = :position")
    suspend fun setMessageExpiry(messageEventId: HexKey, position: Int, messageExpiresAt: Instant?, seedingEndsAt: Instant?)

    @Query("DELETE FROM ChatAttachment WHERE messageEventId = :messageEventId AND position = :position")
    suspend fun delete(messageEventId: HexKey, position: Int)

    @Upsert
    suspend fun upsert(attachment: ChatAttachment)

    /**
     * Records an arriving attachment unless one is already there: the sender's own row, written
     * when it sent the file, holds its torrent and must not be replaced by the echo of its message.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(attachment: ChatAttachment)

    /**
     * Records a fetch as done, unless the row went, or began to go, while it ran: an upsert there
     * would put back an attachment the sweeper or a deletion had just taken. Returns rows changed.
     */
    @Query(
        "UPDATE ChatAttachment SET state = :state, localPath = :localPath, seedingEndsAt = :seedingEndsAt " +
            "WHERE messageEventId = :messageEventId AND position = :position AND removalStartedAt IS NULL",
    )
    suspend fun markFetched(
        messageEventId: HexKey,
        position: Int,
        localPath: String,
        seedingEndsAt: Instant?,
        state: ChatAttachment.State,
    ): Int

    @Query("UPDATE ChatAttachment SET state = :state, localPath = :localPath WHERE messageEventId = :messageEventId AND position = :position")
    suspend fun setState(messageEventId: HexKey, position: Int, state: ChatAttachment.State, localPath: String?)

    @Query("UPDATE ChatAttachment SET seedingEndsAt = NULL WHERE messageEventId = :messageEventId AND position = :position")
    suspend fun stopSeeding(messageEventId: HexKey, position: Int)

    /** The first time this device played a voice message (docs/voice-messages.md, D6); never moves later. */
    @Query("UPDATE ChatAttachment SET playedAt = :at WHERE messageEventId = :messageEventId AND position = :position AND playedAt IS NULL")
    suspend fun markPlayed(messageEventId: HexKey, position: Int, at: Instant)

    @Query("DELETE FROM ChatAttachment WHERE messageEventId = :messageEventId")
    suspend fun deleteByMessage(messageEventId: HexKey): Int

    @Query("SELECT EXISTS(SELECT 1 FROM ChatAttachment WHERE LOWER(messageEventId) = LOWER(:messageEventId))")
    suspend fun existsByMessageEventId(messageEventId: HexKey): Boolean

    /** Moves a message's attachments to [newId] when its queued event is rekeyed before send. */
    @Query("UPDATE ChatAttachment SET messageEventId = :newId WHERE LOWER(messageEventId) = LOWER(:oldId)")
    suspend fun rekeyMessageEventId(oldId: HexKey, newId: HexKey): Int

    companion object {
        /**
         * The attachment's group message is still queued: its inner event has neither been wrapped in
         * a group event nor imported pre-read via device-group history sync (`viewedAt IS NULL`).
         */
        const val UNSENT =
            "EXISTS (SELECT 1 FROM MarmotInnerEvent WHERE MarmotInnerEvent.id = ChatAttachment.messageEventId " +
                "AND MarmotInnerEvent.marmotGroupEventId IS NULL AND MarmotInnerEvent.viewedAt IS NULL)"
    }
}
