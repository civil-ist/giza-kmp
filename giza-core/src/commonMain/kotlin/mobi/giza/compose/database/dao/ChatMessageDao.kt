package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatLinkPreview
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.nostr.LinkPreviews
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow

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

/**
 * Whether the `ChatMessage` row in scope is a reply attached to a thread: an attachable kind (bound
 * as `:attachableTypes`), not naming itself, under a root that is a plain channel line of the same
 * room. `ChatThreads.partitionTranscript` applies the same rule in Kotlin.
 */
private const val ATTACHED_REPLY =
    "(threadRootEventId IS NOT NULL AND messageType IN (:attachableTypes) " +
        "AND (marmotInnerEventId IS NULL OR marmotInnerEventId != threadRootEventId) " +
        "AND EXISTS (SELECT 1 FROM ChatMessage AS threadRoot WHERE threadRoot.chatRoomId = ChatMessage.chatRoomId " +
        "AND threadRoot.marmotInnerEventId = ChatMessage.threadRootEventId " +
        "AND threadRoot.threadRootEventId IS NULL AND threadRoot.messageType = 'message'))"

@Dao
abstract class ChatMessageDao {
    /**
     * A window of the room's channel, in the transcript's order, as it changes: its newest [limit]
     * lines, leaving out every reply attached to a thread (docs/android-performance.md, Phase 2.2).
     * A thread is counted by [observeThreadSummaries] and read by [observeThread] when it is opened;
     * a room an agent works in holds fifty replies for every line in its channel, and reading them
     * with the channel made the channel cost the whole history.
     *
     * A reply attaches when it is of an [attachableTypes] kind, does not name itself, and its root is
     * a plain line of this room's channel -- the rule `ChatThreads.partitionTranscript` applies. Any
     * other line naming a root, a late joiner's orphan among them, stays in the channel. The
     * `(chatRoomId, createdAt, id)` index hands rows over in order, so the limit stops the scan.
     * [Int.MAX_VALUE] is the whole channel.
     */
    @Transaction
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND NOT (" +
            ATTACHED_REPLY +
            ") ORDER BY createdAt DESC, id DESC LIMIT :limit"
    )
    abstract fun observeChatMessagesByChatRoomId(
        chatRoomId: String,
        attachableTypes: List<String>,
        limit: Int,
    ): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>>

    /** Every thread of [chatRoomId], counted: what the channel's chips say, as it changes. */
    @Query(
        "SELECT threadRootEventId AS rootId, " +
            "SUM(CASE WHEN messageType IN (:nonReplyTypes) THEN 0 ELSE 1 END) AS replyCount, " +
            "COUNT(*) AS total, MAX(createdAt) AS lastReplyAt " +
            "FROM ChatMessage WHERE chatRoomId = :chatRoomId AND " + ATTACHED_REPLY +
            " GROUP BY threadRootEventId"
    )
    abstract fun observeThreadSummaries(
        chatRoomId: String,
        attachableTypes: List<String>,
        nonReplyTypes: List<String>,
    ): Flow<List<mobi.giza.compose.database.model.intermdiate.ThreadSummaryRow>>

    /** One thread of [chatRoomId]: its root and the replies attached to it, oldest first. */
    @Transaction
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND (" +
            "(marmotInnerEventId = :rootId AND threadRootEventId IS NULL AND messageType = 'message') OR (" +
            "threadRootEventId = :rootId AND messageType IN (:attachableTypes) " +
            "AND (marmotInnerEventId IS NULL OR marmotInnerEventId != :rootId))" +
            ") ORDER BY createdAt ASC, id ASC"
    )
    abstract fun observeThread(
        chatRoomId: String,
        rootId: String,
        attachableTypes: List<String>,
    ): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>>

