package mobi.giza.compose.nostr

import androidx.compose.foundation.text.input.TextFieldState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import mobi.giza.compose.ui.view.state.ChatMessageListUIState

@OptIn(ExperimentalCoroutinesApi::class)
class ChatThreadsJvmTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val aliceKey = "a".repeat(64)
    private val bobKey = "b".repeat(64)
    private val roomId = "70".repeat(32)
    private val rootId = "1".repeat(64)
    private val reply1Id = "2".repeat(64)
    private val reply2Id = "3".repeat(64)
    private val otherMsgId = "4".repeat(64)
    private val missingRootId = "9".repeat(64)
    private val orphanReplyId = "8".repeat(64)

    private fun localMsg(
        id: Long,
        innerId: HexKey? = null,
        threadRootId: HexKey? = null,
        content: String = "msg-$id",
        epochSeconds: Long = 1_700_000_000L + id,
        messageType: String = "message",
        sender: HexKey = aliceKey,
        isUser: Boolean = sender == aliceKey,
    ) = LocalChatMessage(
        chatMessage = ChatMessage(
            id = id,
            senderPublicKey = sender,
            isUserMessage = isUser,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = innerId,
            chatRoomId = roomId,
            content = content,
            messageType = messageType,
            threadRootEventId = threadRootId,
            createdAt = Instant.fromEpochSeconds(epochSeconds),
        ),
        profile = null,
        chatMessageBroadcastNostrEventRequestRelation = null,
        chatMessageBroadcastNostrEventReceiptRelation = null,
        chatMessageNostrEventRelation = null,
    )

    @Test
    fun `assembleThreadTags and extractThreadRootEventId round-trip valid NIP-10 root tags`() {
        val upperRoot = "A".repeat(64)
        val tags = ChatThreads.assembleThreadTags(upperRoot)
        assertEquals(1, tags.size)
        assertEquals(listOf("e", "a".repeat(64), "", "root"), tags[0].toList())
        assertEquals("a".repeat(64), ChatThreads.extractThreadRootEventId(tags))

        // Malformed IDs and non-root markers are rejected cleanly.
        assertEquals(0, ChatThreads.assembleThreadTags("not-hex").size)
        assertEquals(0, ChatThreads.assembleThreadTags(null).size)
        assertNull(
            ChatThreads.extractThreadRootEventId(
                arrayOf(
                    arrayOf("e", rootId, "", "reply"),
                    arrayOf("e", rootId),
                    arrayOf("e", "short", "", "root"),
                    arrayOf("p", aliceKey),
                )
            )
        )
    }

    @Test
    fun `partitionTranscript groups attached replies chronologically and preserves orphan and self-referential rows`() {
        val root = localMsg(id = 1, innerId = rootId, content = "PR #13 review", epochSeconds = 100)
        val reply1 = localMsg(id = 2, innerId = reply1Id, threadRootId = rootId, content = "LGTM", epochSeconds = 110, sender = bobKey)
        val other = localMsg(id = 3, innerId = otherMsgId, content = "unrelated", epochSeconds = 120)
        val reply2 = localMsg(id = 4, innerId = reply2Id, threadRootId = rootId.uppercase(), content = "merged", epochSeconds = 130)
        val orphan = localMsg(id = 5, innerId = orphanReplyId, threadRootId = missingRootId, content = "late joiner reply", epochSeconds = 140, sender = bobKey)
        val selfRef = localMsg(id = 6, innerId = "6".repeat(64), threadRootId = "6".repeat(64), content = "self ref", epochSeconds = 150)

        // Input is newest-first (matches ChatMessageDao TRANSCRIPT ordering).
        val newestFirst = listOf(selfRef, orphan, reply2, other, reply1, root)
        val partitioned = ChatThreads.partitionTranscript(newestFirst)

        // Main channel hides reply1 and reply2, keeps root/other/orphan/selfRef in newest-first order.
        assertEquals(
            listOf(selfRef.chatMessage.id, orphan.chatMessage.id, other.chatMessage.id, root.chatMessage.id),
            partitioned.mainMessages.map { it.chatMessage.id },
        )

        val thread = partitioned.threadsByRootId[rootId]
        assertTrue(thread != null, "Expected thread bucket for $rootId")
        assertEquals(2, thread.replyCount)
        // Replies inside a thread are oldest-first for natural reading.
        assertEquals(listOf(reply1.chatMessage.id, reply2.chatMessage.id), thread.replies.map { it.chatMessage.id })
        assertEquals(Instant.fromEpochSeconds(130), thread.lastReplyAt)
    }

    @Test
    fun `canStartThread only permits top-level group chat messages with valid inner event IDs`() {
        val topLevel = localMsg(id = 1, innerId = rootId).chatMessage
        val reply = localMsg(id = 2, innerId = reply1Id, threadRootId = rootId).chatMessage
        val dm = localMsg(id = 3, innerId = otherMsgId, messageType = ChatMessage.TYPE_DIRECT_MESSAGE).chatMessage
        val missingInnerId = localMsg(id = 4, innerId = null).chatMessage

        assertTrue(ChatThreads.canStartThread(isMlsGroup = true, message = topLevel))
        assertFalse(ChatThreads.canStartThread(isMlsGroup = false, message = topLevel))
        assertFalse(ChatThreads.canStartThread(isMlsGroup = true, message = reply))
        assertFalse(ChatThreads.canStartThread(isMlsGroup = true, message = dm))
        assertFalse(ChatThreads.canStartThread(isMlsGroup = true, message = missingInnerId))
    }

    @Test
    fun `ChatMessageListViewModel opens empty and populated threads and sends replies with threadRootEventId`(): Unit = runBlocking {
        data class SentCall(val text: String, val dmRecipient: HexKey?, val threadRoot: HexKey?)
        val sentCalls = mutableListOf<SentCall>()
        val fakeChatRepo = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun sendChatMessage(
                text: String,
                localChatRoom: LocalChatRoom,
                messageType: Kind,
                directMessageRecipientPublicKey: HexKey?,
                threadRootEventId: HexKey?,
            ) {
                sentCalls += SentCall(text, directMessageRecipientPublicKey, threadRootEventId)
            }

            // The composer sends through the overload that carries a link preview
            // (docs/link-previews.md, Phase 5); a delegated default would skip the override above.
            override suspend fun sendChatMessage(
                text: String,
                localChatRoom: LocalChatRoom,
                messageType: Kind,
                directMessageRecipientPublicKey: HexKey?,
                threadRootEventId: HexKey?,
                replyToEventId: HexKey?,
                replyToMessageId: Long?,
                linkPreview: mobi.giza.compose.nostr.LinkPreviews.LinkPreview?,
            ) {
                sentCalls += SentCall(text, directMessageRecipientPublicKey, threadRootEventId)
            }
        }
        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = roomId,
                userPublicKey = aliceKey,
                subject = "Civilist PR Review",
                description = null,
                mlsGroupState = "state",
            ),
            localParticipants = emptyList(),
        )
        val root = localMsg(id = 1, innerId = rootId, content = "Root message", epochSeconds = 100)
        val vm = ChatMessageListViewModel(
            initialChatMessageListUIState = ChatMessageListUIState.Loaded(listOf(root)),
            localChatRoom = room,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            chatRepository = fakeChatRepo,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
        )

        // Brand-new thread with 0 replies still resolves cleanly.
        vm.openThread(rootId.uppercase())
        assertEquals(rootId, vm.activeThreadRootEventId)
        // A thread resolves once its own query has answered (docs/android-performance.md, 2.2);
        // until then it is loading, not empty.
        assertNull(vm.resolveActiveThread(ChatThreads.partitionTranscript(listOf(root))).takeIf { vm.threadLookup == null })
        withTimeout(5_000) { while (vm.threadLookup == null) delay(10) }
        val resolvedEmpty = vm.resolveActiveThread(ChatThreads.partitionTranscript(listOf(root)))
        assertEquals(root.chatMessage.id, resolvedEmpty?.root?.chatMessage?.id)
        assertEquals(0, resolvedEmpty?.replyCount)

        // Sending a thread reply passes threadRootEventId and clears the thread composer.
        val threadField = TextFieldState("Looks good!")
        vm.sendThreadReply(rootId.uppercase(), threadField)
        withTimeout(5_000) { while (sentCalls.isEmpty()) delay(10) }
        assertEquals("", threadField.text.toString())
        assertEquals(SentCall("Looks good!", null, rootId), sentCalls.single())

        // Sending a main channel message while thread is open does NOT attach threadRootEventId.
        val mainField = TextFieldState("Main channel note")
        vm.sendMessage(mainField)
        withTimeout(5_000) { while (sentCalls.size < 2) delay(10) }
        assertEquals(SentCall("Main channel note", null, null), sentCalls[1])

        // Closing the thread clears activeThreadRootEventId.
        vm.closeThread()
        assertNull(vm.activeThreadRootEventId)
        assertNull(vm.resolveActiveThread(ChatThreads.partitionTranscript(listOf(root))))
    }
}
