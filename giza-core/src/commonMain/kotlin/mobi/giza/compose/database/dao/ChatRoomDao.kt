package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Delete
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import kotlinx.coroutines.flow.Flow

/**
 * The chat-list queries carry the room's newest line with them.
 *
 * A correlated subquery rather than a `GROUP BY chatRoomId` with `MAX(createdAt)`: an
 * [mobi.giza.compose.database.model.ChatMessage] timestamp is stored to the second,
 * so a burst of ritual lines written in the same second ties, and the aggregate would
 * pick one of them arbitrarily. Falling back to `id DESC` breaks the tie on the order
 * the rows were actually written, which is the order the transcript shows them in.
 *
 * A room with nothing said in it sorts on when it was created, so a freshly made room
 * appears at the top where the user left it rather than at the bottom under everything.
 *
 * This is everything after the room's own columns, shared by [CHAT_ROOM_WITH_LAST_MESSAGE] and
 * [CHAT_ROOM_SUMMARY_WITH_LAST_MESSAGE].
 */
private const val CHAT_ROOM_WITH_LAST_MESSAGE_TAIL =
        "lastMessage.senderPublicKey AS lastMessage_senderPublicKey, " +
        "lastMessage.isUserMessage AS lastMessage_isUserMessage, " +
        "lastMessage.content AS lastMessage_content, " +
        "lastMessage.messageType AS lastMessage_messageType, " +
        "lastMessage.directMessageRecipientPublicKey AS lastMessage_directMessageRecipientPublicKey, " +
        "lastMessage.createdAt AS lastMessage_createdAt, " +
        "lastPreview.title AS lastMessage_linkPreviewTitle, " +
        "lastVoice.durationSeconds AS lastMessage_voiceDurationSeconds " +
        "FROM ChatRoom " +
        "LEFT JOIN ChatMessage AS lastMessage ON lastMessage.id = COALESCE((" +
        "SELECT id FROM ChatMessage " +
        "WHERE chatRoomId = ChatRoom.id AND deletedAt IS NULL " +
        "AND messageType NOT IN ('agentLifecycle', 'agentProgress', 'agentApprovalReply') " +
        "ORDER BY createdAt DESC, id DESC LIMIT 1" +
        "), (" +
        "SELECT id FROM ChatMessage " +
        "WHERE chatRoomId = ChatRoom.id AND deletedAt IS NULL " +
        "ORDER BY createdAt DESC, id DESC LIMIT 1" +
        ")) " +
        // The last line's link preview, for a line that is nothing but its link
        // (docs/link-previews.md, Phase 6). Keyed by the rumor, as the preview is.
        "LEFT JOIN ChatLinkPreview AS lastPreview " +
        "ON lastPreview.id = COALESCE(lastMessage.marmotInnerEventId, lastMessage.giftWrapPayloadId) " +
        // The last line's voice message, for a line that is nothing but one (docs/voice-messages.md,
        // Phase 6). Keyed by the rumor, as the attachment is; its first file is the recording.
        "LEFT JOIN ChatAttachment AS lastVoice " +
        "ON lastVoice.messageEventId = LOWER(COALESCE(lastMessage.marmotInnerEventId, lastMessage.giftWrapPayloadId)) " +
        "AND lastVoice.position = 0 "

private const val CHAT_ROOM_WITH_LAST_MESSAGE = "SELECT ChatRoom.*, " + CHAT_ROOM_WITH_LAST_MESSAGE_TAIL

/**
 * [CHAT_ROOM_WITH_LAST_MESSAGE] with the room's MLS state left behind: every column of `ChatRoom`
 * but `mlsGroupState`, which reads [ChatRoom.MLS_STATE_ELIDED] where there is state and null where
 * there is none. The state is the largest thing a room holds, it is encrypted at rest, and it
 * changes with every MLS message; a list that only asks "is this a group?" was loading and
 * decrypting all of it, for every room, on every message (docs/android-performance.md, Phase 1.3).
 */
