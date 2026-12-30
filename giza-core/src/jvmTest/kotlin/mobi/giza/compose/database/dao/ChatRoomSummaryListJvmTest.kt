package mobi.giza.compose.database.dao

import androidx.room3.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The chat list's summary rows carry everything the list draws but the MLS state
 * (docs/android-performance.md, Phase 1.3): a group still reads as a group, a room without state
 * still reads as none, the newest line and the order are the full query's, and a summary row
 * refuses to restore a group rather than restoring garbage.
 */
class ChatRoomSummaryListJvmTest {

    private val database: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun tearDown() = database.close()

    private val user = "a".repeat(64)
    private val groupId = "b".repeat(64)
    private val directId = "c".repeat(64)

    private suspend fun seed() {
        val profileEvent = "0e".repeat(32)
        database.nostrEventDao().upsert(
            NostrEvent(
                id = profileEvent,
                pubKey = user,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(1),
            )
        )
        database.profileDao().upsert(Profile(publicKey = user, nostrEventId = profileEvent))
        database.chatRoomDao().upsert(
            ChatRoom(id = groupId, userPublicKey = user, subject = "A group", description = null, mlsGroupState = "ab".repeat(4096))
        )
        database.chatRoomDao().upsert(
            ChatRoom(id = directId, userPublicKey = user, subject = null, description = null, mlsGroupState = null)
        )
        listOf(groupId to 10L, directId to 20L, groupId to 5L).forEach { (room, at) ->
            database.chatMessageDao().upsert(
                ChatMessage(
                    chatRoomId = room,
                    senderPublicKey = user,
                    content = "line at $at",
                    isUserMessage = true,
                    giftWrapPayloadId = null,
                    marmotInnerEventId = null,
                    marmotGroupEventId = null,
                    createdAt = Instant.fromEpochSeconds(at),
                )
            )
        }
    }

    @Test
    fun `summary rows elide the MLS state and keep everything the list draws`(): Unit = runBlocking {
        seed()
        val full = database.chatRoomDao().getChatRoomListByUserPublicKey(user)
        val summary = database.chatRoomDao().observeChatRoomSummaryListByUserPublicKey(user).first()

        assertEquals(full.map { it.chatRoom.id }, summary.map { it.chatRoom.id }, "the same rooms, in the same order")
        assertEquals(listOf(directId, groupId), summary.map { it.chatRoom.id })
        assertEquals(full.map { it.lastChatMessage }, summary.map { it.lastChatMessage }, "the same newest lines")
        assertEquals("line at 10", summary.single { it.chatRoom.id == groupId }.lastChatMessage?.content)

        val group = summary.single { it.chatRoom.id == groupId }.chatRoom
        val direct = summary.single { it.chatRoom.id == directId }.chatRoom
        assertEquals(ChatRoom.MLS_STATE_ELIDED, group.mlsGroupState, "a group still reads as a group")
        assertNull(direct.mlsGroupState, "a room with no state still reads as none")
        assertEquals(
            full.single { it.chatRoom.id == groupId }.chatRoom.copy(mlsGroupState = ChatRoom.MLS_STATE_ELIDED),
            group,
            "every other column is the full query's",
        )
        assertEquals(summary, database.chatRoomDao().getChatRoomSummaryListByUserPublicKey(user))
    }

    @Test
    fun `a summary row refuses to restore a group`(): Unit = runBlocking {
        seed()
        val group = database.chatRoomDao().getChatRoomSummaryListByUserPublicKey(user).single { it.chatRoom.id == groupId }
        assertFailsWith<IllegalStateException> { group.chatRoom.toMlsGroup() }
    }

