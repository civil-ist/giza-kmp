package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.GroupInboxWrap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Storage limits for wraps and messages, and the recovery window for ciphertext not opened yet. */
data class GroupInboxWrapLimits(
    val roomRows: Int = 512,
    val roomBytes: Long = 8 * 1024 * 1024L,
    val globalRows: Int = 4096,
    val globalBytes: Long = 64 * 1024 * 1024L,
    val recoveryWindow: Duration = 7.days,
)

/** What a group's inbox has received, filed and owes relays (docs/group-inbox.md, Phase 3). */
@Dao
interface GroupInboxDao {
    /** The ledger is keyed by the wrap's id: a second copy of one changes nothing. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWrapRow(wrap: GroupInboxWrap): Long

    /**
     * Inserts [wrap] without letting untrusted ciphertext grow the ledger past [limits]. Existing ids
     * return before pruning: redelivery is always a no-op. Pending rows have a bounded recovery window;
     * terminal-invalid and already-opened rows are evicted before recoverable ciphertext when full.
     */
    @Transaction
    suspend fun insertWrap(
        wrap: GroupInboxWrap,
        limits: GroupInboxWrapLimits = GroupInboxWrapLimits(),
        now: Instant = Clock.System.now(),
    ): Long {
        if (getWrap(wrap.id) != null) return -1
        val bytes = wrap.wrapJson.encodeToByteArray().size.toLong()
        if (bytes > minOf(limits.roomBytes, limits.globalBytes)) return -1
        val oldestRecoverable = now.epochSeconds - limits.recoveryWindow.inWholeSeconds
        if (wrap.wrapCreatedAt < oldestRecoverable) return -1

        deleteExpiredWraps(now - limits.recoveryWindow)
        val inserted = insertWrapRow(wrap)
        if (inserted < 0) return inserted
        pruneRoom(wrap.chatRoomId, limits.roomRows, limits.roomBytes)
        pruneGlobal(limits.globalRows, limits.globalBytes)
        return if (getWrap(wrap.id) == null) -1 else inserted
    }

    @Query("SELECT * FROM GroupInboxWrap WHERE id = :id")
    suspend fun getWrap(id: HexKey): GroupInboxWrap?

    @Query("SELECT * FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId AND openedGeneration IS NULL ORDER BY receivedAt")
    suspend fun getUnopenedWraps(chatRoomId: String): List<GroupInboxWrap>

    /** A stable cursor, rather than OFFSET which skips rows as opened rows leave the pending set. */
    @Query(
        "SELECT * FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId AND openedGeneration IS NULL " +
            "AND id > :afterId ORDER BY id ASC LIMIT :limit"
    )
    suspend fun getUnopenedWrapsAfter(chatRoomId: String, afterId: HexKey, limit: Int): List<GroupInboxWrap>

    @Query(
        "UPDATE GroupInboxWrap SET openedGeneration = ${GroupInboxWrap.TERMINAL_INVALID}, wrapJson = '' " +
            "WHERE id = :id AND openedGeneration IS NULL"
    )
    suspend fun markWrapTerminalInvalid(id: HexKey): Int

    @Query("DELETE FROM GroupInboxWrap WHERE receivedAt < :cutoff AND (openedGeneration IS NULL OR openedGeneration < 0)")
    suspend fun deleteExpiredWraps(cutoff: Instant): Int

