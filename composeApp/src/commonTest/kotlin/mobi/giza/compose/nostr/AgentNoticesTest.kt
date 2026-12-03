package mobi.giza.compose.nostr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.notifications.NotificationClassifier

class AgentNoticesTest {
    private val rootId = "a".repeat(64)
    private val agentA = "1".repeat(64)
    private val agentB = "2".repeat(64)

    private fun localMsg(
        id: Long,
        sender: String = agentA,
        type: String = ChatMessage.TYPE_MESSAGE,
        content: String = "msg-$id",
        epochSeconds: Long = 1_700_000_000L + id,
        innerId: String? = null,
        threadRoot: String? = null,
    ): LocalChatMessage = LocalChatMessage(
        chatMessage = ChatMessage(
            id = id,
            senderPublicKey = sender,
            isUserMessage = false,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = innerId,
            chatRoomId = "room-1",
            threadRootEventId = threadRoot,
            content = content,
            messageType = type,
            createdAt = Instant.fromEpochSeconds(epochSeconds),
        ),
        profile = null,
    )

    @Test
    fun extractsKnownNoticeKindsAndIgnoresUnknownOrUntagged() {
        assertEquals(
            ChatMessage.TYPE_AGENT_LIFECYCLE,
            AgentNotices.extractNoticeMessageType(arrayOf(arrayOf("giza-notice", "lifecycle"))),
        )
        assertEquals(
            ChatMessage.TYPE_AGENT_PROGRESS,
            AgentNotices.extractNoticeMessageType(arrayOf(arrayOf("e", rootId, "", "root"), arrayOf("giza-notice", "PROGRESS"))),
        )
        assertEquals(
            ChatMessage.TYPE_AGENT_WARNING,
            AgentNotices.extractNoticeMessageType(arrayOf(arrayOf("giza-notice", "warning"))),
        )
        assertNull(AgentNotices.extractNoticeMessageType(arrayOf(arrayOf("giza-notice", "unknown"))))
        assertNull(AgentNotices.extractNoticeMessageType(emptyArray()))
    }

    @Test
    fun stripsRedundantLeadingStatusEmojisForCompactDisplay() {
        assertEquals("Gateway online — Hermes is back and ready.", AgentNotices.stripLeadingStatusEmoji("♻️ Gateway online — Hermes is back and ready."))
        assertEquals("Hermes is shutting down", AgentNotices.stripLeadingStatusEmoji("⚠️ Hermes is shutting down"))
        assertEquals("Working — 3 min", AgentNotices.stripLeadingStatusEmoji("⏳ Working — 3 min"))
        assertEquals("Plain notice", AgentNotices.stripLeadingStatusEmoji("Plain notice"))
    }

    @Test
    fun collapsesConsecutiveSameSenderNoticesInNewestFirstMainTranscript() {
        // Main transcript is newest-first: [5(chat), 4(A progress), 3(A progress), 2(A lifecycle), 1(B warning)]
        val newestFirst = listOf(
            localMsg(5, sender = agentA, type = ChatMessage.TYPE_MESSAGE),
            localMsg(4, sender = agentA, type = ChatMessage.TYPE_AGENT_PROGRESS),
            localMsg(3, sender = agentA, type = ChatMessage.TYPE_AGENT_PROGRESS),
            localMsg(2, sender = agentA, type = ChatMessage.TYPE_AGENT_LIFECYCLE),
            localMsg(1, sender = agentB, type = ChatMessage.TYPE_AGENT_WARNING),
        )
        val entries = AgentNotices.collapseConsecutiveAgentNotices(newestFirst, newestFirst = true)
        assertEquals(3, entries.size)
        assertEquals(5L, assertIs<AgentNotices.TranscriptDisplayEntry.Single>(entries[0]).message.chatMessage.id)
        val runA = assertIs<AgentNotices.TranscriptDisplayEntry.AgentNoticeRun>(entries[1])
        assertEquals(4L, runA.latest.chatMessage.id)
        assertEquals(listOf(3L, 2L), runA.earlier.map { it.chatMessage.id })
        assertEquals(1L, assertIs<AgentNotices.TranscriptDisplayEntry.Single>(entries[2]).message.chatMessage.id)
    }

    @Test
    fun collapsesConsecutiveSameSenderNoticesInChronologicalThreadPanel() {
        // Thread view is oldest-first: [1(A progress), 2(A progress), 3(A reply), 4(B warning)]
        val chronological = listOf(
            localMsg(1, sender = agentA, type = ChatMessage.TYPE_AGENT_PROGRESS),
            localMsg(2, sender = agentA, type = ChatMessage.TYPE_AGENT_PROGRESS),
            localMsg(3, sender = agentA, type = ChatMessage.TYPE_MESSAGE),
            localMsg(4, sender = agentB, type = ChatMessage.TYPE_AGENT_WARNING),
        )
        val entries = AgentNotices.collapseConsecutiveAgentNotices(chronological, newestFirst = false)
        assertEquals(3, entries.size)
        val runA = assertIs<AgentNotices.TranscriptDisplayEntry.AgentNoticeRun>(entries[0])
        assertEquals(2L, runA.latest.chatMessage.id)
        assertEquals(listOf(1L), runA.earlier.map { it.chatMessage.id })
        assertEquals(3L, assertIs<AgentNotices.TranscriptDisplayEntry.Single>(entries[1]).message.chatMessage.id)
        assertEquals(4L, assertIs<AgentNotices.TranscriptDisplayEntry.Single>(entries[2]).message.chatMessage.id)
    }

    @Test
    fun threadedAgentNoticesStayInsideThreadAndDoNotInflateReplyCountOrNotify() {
        val root = localMsg(1, type = ChatMessage.TYPE_MESSAGE, innerId = rootId)
        val tick1 = localMsg(2, type = ChatMessage.TYPE_AGENT_PROGRESS, innerId = "b".repeat(64), threadRoot = rootId)
        val tick2 = localMsg(3, type = ChatMessage.TYPE_AGENT_WARNING, innerId = "c".repeat(64), threadRoot = rootId)
        val reply = localMsg(4, type = ChatMessage.TYPE_MESSAGE, innerId = "d".repeat(64), threadRoot = rootId)

        val partitioned = ChatThreads.partitionTranscript(listOf(reply, tick2, tick1, root))
        assertEquals(listOf(1L), partitioned.mainMessages.map { it.chatMessage.id })
        val thread = partitioned.threadsByRootId[rootId]!!
        assertEquals(listOf(2L, 3L, 4L), thread.replies.map { it.chatMessage.id })
        assertEquals(1, thread.replyCount)
        assertEquals(2, thread.noticeCount)
        assertFalse(ChatThreads.canStartThread(isMlsGroup = true, message = tick1.chatMessage))
        assertTrue(ChatThreads.canStartThread(isMlsGroup = true, message = root.chatMessage))

        for (type in ChatMessage.AGENT_NOTICE_TYPES) {
            assertNull(NotificationClassifier.categoryOf(localMsg(10, type = type).chatMessage))
        }
    }
}