    @Test
    fun `a transcript window is the newest lines, and a line older than it is found on its own`(): Unit = runBlocking {
        seed()
        val window = database.chatMessageDao().observeChatMessagesByChatRoomId(groupId, mobi.giza.compose.nostr.ChatThreads.ATTACHABLE_TYPES.toList(), 1).first()
        assertEquals(listOf("line at 10"), window.map { it.chatMessage.content }, "the newest line only")

        val older = database.chatMessageDao().observeChatMessagesByChatRoomId(groupId, attachable, Int.MAX_VALUE).first().last()
        assertEquals("line at 5", older.chatMessage.content)
        assertEquals(older.chatMessage, database.chatMessageDao().getLocalChatMessageInRoom(groupId, older.chatMessage.id)?.chatMessage)
        assertNull(database.chatMessageDao().getLocalChatMessageInRoom(directId, older.chatMessage.id), "not from another room")
        assertNull(database.chatMessageDao().getLocalChatMessageInRoomByEventIds(groupId, listOf("f".repeat(64))))
    }

    @Test
    fun `the channel leaves a thread's replies out, counts them, and the thread reads them whole`(): Unit = runBlocking {
        seed()
        suspend fun inner(id: String, at: Long) = database.marmotInnerEventDao().upsert(
            mobi.giza.compose.database.model.MarmotInnerEvent(
                id = id,
                publicKey = user,
                chatRoomId = groupId,
                tags = emptyArray(),
                content = "",
                createdAt = Instant.fromEpochSeconds(at),
            )
        )
        suspend fun line(content: String, at: Long, innerId: String? = null, root: String? = null, type: String = ChatMessage.TYPE_MESSAGE) =
            database.chatMessageDao().upsert(
                ChatMessage(
                    chatRoomId = groupId,
                    senderPublicKey = user,
                    content = content,
                    isUserMessage = true,
                    giftWrapPayloadId = null,
                    marmotInnerEventId = innerId,
                    marmotGroupEventId = null,
                    threadRootEventId = root,
                    messageType = type,
                    createdAt = Instant.fromEpochSeconds(at),
                )
            )
        val rootId = "1".repeat(64)
        val missingRoot = "3".repeat(64)
        inner(rootId, 1)
        line("old root", 1, innerId = rootId)
        line("early reply", 2, root = rootId)
        line("progress", 50, root = rootId, type = ChatMessage.TYPE_AGENT_PROGRESS)
        line("approval", 60, root = rootId, type = ChatMessage.TYPE_AGENT_APPROVAL)
        repeat(30) { line("reply $it", 200L + it, root = rootId) }
        line("orphan", 300, root = missingRoot)

        val dao = database.chatMessageDao()
        val channel = dao.observeChatMessagesByChatRoomId(groupId, attachable, Int.MAX_VALUE).first().map { it.chatMessage.content }
        assertEquals(listOf("orphan", "line at 10", "line at 5", "old root"), channel, "the channel, without the thread's replies")
        assertEquals(listOf("orphan", "line at 10"), dao.observeChatMessagesByChatRoomId(groupId, attachable, 2).first().map { it.chatMessage.content })

        val summary = dao.observeThreadSummaries(groupId, attachable, mobi.giza.compose.nostr.ChatThreads.NON_REPLY_TYPES.toList()).first().single()
        assertEquals(rootId, summary.rootId)
        assertEquals(32, summary.replyCount, "the early reply, the approval prompt and thirty replies")
        assertEquals(33, summary.total, "and the progress notice")
        assertEquals(Instant.fromEpochSeconds(229), summary.lastReplyAt)

        val threadRows = dao.observeThread(groupId, rootId, attachable).first()
        val thread = mobi.giza.compose.nostr.ChatThreads.threadFrom(rootId, threadRows)!!
        assertEquals("old root", thread.root.chatMessage.content)
        assertEquals(33, thread.replies.size)
        assertEquals("early reply", thread.replies.first().chatMessage.content)
        assertEquals(thread.summary().replyCount, summary.replyCount, "the chip and the thread agree")

        line("channel approval", 0, type = ChatMessage.TYPE_AGENT_APPROVAL)
        val approvals = dao.observeApprovalLines(groupId, ChatMessage.AGENT_APPROVAL_TYPES.toList()).first()
        assertEquals(
            listOf("approval", "channel approval"),
            approvals.map { it.chatMessage.content },
            "a thread's prompt, and a channel prompt older than any window",
        )
    }

    private val attachable = mobi.giza.compose.nostr.ChatThreads.ATTACHABLE_TYPES.toList()
}