    @Query("SELECT COUNT(*) FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId")
    suspend fun roomWrapCount(chatRoomId: String): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(wrapJson AS BLOB))), 0) FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId")
    suspend fun roomWrapBytes(chatRoomId: String): Long

    @Query("SELECT COUNT(*) FROM GroupInboxWrap")
    suspend fun globalWrapCount(): Int

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(wrapJson AS BLOB))), 0) FROM GroupInboxWrap")
    suspend fun globalWrapBytes(): Long

    @Query(
        "SELECT id FROM GroupInboxWrap WHERE chatRoomId = :chatRoomId " +
            "ORDER BY CASE WHEN openedGeneration < 0 THEN 0 WHEN openedGeneration IS NULL THEN 2 ELSE 1 END, receivedAt ASC, id ASC LIMIT 1"
    )
    suspend fun nextRoomWrapToEvict(chatRoomId: String): HexKey?

    @Query(
        "SELECT id FROM GroupInboxWrap " +
            "ORDER BY CASE WHEN openedGeneration < 0 THEN 0 WHEN openedGeneration IS NULL THEN 2 ELSE 1 END, receivedAt ASC, id ASC LIMIT 1"
    )
    suspend fun nextGlobalWrapToEvict(): HexKey?

    @Query("DELETE FROM GroupInboxWrap WHERE id = :id")
    suspend fun deleteWrap(id: HexKey): Int

    private suspend fun pruneRoom(chatRoomId: String, maxRows: Int, maxBytes: Long) {
        while (roomWrapCount(chatRoomId) > maxRows || roomWrapBytes(chatRoomId) > maxBytes) {
            val id = nextRoomWrapToEvict(chatRoomId) ?: return
            deleteWrap(id)
        }
    }

    private suspend fun pruneGlobal(maxRows: Int, maxBytes: Long) {
        while (globalWrapCount() > maxRows || globalWrapBytes() > maxBytes) {
            val id = nextGlobalWrapToEvict() ?: return
            deleteWrap(id)
        }
    }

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
    suspend fun insertMessageRow(message: GroupInboxMessage): Long

    @Transaction
    suspend fun insertMessage(
        message: GroupInboxMessage,
        limits: GroupInboxWrapLimits = GroupInboxWrapLimits(),
    ): Long {
        if (getMessage(message.chatRoomId, message.rumorId) != null) return -1
        val bytes = messageBytes(message)
        if (bytes > minOf(limits.roomBytes, limits.globalBytes)) return -1
        val inserted = insertMessageRow(message)
        if (inserted < 0) return inserted
        pruneMessageRoom(message.chatRoomId, limits.roomRows, limits.roomBytes)
        pruneMessageGlobal(limits.globalRows, limits.globalBytes)
        return if (getMessage(message.chatRoomId, message.rumorId) == null) -1 else inserted
    }

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId")
    suspend fun getMessage(chatRoomId: String, rumorId: HexKey): GroupInboxMessage?

    @Query("SELECT COUNT(*) FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId")
    suspend fun roomMessageCount(chatRoomId: String): Int

    @Query("SELECT COUNT(*) FROM GroupInboxMessage")
    suspend fun globalMessageCount(): Int

    @Query(
        "SELECT COALESCE(SUM(" +
            "LENGTH(CAST(chatRoomId AS BLOB)) + LENGTH(CAST(rumorId AS BLOB)) + " +
            "COALESCE(LENGTH(CAST(wrapId AS BLOB)), 0) + LENGTH(CAST(conversationId AS BLOB)) + " +
            "LENGTH(CAST(participants AS BLOB)) + LENGTH(CAST(senderPublicKey AS BLOB)) + " +
            "LENGTH(CAST(rumorJson AS BLOB)) + COALESCE(LENGTH(CAST(signingSessionId AS BLOB)), 0)" +
            "), 0) FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId"
    )
    suspend fun roomMessageBytes(chatRoomId: String): Long

    @Query(
        "SELECT COALESCE(SUM(" +
            "LENGTH(CAST(chatRoomId AS BLOB)) + LENGTH(CAST(rumorId AS BLOB)) + " +
            "COALESCE(LENGTH(CAST(wrapId AS BLOB)), 0) + LENGTH(CAST(conversationId AS BLOB)) + " +
            "LENGTH(CAST(participants AS BLOB)) + LENGTH(CAST(senderPublicKey AS BLOB)) + " +
            "LENGTH(CAST(rumorJson AS BLOB)) + COALESCE(LENGTH(CAST(signingSessionId AS BLOB)), 0)" +
            "), 0) FROM GroupInboxMessage"
    )
    suspend fun globalMessageBytes(): Long

    @Query("SELECT * FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId ORDER BY receivedAt ASC, rumorId ASC LIMIT 1")
    suspend fun nextRoomMessageToEvict(chatRoomId: String): GroupInboxMessage?

    @Query("SELECT * FROM GroupInboxMessage ORDER BY receivedAt ASC, chatRoomId ASC, rumorId ASC LIMIT 1")
    suspend fun nextGlobalMessageToEvict(): GroupInboxMessage?

    @Query("UPDATE GroupInboxWrap SET wrapJson = '' WHERE id = :wrapId")
    suspend fun blankWrap(wrapId: HexKey)

    @Query("DELETE FROM GroupInboxMessage WHERE chatRoomId = :chatRoomId AND rumorId = :rumorId")
    suspend fun deleteMessage(chatRoomId: String, rumorId: HexKey): Int

    private fun messageBytes(message: GroupInboxMessage): Long = listOfNotNull(
        message.chatRoomId,
        message.rumorId,
        message.wrapId,
        message.conversationId,
        message.participants,
        message.senderPublicKey,
        message.rumorJson,
        message.signingSessionId,
    ).sumOf { it.encodeToByteArray().size.toLong() }

    private suspend fun pruneMessageRoom(chatRoomId: String, maxRows: Int, maxBytes: Long) {
        while (roomMessageCount(chatRoomId) > maxRows || roomMessageBytes(chatRoomId) > maxBytes) {
            val row = nextRoomMessageToEvict(chatRoomId) ?: return
            row.wrapId?.let { blankWrap(it) }
            deleteMessage(row.chatRoomId, row.rumorId)
        }
    }

    private suspend fun pruneMessageGlobal(maxRows: Int, maxBytes: Long) {
        while (globalMessageCount() > maxRows || globalMessageBytes() > maxBytes) {
            val row = nextGlobalMessageToEvict() ?: return
            row.wrapId?.let { blankWrap(it) }
            deleteMessage(row.chatRoomId, row.rumorId)
        }
    }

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

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPublication(publication: GroupInboxPublication): Long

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