private const val CHAT_ROOM_SUMMARY_WITH_LAST_MESSAGE =
    "SELECT ChatRoom.id, ChatRoom.userPublicKey, ChatRoom.subject, ChatRoom.description, " +
        "CASE WHEN ChatRoom.mlsGroupState IS NULL THEN NULL ELSE '" + ChatRoom.MLS_STATE_ELIDED + "' END AS mlsGroupState, " +
        "ChatRoom.initialGiftWrapPayloadId, ChatRoom.leftGroupAt, ChatRoom.joinedGroupAt, " +
        "ChatRoom.chronicleRequestedAt, ChatRoom.lastReadMessageId, " +
        "ChatRoom.notifications, ChatRoom.disappearingMessageSecs, ChatRoom.disappearingNoticeShownAt, " +
        "ChatRoom.blossomServerUrl, ChatRoom.createdAt, ChatRoom.updatedAt, ChatRoom.savedAt, " +
        "ChatRoom.viewedAt, ChatRoom.deletedAt, " +
        CHAT_ROOM_WITH_LAST_MESSAGE_TAIL

private const val ORDER_BY_LAST_ACTIVITY =
    "ORDER BY COALESCE(lastMessage.createdAt, ChatRoom.createdAt) DESC, ChatRoom.createdAt DESC"

@Dao
interface ChatRoomDao {
    @Transaction
    @Query(CHAT_ROOM_WITH_LAST_MESSAGE + "WHERE ChatRoom.id = :id AND ChatRoom.deletedAt IS NULL")
    suspend fun findChatRoomById(id: String): LocalChatRoom?

    /** The chat's Blossom server for this person's own files, or null for peer to peer only (docs/p2p-media-webtorrent.md, D8). */
    @Query("UPDATE ChatRoom SET blossomServerUrl = :serverUrl WHERE id = :chatRoomId")
    suspend fun setBlossomServerUrl(chatRoomId: String, serverUrl: String?)

    @Transaction
    @Query(
        CHAT_ROOM_WITH_LAST_MESSAGE +
            "WHERE ChatRoom.userPublicKey = :userPublicKey AND ChatRoom.deletedAt IS NULL " +
            ORDER_BY_LAST_ACTIVITY
    )
    suspend fun getChatRoomListByUserPublicKey(userPublicKey: String): List<LocalChatRoom>

    /**
     * Re-emits when a message lands as well as when a room changes -- the query reads
     * ChatMessage, so Room invalidates it on both, which is what keeps a row's preview
     * and its place in the order current without the list asking.
     */
    @Transaction
    @Query(
        CHAT_ROOM_WITH_LAST_MESSAGE +
            "WHERE ChatRoom.userPublicKey = :userPublicKey AND ChatRoom.deletedAt IS NULL " +
            ORDER_BY_LAST_ACTIVITY
    )
    fun observeChatRoomListByUserPublicKey(userPublicKey: String): Flow<List<LocalChatRoom>>

    /**
     * The chat list for display: [observeChatRoomListByUserPublicKey] without the MLS state (see
     * [CHAT_ROOM_SUMMARY_WITH_LAST_MESSAGE]). `mlsGroupState != null` still says which rooms are
     * groups; nothing may restore a group from these rows.
     */
    @Transaction
    @Query(
        CHAT_ROOM_SUMMARY_WITH_LAST_MESSAGE +
            "WHERE ChatRoom.userPublicKey = :userPublicKey AND ChatRoom.deletedAt IS NULL " +
            ORDER_BY_LAST_ACTIVITY
    )
    fun observeChatRoomSummaryListByUserPublicKey(userPublicKey: String): Flow<List<LocalChatRoom>>

    /** [observeChatRoomSummaryListByUserPublicKey], once. */
    @Transaction
    @Query(
        CHAT_ROOM_SUMMARY_WITH_LAST_MESSAGE +
            "WHERE ChatRoom.userPublicKey = :userPublicKey AND ChatRoom.deletedAt IS NULL " +
            ORDER_BY_LAST_ACTIVITY
    )
    suspend fun getChatRoomSummaryListByUserPublicKey(userPublicKey: String): List<LocalChatRoom>

