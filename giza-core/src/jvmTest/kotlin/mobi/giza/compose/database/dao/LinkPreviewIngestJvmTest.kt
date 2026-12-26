package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.LinkPreviews

/**
 * docs/link-previews.md, Phase 3: a preview is filed by `ChatMessageDao.upsert` from the rumor
 * its line points at, for every family of chat line, and only when a receiver should show it.
 */
class LinkPreviewIngestJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val user = "a".repeat(64)
    private val sender = "b".repeat(64)
    private val room = "11".repeat(32)
    private val at = Instant.fromEpochSeconds(1_766_361_600L)
    private val url = "https://example.com/article"
    private val words = "look at $url"

    private val previewTag = LinkPreviews.assembleTag(
        LinkPreviews.LinkPreview(url = url, title = "The title", description = "About it", publishedAt = at.epochSeconds - 60),
    )

    private suspend fun seedRoom() {
        val nostrEventId = "c".repeat(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = nostrEventId, pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
        )
        db.profileDao().upsert(Profile(publicKey = user, userName = "user", nostrEventId = nostrEventId))
        db.chatRoomDao().upsert(ChatRoom(id = room, userPublicKey = user, subject = null, description = null, mlsGroupState = null))
    }

    private suspend fun marmotRumor(id: String, kind: Int, tags: Array<Array<String>>, content: String = words) {
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(id = id, publicKey = sender, chatRoomId = room, kind = kind, tags = tags, content = content, createdAt = at)
        )
    }

    private suspend fun nip17Rumor(id: String, tags: Array<Array<String>>, content: String = words) {
        db.giftWrapPayloadDao().upsert(
            GiftWrapPayload(
                id = id, publicKey = sender, chatRoomId = room, kind = ChatMessageEvent.KIND,
                tags = tags, content = content, createdAt = at,
            )
        )
    }

    private fun line(
        marmotInnerEventId: String? = null,
        giftWrapPayloadId: String? = null,
        messageType: String = ChatMessage.TYPE_MESSAGE,
        content: String = words,
    ) = ChatMessage(
        senderPublicKey = sender,
        isUserMessage = false,
        giftWrapPayloadId = giftWrapPayloadId,
        marmotGroupEventId = null,
        marmotInnerEventId = marmotInnerEventId,
        chatRoomId = room,
        content = content,
        messageType = messageType,
        createdAt = at,
    )

    private suspend fun transcript() = db.chatMessageDao().getChatMessagesByChatRoomId(room)

    @Test
    fun `a group message, a NIP-17 message and a direct message in a group each get their preview`() = runBlocking<Unit> {
        seedRoom()
        val group = "1".repeat(64)
        val nip17 = "2".repeat(64)
        val direct = "3".repeat(64)
        marmotRumor(group, ChatEvent.KIND, arrayOf(previewTag))
        nip17Rumor(nip17, arrayOf(arrayOf("p", user), previewTag))
        marmotRumor(direct, ChatMessageEvent.KIND, arrayOf(arrayOf("p", user), previewTag))

        db.chatMessageDao().upsert(line(marmotInnerEventId = group))
        db.chatMessageDao().upsert(line(giftWrapPayloadId = nip17))
        db.chatMessageDao().upsert(line(marmotInnerEventId = direct, messageType = ChatMessage.TYPE_DIRECT_MESSAGE))

        val previews = transcript().associate {
            (it.chatMessage.marmotInnerEventId ?: it.chatMessage.giftWrapPayloadId) to it.linkPreview
        }
        for (id in listOf(group, nip17, direct)) {
            val preview = assertNotNull(previews[id], id)
            assertEquals(url, preview.url)
            assertEquals("The title", preview.title)
            assertEquals("About it", preview.description)
        }
        assertEquals(nip17, previews[nip17]!!.giftWrapPayloadId)
        assertEquals(group, previews[group]!!.marmotInnerEventId)
    }

    @Test
    fun `a preview a receiver should not show is dropped, and the message is still filed`() = runBlocking<Unit> {
        seedRoom()
        val wrongUrl = "4".repeat(64)
        val protocol = "5".repeat(64)
        val wrongKind = "6".repeat(64)
        marmotRumor(wrongUrl, ChatEvent.KIND, arrayOf(previewTag), content = "no link in these words")
        marmotRumor(protocol, ChatEvent.KIND, arrayOf(previewTag))
        marmotRumor(wrongKind, 7, arrayOf(previewTag))

        db.chatMessageDao().upsert(line(marmotInnerEventId = wrongUrl, content = "no link in these words"))
        db.chatMessageDao().upsert(line(marmotInnerEventId = protocol, messageType = "unsupported"))
        db.chatMessageDao().upsert(line(marmotInnerEventId = wrongKind))

        val lines = transcript()
        assertEquals(3, lines.size, "every message is filed")
        lines.forEach { assertNull(it.linkPreview, it.chatMessage.marmotInnerEventId) }
        for (id in listOf(wrongUrl, protocol, wrongKind)) assertNull(db.chatMessageDao().getLinkPreview(id))
    }

    @Test
    fun `filing twice keeps one preview, and a rumor's deletion takes its preview with it`() = runBlocking<Unit> {
        seedRoom()
        val id = "7".repeat(64)
        marmotRumor(id, ChatEvent.KIND, arrayOf(previewTag))
        val rowId = db.chatMessageDao().upsert(line(marmotInnerEventId = id))
        val filed = transcript().single().chatMessage
        assertEquals(rowId, filed.id)
        // Reconciliation and a reindex write the same line again.
        db.chatMessageDao().upsert(filed.copy(content = words))
        assertNotNull(db.chatMessageDao().getLinkPreview(id))
        assertEquals(1, transcript().size)

        db.marmotInnerEventDao().deleteById(id)
        assertNull(db.chatMessageDao().getLinkPreview(id))
    }

    @Test
    fun `the chat list names a link-only line by its preview, and search finds the title`() = runBlocking<Unit> {
        seedRoom()
        val id = "8".repeat(64)
        marmotRumor(id, ChatEvent.KIND, arrayOf(previewTag), content = url)
        db.chatMessageDao().upsert(line(marmotInnerEventId = id, content = url))

        val room = assertNotNull(db.chatRoomDao().findChatRoomById(room))
        assertEquals("The title", room.lastChatMessage?.linkPreviewTitle)
        assertEquals("The title", room.lastChatMessagePreviewText())

        val message = transcript().single()
        assertTrue(mobi.giza.compose.nostr.ChatReplies.matchesSearchQuery(message, "the TITLE", resolveName = { it }))
        kotlin.test.assertFalse(mobi.giza.compose.nostr.ChatReplies.matchesSearchQuery(message, "nowhere", resolveName = { it }))
    }
}
