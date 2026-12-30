package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.MeshBroadcast
import mobi.giza.compose.database.model.MeshConversation
import mobi.giza.compose.database.model.MeshConversationMessage
import kotlin.time.Instant

/** The bitchat conversations and the public channel (docs/bluetooth-mesh.md, D14, D15). */
@Dao
interface MeshConversationDao {
    @Upsert
    suspend fun upsert(conversation: MeshConversation)

    @Query("SELECT * FROM MeshConversation WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint")
    suspend fun get(userPublicKey: HexKey, fingerprint: String): MeshConversation?

    @Query("SELECT * FROM MeshConversation WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint")
    fun observe(userPublicKey: HexKey, fingerprint: String): Flow<MeshConversation?>

    /** Conversations with something in them, newest first; blocked ones are left out. */
    @Query(
        "SELECT * FROM MeshConversation WHERE userPublicKey = :userPublicKey AND blocked = 0 " +
            "AND lastMessageAt IS NOT NULL ORDER BY lastMessageAt DESC"
    )
    fun observeAll(userPublicKey: HexKey): Flow<List<MeshConversation>>

    @Query("SELECT * FROM MeshConversation WHERE userPublicKey = :userPublicKey AND blocked = 1")
    suspend fun blocked(userPublicKey: HexKey): List<MeshConversation>

    /** Whose favourite this nearby key is: routing an inbound `bitchat1:` (D14). */
    @Query(
        "SELECT * FROM MeshConversation WHERE userPublicKey = :userPublicKey AND theirNostrPublicKey = :nostrPublicKey " +
            "AND blocked = 0 LIMIT 1"
    )
    suspend fun byNostrKey(userPublicKey: HexKey, nostrPublicKey: HexKey): MeshConversation?

    /** Returns the new row's id, or -1 when this message was already here. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: MeshConversationMessage): Long

    @Query(
        "SELECT * FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint " +
            "AND messageId = :messageId AND isMine = :isMine"
    )
    suspend fun message(userPublicKey: HexKey, fingerprint: String, messageId: String, isMine: Boolean): MeshConversationMessage?

    /** Commits a queued line to [transport] before anything is sent; zero when it is already another's. */
    @Query(
        "UPDATE MeshConversationMessage SET transport = :transport WHERE id = :id AND state = 'queued' " +
            "AND (transport IS NULL OR transport = :transport)"
    )
    suspend fun claimTransport(id: Long, transport: String): Int

    /** Undoes [claimTransport] when nothing went: the line may go either way again. */
    @Query("UPDATE MeshConversationMessage SET transport = NULL WHERE id = :id AND state = 'queued' AND transport = :transport")
    suspend fun releaseTransport(id: Long, transport: String): Int

    @Query("UPDATE MeshConversationMessage SET content = :content, parts = :parts WHERE id = :id")
    suspend fun setParts(id: Long, content: String, parts: String)

    @Query(
        "SELECT * FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint " +
            "ORDER BY sentAt ASC, id ASC"
    )
    fun observeMessages(userPublicKey: HexKey, fingerprint: String): Flow<List<MeshConversationMessage>>

    /**
     * Moves one of mine forward and never back: a late `delivered` after `read` changes nothing.
     * Returns the rows changed.
     */
    @Query(
        "UPDATE MeshConversationMessage SET state = :state, transport = COALESCE(:transport, transport) " +
            "WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint AND messageId = :messageId AND isMine = 1 " +
            "AND (CASE state WHEN 'queued' THEN 0 WHEN 'failed' THEN 0 WHEN 'sent' THEN 1 WHEN 'delivered' THEN 2 ELSE 3 END) < :rank"
    )
    suspend fun advance(userPublicKey: HexKey, fingerprint: String, messageId: String, state: String, rank: Int, transport: String?): Int

    /** What waits for this peer, oldest first: the outbox (D14). */
    @Query(
        "SELECT * FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint " +
            "AND isMine = 1 AND state = 'queued' ORDER BY id ASC"
    )
    suspend fun queued(userPublicKey: HexKey, fingerprint: String): List<MeshConversationMessage>

    /** Every peer something waits for. */
    @Query("SELECT DISTINCT fingerprint FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND isMine = 1 AND state = 'queued'")
    suspend fun fingerprintsWithQueued(userPublicKey: HexKey): List<String>

    @Query(
        "SELECT COUNT(*) FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint " +
            "AND isMine = 1 AND state = 'queued'"
    )
    suspend fun countQueued(userPublicKey: HexKey, fingerprint: String): Int

    /** Theirs that the person has now seen and no read receipt went for. */
    @Query(
        "SELECT * FROM MeshConversationMessage WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint " +
            "AND isMine = 0 AND state = 'received' AND id <= :upTo ORDER BY id ASC"
    )
    suspend fun unreadTheirs(userPublicKey: HexKey, fingerprint: String, upTo: Long): List<MeshConversationMessage>

    @Query("UPDATE MeshConversationMessage SET state = 'read' WHERE id IN (:ids)")
    suspend fun markTheirsRead(ids: List<Long>)

    @Query("UPDATE MeshConversation SET lastReadMessageId = :id WHERE userPublicKey = :userPublicKey AND fingerprint = :fingerprint AND (lastReadMessageId IS NULL OR lastReadMessageId < :id)")
    suspend fun markRead(userPublicKey: HexKey, fingerprint: String, id: Long)

    /** A queued message older than the outbox keeps it (24 hours) gives up, and says so. */
    @Query("UPDATE MeshConversationMessage SET state = 'failed' WHERE isMine = 1 AND state = 'queued' AND createdAt <= :before")
    suspend fun failQueuedBefore(before: Instant): Int

    @Query("DELETE FROM MeshConversationMessage WHERE expiresAt IS NOT NULL AND expiresAt <= :now")
    suspend fun deleteExpiredMessages(now: Instant): Int

    // ── The public channel (D15) ──

    /** Returns the new row's id, or -1 for a post already here. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBroadcast(post: MeshBroadcast): Long

    @Query("SELECT * FROM MeshBroadcast WHERE userPublicKey = :userPublicKey ORDER BY receivedAt ASC, id ASC")
    fun observeBroadcasts(userPublicKey: HexKey): Flow<List<MeshBroadcast>>

    @Query("DELETE FROM MeshBroadcast WHERE receivedAt <= :before")
    suspend fun deleteBroadcastsBefore(before: Instant): Int

    /** Keeps the newest [cap] posts of each profile. */
    @Query(
        "DELETE FROM MeshBroadcast WHERE id IN (SELECT id FROM MeshBroadcast b WHERE " +
            "(SELECT COUNT(*) FROM MeshBroadcast n WHERE n.userPublicKey = b.userPublicKey AND n.id > b.id) >= :cap)"
    )
    suspend fun trimBroadcasts(cap: Int): Int

    @Query("DELETE FROM MeshBroadcast WHERE userPublicKey = :userPublicKey AND senderFingerprint = :fingerprint")
    suspend fun deleteBroadcastsFrom(userPublicKey: HexKey, fingerprint: String): Int
}
