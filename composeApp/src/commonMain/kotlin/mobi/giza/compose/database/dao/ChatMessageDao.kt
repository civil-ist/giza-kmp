package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import mobi.giza.compose.database.model.ChatMessage
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

data class UnresolvedOuterMarmotEvent(
    val marmotGroupEventId: HexKey,
    val createdAt: Instant,
    val id: Long,
)

/**
 * The room's transcript, newest first -- the order the feed's `reverseLayout` draws from the
 * bottom up, so the first row is the line sitting above the composer.
 *
 * `id DESC` is not decoration. [mobi.giza.compose.database.converters.GizaConverters]
 * stores an `Instant` as epoch seconds, so lines written inside one second tie: a ceremony
 * puts a dozen into a room faster than that, and a request with the answer it triggers
 * routinely lands inside one. `createdAt DESC` alone left those to whatever order the sorter
 * produced -- the rows as scanned, which under a descending query drew a same-second burst
 * backwards, and is free to change under a new index or a different plan, swapping two lines
 * in a transcript the user has already read.
 *
 * The key [ChatRoomDao] already breaks its last-message tie on, which is what makes the chat
 * list's preview and the bottom of the room it opens name the same line.
 *
 * One constant for both reads because they are the same list: the snapshot a screen loads
 * with and the flow it then follows must not order it differently.
 */
private const val TRANSCRIPT =
    "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId ORDER BY createdAt DESC, id DESC"

@Dao
interface ChatMessageDao {
    @Transaction
    @Query(TRANSCRIPT)
    fun observeChatMessagesByChatRoomId(chatRoomId: String): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>>

    @Transaction
    @Query(TRANSCRIPT)
    suspend fun getChatMessagesByChatRoomId(chatRoomId: String): List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>