    /**
     * Every agent approval prompt and answer in [chatRoomId], in its channel or its threads: few,
     * and what the room's pending-approval strip and its decisions read whatever the transcript's
     * window holds -- a prompt older than the window, or in a thread, still waits on someone.
     */
    @Transaction
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND messageType IN (:approvalTypes) " +
            "ORDER BY createdAt DESC, id DESC"
    )
    abstract fun observeApprovalLines(
        chatRoomId: String,
        approvalTypes: List<String>,
    ): Flow<List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>>

    /** One line of [chatRoomId] by its row, with what a transcript row reads beside it. */
    @Transaction
    @Query("SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND id = :id")
    abstract suspend fun getLocalChatMessageInRoom(
        chatRoomId: String,
        id: Long,
    ): mobi.giza.compose.database.model.intermdiate.LocalChatMessage?

    /** The earliest line of [chatRoomId] carried by any of [eventIds] (an inner event or a payload). */
    @Transaction
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId " +
            "AND (marmotInnerEventId IN (:eventIds) OR giftWrapPayloadId IN (:eventIds)) " +
            "ORDER BY createdAt ASC, id ASC LIMIT 1"
    )
    abstract suspend fun getLocalChatMessageInRoomByEventIds(
        chatRoomId: String,
        eventIds: List<String>,
    ): mobi.giza.compose.database.model.intermdiate.LocalChatMessage?

    @Transaction
    @Query(TRANSCRIPT)
    abstract suspend fun getChatMessagesByChatRoomId(chatRoomId: String): List<mobi.giza.compose.database.model.intermdiate.LocalChatMessage>

    @Query("SELECT * FROM ChatMessage WHERE giftWrapPayloadId = :giftWrapPayloadId ORDER BY createdAt DESC")
    abstract suspend fun getChatMessagesByGiftWrapPayloadId(giftWrapPayloadId: HexKey): ChatMessage?

    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId " +
            "AND LOWER(giftWrapPayloadId) = LOWER(:giftWrapPayloadId) " +
            "ORDER BY createdAt DESC LIMIT 1"
    )
    abstract suspend fun getChatMessageByRoomAndGiftWrapPayloadId(
        chatRoomId: String,
        giftWrapPayloadId: HexKey,
    ): ChatMessage?

    @Query("SELECT * FROM ChatMessage WHERE marmotInnerEventId = :marmotInnerEventId ORDER BY createdAt DESC")
    abstract suspend fun getChatMessagesByMarmotInnerEventId(marmotInnerEventId: HexKey): ChatMessage?

    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId " +
            "AND LOWER(marmotInnerEventId) = LOWER(:marmotInnerEventId) " +
            "ORDER BY createdAt DESC LIMIT 1"
    )
    abstract suspend fun getChatMessageByRoomAndMarmotInnerEventId(
        chatRoomId: String,
        marmotInnerEventId: HexKey,
    ): ChatMessage?

    @Query("SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND marmotInnerEventId IN (:marmotInnerEventIds)")
    abstract suspend fun getByRoomAndMarmotInnerEventIds(
        chatRoomId: String,
        marmotInnerEventIds: List<HexKey>,
    ): List<ChatMessage>

    /**
     * The messages this device sent in [chatRoomId] whose protocol id -- the NIP-17 rumor id, or
     * the Marmot inner event id -- is one of [protocolIds]. What an inbound event citing those ids
     * can confirm (docs/delivery-receipts.md, D4). Ids are lowercase hex, as `EventHasher` makes them.
     */
    @Query(
        "SELECT * FROM ChatMessage WHERE chatRoomId = :chatRoomId AND isUserMessage = 1 " +
            "AND (giftWrapPayloadId IN (:protocolIds) OR marmotInnerEventId IN (:protocolIds))"
    )
    abstract suspend fun getOwnMessagesByProtocolIds(chatRoomId: String, protocolIds: List<HexKey>): List<ChatMessage>

    @Query("SELECT * FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId ORDER BY createdAt DESC")
    abstract suspend fun getChatMessagesByMarmotGroupEventId(marmotGroupEventId: HexKey): ChatMessage?

    /** Deferred remote direct messages, including the metadata needed to reopen them after a restart. */
    @Query(
        "SELECT * FROM ChatMessage WHERE messageType IN (:unresolvedTypes) " +
            "AND marmotGroupEventId IS NOT NULL AND marmotInnerEventId IS NOT NULL " +
            "AND directMessageRecipientPublicKey IS NOT NULL ORDER BY createdAt ASC, id ASC"
    )
    abstract suspend fun getUnresolvedDirectMessages(unresolvedTypes: Collection<String>): List<ChatMessage>

    /** How many times one system line has been written, so a redelivery does not write it again. */
    @Query(
        "SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND messageType = :messageType " +
            "AND senderPublicKey = :senderPublicKey AND content = :content"
    )
    abstract suspend fun countLines(chatRoomId: String, messageType: String, senderPublicKey: HexKey, content: String): Int

    @Query("SELECT * FROM ChatMessage WHERE frostSigningSessionId = :sessionId ORDER BY id ASC")
    abstract suspend fun getLinesForSigningSession(sessionId: String): List<ChatMessage>

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE frostSigningSessionId = :sessionId AND messageType = :messageType")
    abstract suspend fun countSessionLines(sessionId: String, messageType: String): Int

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND frostSigningSessionId = :sessionId AND messageType = :messageType")
    abstract suspend fun countSessionRoomLines(chatRoomId: String, sessionId: String, messageType: String): Int

    @Query("SELECT COUNT(*) FROM ChatMessage WHERE chatRoomId = :chatRoomId AND senderPublicKey = :senderPublicKey")
    abstract suspend fun countChatMessagesBySenderPublicKey(chatRoomId: HexKey, senderPublicKey: HexKey): Int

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
    abstract suspend fun getResolvedMarmotGroupEventIds(
        chatRoomId: String,
        unresolvedTypes: Collection<String>
    ): List<HexKey>

    @Query(
        "SELECT DISTINCT marmotGroupEventId FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes)"
    )
    abstract suspend fun getUnresolvedMarmotGroupEventIds(
        chatRoomId: String,
        unresolvedTypes: Collection<String>,
    ): List<HexKey>

    @Query(
        "SELECT MAX(updatedAt) FROM ChatMessage " +
            "WHERE chatRoomId = :chatRoomId AND marmotGroupEventId IS NOT NULL " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND NOT (marmotInnerEventId IS NOT NULL AND directMessageRecipientPublicKey IS NOT NULL)"
    )
    abstract suspend fun getMaxUnresolvedOuterMarmotUpdatedAt(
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
    abstract suspend fun getUntriedUnresolvedOuterMarmotGroupEvents(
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
    abstract suspend fun getOldestUntriedUnresolvedOuterMarmotGroupEvents(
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
    abstract suspend fun getTriedUnresolvedOuterMarmotGroupEvents(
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
    abstract suspend fun markUnresolvedOuterMarmotEventsAttempted(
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
    abstract suspend fun getChatRoomIdsWithUnresolvedOuterMarmotEvents(
        userPublicKey: HexKey,
        unresolvedTypes: Collection<String>,
    ): List<String>

    @Query(
        "DELETE FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND marmotInnerEventId IS NULL " +
            "AND directMessageRecipientPublicKey IS NULL"
    )
    abstract suspend fun deleteUnresolvedByMarmotGroupEventId(
        marmotGroupEventId: HexKey,
        unresolvedTypes: Collection<String>,
    ): Int

    @Query(
        "DELETE FROM ChatMessage WHERE marmotGroupEventId = :marmotGroupEventId " +
            "AND marmotInnerEventId = :marmotInnerEventId " +
            "AND messageType IN (:unresolvedTypes) " +
            "AND directMessageRecipientPublicKey IS NULL"
    )
    abstract suspend fun deleteProtocolFailureMarkerByMarmotGroupEventId(
        marmotGroupEventId: HexKey,
        marmotInnerEventId: HexKey,
        unresolvedTypes: Collection<String>,
    ): Int

    /** Whether any line of [messageType] is on this device: a voice call before, say. */
    @Query("SELECT EXISTS(SELECT 1 FROM ChatMessage WHERE messageType = :messageType)")
    abstract suspend fun hasAnyOfType(messageType: String): Boolean

    /** Writes the line and nothing else. Call [upsert], which also files its link preview. */
    @Upsert
    abstract suspend fun upsertRow(chatMessage: ChatMessage): Long

    /**
     * Writes a chat line, and files the link preview its rumor carries, if a receiver should
     * show it. docs/link-previews.md, Phase 3.
     *
     * Every one of the thirty-odd places that makes a chat line comes through here, and every
     * line carrying somebody's words points at a stored rumor, which is written before the line
     * is. Filing the preview here rather than at each of them is what keeps a new write site, a
     * reindex or a reconciliation from leaving one out.
     */
    @Transaction
    open suspend fun upsert(chatMessage: ChatMessage): Long {
        val rowId = upsertRow(chatMessage)
        fileLinkPreview(chatMessage)
        return rowId
    }

    @Query("SELECT id, kind, tags, content, createdAt FROM MarmotInnerEvent WHERE id = :id")
    abstract suspend fun getMarmotInnerLinkPreviewSource(id: HexKey): LinkPreviewSource?

    @Query("SELECT id, kind, tags, content, createdAt FROM GiftWrapPayload WHERE id = :id")
    abstract suspend fun getGiftWrapLinkPreviewSource(id: HexKey): LinkPreviewSource?

    @Query("SELECT EXISTS(SELECT 1 FROM ChatLinkPreview WHERE id = :id)")
    abstract suspend fun hasLinkPreview(id: HexKey): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertLinkPreview(preview: ChatLinkPreview): Long

    @Query("SELECT * FROM ChatLinkPreview WHERE id = :id")
    abstract suspend fun getLinkPreview(id: HexKey): ChatLinkPreview?

    /**
     * The preview [chatMessage]'s rumor carries, filed once and only if [LinkPreviews] accepts
     * it for the words it came with (D5). A line updated again files nothing new.
     */
    protected open suspend fun fileLinkPreview(chatMessage: ChatMessage) {
        if (chatMessage.messageType != ChatMessage.TYPE_MESSAGE &&
            chatMessage.messageType != ChatMessage.TYPE_DIRECT_MESSAGE
        ) {
            return
        }
        val innerId = chatMessage.marmotInnerEventId
        val payloadId = chatMessage.giftWrapPayloadId
        val source = when {
            innerId != null -> getMarmotInnerLinkPreviewSource(innerId)
            payloadId != null -> getGiftWrapLinkPreviewSource(payloadId)
            else -> null
        } ?: return
        if (source.kind != ChatEvent.KIND && source.kind != ChatMessageEvent.KIND) return
        if (source.tags.none { it.firstOrNull() == LinkPreviews.TAG }) return
        if (hasLinkPreview(source.id)) return

        val parsed = LinkPreviews.parseTag(source.tags)
        val accepted = parsed?.let { LinkPreviews.acceptForMessage(it, source.content, source.createdAt.epochSeconds) }
        if (accepted == null) {
            Logger.withTag("ChatMessageDao").i { "Dropped the link preview on ${source.id.take(8)}…: it does not belong to its message" }
            return
        }
        insertLinkPreview(
            if (innerId != null) {
                ChatLinkPreview.of(accepted, marmotInnerEventId = source.id)
            } else {
                ChatLinkPreview.of(accepted, giftWrapPayloadId = source.id)
            }
        )
    }

    @Query("UPDATE ChatMessage SET giftWrapPayloadId = :newId WHERE giftWrapPayloadId = :oldId")
    abstract suspend fun rekeyGiftWrapPayloadId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatMessage SET marmotInnerEventId = :newId WHERE marmotInnerEventId = :oldId")
    abstract suspend fun rekeyMarmotInnerEventId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatMessage SET replyToEventId = :newId WHERE LOWER(replyToEventId) = LOWER(:oldId)")
    abstract suspend fun rekeyReplyToEventId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatMessage SET threadRootEventId = :newId WHERE LOWER(threadRootEventId) = LOWER(:oldId)")
    abstract suspend fun rekeyThreadRootEventId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatLinkPreview SET id = :newId, giftWrapPayloadId = :newId WHERE giftWrapPayloadId = :oldId")
    abstract suspend fun rekeyLinkPreviewGiftWrapPayloadId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatLinkPreview SET id = :newId, marmotInnerEventId = :newId WHERE marmotInnerEventId = :oldId")
    abstract suspend fun rekeyLinkPreviewMarmotInnerEventId(oldId: HexKey, newId: HexKey): Int

    @Query("DELETE FROM ChatLinkPreview WHERE giftWrapPayloadId = :payloadId")
    abstract suspend fun deleteLinkPreviewByGiftWrapPayloadId(payloadId: HexKey): Int

    @Query("DELETE FROM ChatLinkPreview WHERE marmotInnerEventId = :innerEventId")
    abstract suspend fun deleteLinkPreviewByMarmotInnerEventId(innerEventId: HexKey): Int
}

/** The columns of a stored rumor a link preview is read from. */
data class LinkPreviewSource(
    val id: HexKey,
    val kind: Int,
    val tags: Array<Array<String>>,
    val content: String,
    val createdAt: Instant,
)