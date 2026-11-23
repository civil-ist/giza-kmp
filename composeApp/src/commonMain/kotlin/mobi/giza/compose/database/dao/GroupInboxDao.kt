package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.GroupInboxWrap
import kotlin.time.Instant

/** What a group's inbox has received, filed and owes relays (docs/group-inbox.md, Phase 3). */
@Dao
interface GroupInboxDao {
    /** The ledger is keyed by the wrap's id: a second copy of one changes nothing. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWrap(wrap: GroupInboxWrap): Long

    @Query("SELECT * FROM GroupInboxWrap WHERE id = :id")
    suspend fun getWrap(id: HexKey): GroupInboxWrap?

    @Query("SELECT * FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId AND openedGeneration IS NULL ORDER BY receivedAt")
    suspend fun getUnopenedWraps(chatRoomId: String): List<GroupInboxWrap>

    /**
     * Wraps no inbox key opened, less those the admins opened by threshold ECDH instead
     * (docs/group-threshold-ecdh.md): those are in the group's messages, not unread mail.
     */
    @Query(
        "SELECT COUNT(*) FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId AND openedGeneration IS NULL " +
            "AND id NOT IN (SELECT id FROM GroupDmWrap WHERE state = 'OPENED')"
    )
    fun observeUnopenedCount(chatRoomId: String): Flow<Int>

    /** The newest wrap's own time in a room: where a catch-up starts, less NIP-59's two days. */
    @Query("SELECT MAX(wrapCreatedAt) FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId")
    suspend fun newestWrapCreatedAt(chatRoomId: String): Long?

    @Query("UPDATE GroupInboxWrap SET openedGeneration = :generation WHERE id = :id")
    suspend fun markOpened(id: HexKey, generation: Int)

    /** Keyed by room and rumor: two wraps of one rumor are one message, and the first is kept. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessage(message: GroupInboxMessage): Long

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId")
    suspend fun getMessage(chatRoomId: String, rumorId: HexKey): GroupInboxMessage?

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId ORDER BY createdAt DESC")
    fun observeMessages(chatRoomId: String): Flow<List<GroupInboxMessage>>

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId ORDER BY createdAt DESC")
    suspend fun getMessages(chatRoomId: String): List<GroupInboxMessage>

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND conversationId = :conversationId ORDER BY createdAt ASC")
    fun observeConversation(chatRoomId: String, conversationId: String): Flow<List<GroupInboxMessage>>

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun getConversation(chatRoomId: String, conversationId: String): List<GroupInboxMessage>

    @Query("SELECT COUNT(*) FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND outgoing = 0 AND readAt IS NULL")
    fun observeUnreadCount(chatRoomId: String): Flow<Int>

    @Query("UPDATE GroupInboxMessage SET readAt = :at WHERE chatRoomId = :chatRoomId AND conversationId = :conversationId AND readAt IS NULL")
    suspend fun markConversationRead(chatRoomId: String, conversationId: String, at: Instant)

    @Query("DELETE FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId")
    suspend fun deleteMessages(chatRoomId: String)

    @Query("DELETE FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId")
    suspend fun deleteWraps(chatRoomId: String)

    @Upsert
    suspend fun upsertPublication(publication: GroupInboxPublication)

    @Query("SELECT * FROM GroupInboxPublication WHERE eventId = :eventId")
    suspend fun getPublication(eventId: HexKey): GroupInboxPublication?

    /** What is still owed and due by [now], oldest first. */
    @Query("SELECT * FROM GroupInboxPublication WHERE publishedAt IS NULL AND (nextAttemptAt IS NULL OR nextAttemptAt <= :now) ORDER BY createdAt")
    suspend fun getDuePublications(now: Instant): List<GroupInboxPublication>

    @Query("SELECT * FROM GroupInboxPublication WHERE signingSessionId = :signingSessionId")
    suspend fun getPublicationsFor(signingSessionId: String): List<GroupInboxPublication>

    /** Everything owed, or sent, under [chatRoomId]: its replies, its announcements, what its admins carried for a confederation. */
    @Query("SELECT * FROM GroupInboxPublication WHERE chatRoomId = :chatRoomId ORDER BY createdAt")
    suspend fun getPublicationsForRoom(chatRoomId: String): List<GroupInboxPublication>

    @Query("SELECT * FROM GroupInboxPublication WHERE publishedAt IS NULL ORDER BY createdAt")
    fun observeUnpublished(): Flow<List<GroupInboxPublication>>

    @Query("UPDATE GroupInboxPublication SET publishedAt = :at WHERE eventId = :eventId")
    suspend fun markPublished(eventId: HexKey, at: Instant)

    @Query("UPDATE GroupInboxPublication SET attempts = attempts + 1, nextAttemptAt = :next WHERE eventId = :eventId")
    suspend fun markAttempted(eventId: HexKey, next: Instant)

    @Upsert
    suspend fun upsertSigning(signing: mobi.giza.compose.database.model.InboxSigning)

    @Query("SELECT * FROM InboxSigning WHERE sessionId = :sessionId")
    suspend fun getSigning(sessionId: String): mobi.giza.compose.database.model.InboxSigning?

    @Query("SELECT * FROM GroupInboxPublication WHERE signingSessionId = :signingSessionId")
    fun observePublicationsFor(signingSessionId: String): Flow<List<GroupInboxPublication>>
}
