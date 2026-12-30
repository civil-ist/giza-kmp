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
        val window = database.chatMessageDao().observeChatMessagesByChatRoomId(groupId, 1).first()
        assertEquals(listOf("line at 10"), window.map { it.chatMessage.content }, "the newest line only")

        val older = database.chatMessageDao().observeChatMessagesByChatRoomId(groupId, Int.MAX_VALUE).first().last()
        assertEquals("line at 5", older.chatMessage.content)
        assertEquals(older.chatMessage, database.chatMessageDao().getLocalChatMessageInRoom(groupId, older.chatMessage.id)?.chatMessage)
        assertNull(database.chatMessageDao().getLocalChatMessageInRoom(directId, older.chatMessage.id), "not from another room")
        assertNull(database.chatMessageDao().getLocalChatMessageInRoomByEventIds(groupId, listOf("f".repeat(64))))
    }

    @Test
    fun `a transcript window counts the channel's lines and brings in every thread it touches, whole`(): Unit = runBlocking {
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
        suspend fun line(content: String, at: Long, innerId: String? = null, root: String? = null) =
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
                    createdAt = Instant.fromEpochSeconds(at),
                )
            )
        val rootId = "1".repeat(64)
        val earlyReplyId = "2".repeat(64)
        inner(rootId, 1)
        inner(earlyReplyId, 2)
        line("old root", 1, innerId = rootId)
        line("early reply", 2, innerId = earlyReplyId, root = rootId)
        line("recent reply", 100, root = rootId)
        repeat(30) { line("reply noise $it", 200L + it, root = rootId) }

        // The newest channel line is "line at 10"; the thread's replies are newer, its root older.
        val window = database.chatMessageDao().observeChatMessagesByChatRoomId(groupId, 1).first()
        val contents = window.map { it.chatMessage.content }
        assertEquals(listOf("line at 10"), window.filter { it.chatMessage.threadRootEventId == null && it.chatMessage.content.startsWith("line") }.map { it.chatMessage.content })
        assertTrue("old root" in contents, "a reply's root comes with it, however old")
        assertTrue("early reply" in contents, "and so does the rest of its thread")
        assertTrue("line at 5" !in contents, "an older channel line does not")
        assertEquals(contents.size, contents.distinct().size)
    }
}