    @Query("SELECT * FROM ChatMessage WHERE giftWrapPayloadId = :giftWrapPayloadId ORDER BY createdAt DESC")
    suspend fun getChatMessagesByGiftWrapPayloadId(giftWrapPayloadId: HexKey): ChatMessage?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM ChatMessage WHERE chatRoomId = :chatRoomId AND giftWrapPayloadId IN (:payloadIds))"
    )
    suspend fun hasAnyMessageForGiftWrapPayloads(chatRoomId: String, payloadIds: List<HexKey>): Boolean

    @Query("SELECT * FROM ChatMessage WHERE marmotInnerEventId = :marmotInnerEventId ORDER BY createdAt DESC")
    suspend fun getChatMessagesByMarmotInnerEventId(marmotInnerEventId: HexKey): ChatMessage?

    /**
     * The messages this device sent in [chatRoomId] whose protocol id -- the NIP-17 rumor id, or
     * the Marmot inner event id -- is one of [protocolIds]. What an inbound event citing those ids
     * can confirm (docs/delivery-receipts.md, D4). Ids are lowercase hex, as `EventHasher` makes them.
     */
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND isUserMessage = 1 " +
            "AND (giftWrapPayloadId IN (:protocolIds) OR marmotInnerEventId IN (:protocolIds))"
    )
    suspend fun getOwnMessagesByProtocolIds(chatRoomId: String, protocolIds: List<HexKey>): List<ChatMessage>

    @Query("SELECT * FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId ORDER BY createdAt DESC")
    suspend fun getChatMessagesByMarmotGroupEventId(marmotGroupEventId: HexKey): ChatMessage?

    /** Deferred remote direct messages, including the metadata needed to reopen them after a restart. */
    @Query(
        "SELECT * FROM ChatMessage WHERE messageType IN (:unresolvedTypes) " +
            "AND marmotGroupEventId IS NOT NULL AND marmotInnerEventId IS NOT NULL " +
            "AND directMessageRecipientPublicKey IS NOT NULL ORDER BY createdAt ASC, id ASC"
    )
    suspend fun getUnresolvedDirectMessages(unresolvedTypes: Collection<String>): List<ChatMessage>

    /** How many times one system line has been written, so a redelivery does not write it again. */
    @Query(
        "SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND messageType = :messageType " +
            "AND senderPublicKey = :senderPublicKey AND content = :content"
    )
    suspend fun countLines(chatRoomId: String, messageType: String, senderPublicKey: HexKey, content: String): Int

    @Query("SELECT * FROM ChatMessage WHERE frostSigningSessionId = :sessionId ORDER BY id ASC")
    suspend fun getLinesForSigningSession(sessionId: String): List<ChatMessage>

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE frostSigningSessionId = :sessionId AND messageType = :messageType")
    suspend fun countSessionLines(sessionId: String, messageType: String): Int

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND frostSigningSessionId = :sessionId AND messageType = :messageType")
    suspend fun countSessionRoomLines(chatRoomId: String, sessionId: String, messageType: String): Int

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND senderPublicKey = :senderPublicKey")
    suspend fun countChatMessagesBySenderPublicKey(chatRoomId: HexKey, senderPublicKey: HexKey): Int

    /**
     * The room's group events that already have something to show for them.
     *
     * One query so a replay can skip the events it has no business touching without
     * a lookup per event -- `marmotGroupEventId` carries no index, so each of those
     * is a scan of the whole table.
     *
     * [unresolvedTypes] is [mobi.giza.compose.database.model.ChatMessage.UNRESOLVED_MARMOT_TYPES]:
     * lines that stand in for a message still to come rather than reporting one.
     */
    @Query(
        "SELECT marmotGroupEventId FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType NOT IN (:unresolvedTypes)"
    )
    suspend fun getResolvedMarmotGroupEventIds(
        chatRoomId: String,
        unresolvedTypes: Collection<String>
    ): List<HexKey>

    @Query(
        "SELECT DISTINCT marmotGroupEventId FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes)"
    )
    suspend fun getUnresolvedMarmotGroupEventIds(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
    ): List<HexKey>

    @Query(
        "SELECT MAX(updatedAt) FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL)"
    )
    suspend fun getMaxUnresolvedOuterMarmotUpdatedAt(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
    ): Instant?

    @Query(
        "SELECT marmotGroupEventId, createdAt, id FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL) " +
            "AND updatedAt <= createdAt " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit"
    )
    suspend fun getUntriedUnresolvedOuterMarmotGroupEvents(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
        limit: Int,
    ): List<UnresolvedOuterMarmotEvent>

    @Query(
        "SELECT marmotGroupEventId, createdAt, id FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL) " +
            "AND updatedAt <= createdAt " +
            "ORDER BY id ASC LIMIT :limit"
    )
    suspend fun getOldestUntriedUnresolvedOuterMarmotGroupEvents(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
        limit: Int,
    ): List<UnresolvedOuterMarmotEvent>

    @Query(
        "SELECT marmotGroupEventId, createdAt, id FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL) " +
            "AND updatedAt > createdAt " +
            "ORDER BY updatedAt ASC, id ASC LIMIT :limit"
    )
    suspend fun getTriedUnresolvedOuterMarmotGroupEvents(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
        limit: Int,
    ): List<UnresolvedOuterMarmotEvent>

    @Query(
        "UPDATE ChatMessage " +
            "SET updatedAt = CASE WHEN :attemptedAt > createdAt THEN :attemptedAt ELSE createdAt + 1 END " +
            "WHERE chatRoomId = :chatRoomId " +
            "AND marmotGroupEventId IN (:marmotGroupEventIds) " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL)"
    )
    suspend fun markUnresolvedOuterMarmotEventsAttempted(
        chatRoomId: String,
        marmotGroupEventIds: List<HexKey>,
        unresolvedTypes: Collection<String>,
        attemptedAt: Instant,
    ): Int

    @Query(
        "SELECT DISTINCT cm.chatRoomId FROM ChatMessage cm " +
            "INNER JOIN ChatRoom cr ON cr.id = cm.chatRoomId " +
            "WHERE cr.userPublicKey = :userPublicKey " +
            "AND cm.marmotGroupEventId IS NOT NULL " +
            "AND cm.messageType IN (:unresolvedTypes) " +
            "AND NOT (cm.marmotInnerEventId IS NOT NULL AND cm.directMessageRecipientPublicKey IS NOT NULL)"
    )
    suspend fun getChatRoomIdsWithUnresolvedOuterMarmotEvents(
        userPublicKey: HexKey,
        unresolvedTypes: Collection<String>,
    ): List<String>

    @Query(
        "DELETE FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND marmotInnerEventId IS NULL " +
            "AND directMessageRecipientPublicKey IS NULL"
    )
    suspend fun deleteUnresolvedByMarmotGroupEventId(
        marmotGroupEventId: HexKey,
        unresolvedTypes: Collection<String>,
    ): Int

    @Query(
        "DELETE FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId " +
            "AND marmotInnerEventId = :marmotInnerEventId " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND directMessageRecipientPublicKey IS NULL"
    )
    suspend fun deleteProtocolFailureMarkerByMarmotGroupEventId(
        marmotGroupEventId: HexKey,
        marmotInnerEventId: HexKey,
        unresolvedTypes: Collection<String>,
    ): Int

    @Upsert
    suspend fun upsert(chatMessage: mobi.giza.compose.database.model.ChatMessage): Long
}