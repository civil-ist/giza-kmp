package mobi.giza.compose.ui.view.model

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The channel holds no reply attached to a thread (docs/android-performance.md, Phase 2.2): its
 * chips come from the room's thread counts, an open thread's replies from the thread's own query,
 * and the room's approvals from the approval lines that sit in threads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreadByQueryJvmTest {

    private val user = "a".repeat(64)
    private val roomId = "b".repeat(64)
    private val rootId = "1".repeat(64)
    private val room = LocalChatRoom(
        chatRoom = ChatRoom(id = roomId, userPublicKey = user, subject = "Room", description = null, mlsGroupState = "state"),
    )

    private fun line(id: Long, content: String, innerId: String? = null, root: String? = null, type: String = ChatMessage.TYPE_MESSAGE) =
        LocalChatMessage(
            chatMessage = ChatMessage(
                id = id,
                chatRoomId = roomId,
                senderPublicKey = user,
                content = content,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotInnerEventId = innerId,
                marmotGroupEventId = null,
                threadRootEventId = root,
                messageType = type,
                createdAt = Instant.fromEpochSeconds(id),
            ),
            profile = null,
        )

    private val root = line(1, "root", innerId = rootId)
    private val replies = (2L..6L).map { line(it, "reply $it", root = rootId) }
    private val summary = ChatThreads.ThreadSummary(replyCount = 5, noticeCount = 0, lastReplyAt = Instant.fromEpochSeconds(6))

    private val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>> =
            flowOf(listOf(root))

        override fun observeThreadSummaries(chatRoomId: String): Flow<Map<String, ChatThreads.ThreadSummary>> =
            flowOf(mapOf(rootId to summary))

        override fun observeThread(chatRoomId: String, rootId: String): Flow<List<LocalChatMessage>> =
            flowOf(if (rootId == this@ThreadByQueryJvmTest.rootId) listOf(root) + replies else emptyList())
    }

    private lateinit var viewModel: ChatMessageListViewModel

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        viewModel = ChatMessageListViewModel(
            initialChatMessageListUIState = ChatMessageListUIState.Loading,
            localChatRoom = room,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            chatRepository = repository,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
        )
    }

    @AfterTest
    fun tearDown() {
        viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    /** Spins until [condition] holds; the timeout bounds a broken build, it is not a wait. */
    private suspend fun <T : Any> awaitValue(read: () -> T?): T = withTimeout<T>(10.seconds) {
        while (true) {
            read()?.let { return@withTimeout it }
            yield()
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    @Test
    fun `the channel's chip counts a thread whose replies it does not hold`(): Unit = runBlocking {
        viewModel.observeChatRoomFeed()
        val loaded = awaitValue { viewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded }
        assertEquals(listOf(root), loaded.chatMessageList)
        assertEquals(summary, loaded.threadSummaries[rootId])
    }

    @Test
    fun `an open thread reads its replies on its own, and closing it lets them go`(): Unit = runBlocking {
        viewModel.observeChatRoomFeed()
        val loaded = awaitValue { viewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded }

        viewModel.openThread(rootId)
        awaitValue { viewModel.threadLookup }
        val thread = assertNotNull(viewModel.resolveActiveThread(loaded.partitioned))
        assertEquals(root, thread.root)
        assertEquals(replies, thread.replies)
        assertEquals(summary, thread.summary())

        viewModel.closeThread()
        assertNull(viewModel.threadLookup)
        assertNull(viewModel.resolveActiveThread(loaded.partitioned))
    }

    @Test
    fun `a thread whose root is not here is answered as not here`(): Unit = runBlocking {
        viewModel.observeChatRoomFeed()
        val loaded = awaitValue { viewModel.chatMessageListUIState as? ChatMessageListUIState.Loaded }
        val missing = "9".repeat(64)

        viewModel.openThread(missing)
        val lookup = awaitValue { viewModel.threadLookup }
        assertEquals(missing, lookup.rootId)
        assertNull(lookup.thread)
        assertNull(viewModel.resolveActiveThread(loaded.partitioned))
    }
}