    /**
     * The subgroups of [parentChatRoomId] this device actually holds rooms for.
     *
     * Deliberately not the answer to "what subgroups does this group have" --
     * that is `SubgroupManager.subgroupsOf`, which reads the parent's signed
     * certificates and so can name a child whose room has not been created, or
     * was created for somebody else. This names the ones there is something to
     * open.
     *
     * Soft-deleted rooms are excluded like everywhere else: a room the user has
     * cleared away should not reappear because its parent lists it.
     *
     * Read off the verified lineage, `GroupKeyStateParent`, so a room with two
     * parents is in both lists and a room whose state this device does not hold
     * is in neither.
     */
    @Transaction
    @Query(
        CHAT_ROOM_WITH_LAST_MESSAGE +
            "WHERE ChatRoom.id IN (SELECT chatRoomId FROM GroupKeyStateParent " +
            "WHERE parentChatRoomId = :parentChatRoomId) AND ChatRoom.deletedAt IS NULL " +
            ORDER_BY_LAST_ACTIVITY
    )
    fun observeByParentChatRoomId(parentChatRoomId: String): Flow<List<LocalChatRoom>>

    /**
     * The ids of every room holding MLS state that this device is still in. What the
     * Marmot engine restores at startup -- ids only, because it loads each state on
     * its own and the relations the room queries above carry would be wasted here.
     */
    @Query("SELECT id FROM ChatRoom WHERE mlsGroupState IS NOT NULL AND deletedAt IS NULL AND leftGroupAt IS NULL")
    suspend fun getChatRoomIdsWithMlsState(): List<String>

    @Query("SELECT id FROM ChatRoom WHERE LOWER(userPublicKey) = LOWER(:ownerPublicKey) AND mlsGroupState IS NOT NULL AND deletedAt IS NULL AND leftGroupAt IS NULL")
    suspend fun getChatRoomIdsWithMlsStateForOwner(ownerPublicKey: String): List<String>

    @Query("SELECT mlsGroupState FROM ChatRoom WHERE id = :id")
    suspend fun getMlsGroupState(id: String): String?

    @Query("SELECT COUNT(*) > 0 FROM ChatRoom WHERE id = :id")
    suspend fun exists(id: String): Boolean

    @Query("SELECT COUNT(*) > 0 FROM ChatRoom WHERE id = :id AND LOWER(userPublicKey) = LOWER(:ownerPublicKey) AND deletedAt IS NULL AND leftGroupAt IS NULL")
    suspend fun isActiveRoomForOwner(id: String, ownerPublicKey: String): Boolean

    @Query("SELECT * FROM ChatRoom WHERE id = :id LIMIT 1")
    suspend fun getChatRoomByIdIncludingDeleted(id: String): ChatRoom?

    /**
     * Names a room that has no name yet, and leaves a named one alone (Curare's fix). In SQL rather
     * than read-modify-write so it cannot overwrite a name another writer has just given the room, and
     * conditional so a backlog read newest first cannot replace the name with an older one.
     */
    @Query("UPDATE ChatRoom SET subject = :subject WHERE id = :id AND subject IS NULL")
    suspend fun nameIfUnnamed(id: String, subject: String)

    @Query("UPDATE ChatRoom SET mlsGroupState = :mlsGroupState WHERE id = :id")
    suspend fun updateMlsGroupState(id: String, mlsGroupState: String?)

    @Upsert
    suspend fun upsert(chatRoom: ChatRoom)

    @Query("UPDATE ChatRoom SET initialGiftWrapPayloadId = :newId WHERE initialGiftWrapPayloadId = :oldId")
    suspend fun rekeyInitialGiftWrapPayloadId(oldId: String, newId: String): Int

    @Delete
    suspend fun delete(chatRoom: ChatRoom)

}
