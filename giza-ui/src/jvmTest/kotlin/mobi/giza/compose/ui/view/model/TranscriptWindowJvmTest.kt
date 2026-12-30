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
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatMessageListUIState
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A transcript reads a window of the newest lines and widens it as its reader scrolls back
 * (docs/android-performance.md, Phase 2.1): it starts at a page, says when there is more, grows by
 * a page, stops saying so at the oldest line, and reads everything for a search.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptWindowJvmTest {

    private val user = "a".repeat(64)
    private val roomId = "b".repeat(64)
    private val room = LocalChatRoom(
        chatRoom = ChatRoom(id = roomId, userPublicKey = user, subject = "Room", description = null, mlsGroupState = null),
    )

    /** Two and a half pages of lines, newest first, as the transcript query orders them. */
    private val history = (ChatMessageListViewModel.TRANSCRIPT_PAGE * 5L / 2 downTo 1L).map { id ->
        LocalChatMessage(
            chatMessage = ChatMessage(
                id = id,
                chatRoomId = roomId,
                senderPublicKey = user,
                content = "line $id",
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotInnerEventId = null,
                marmotGroupEventId = null,
                createdAt = Instant.fromEpochSeconds(id),
            ),
            profile = null,
        )
    }

    private val requestedLimits = CopyOnWriteArrayList<Int>()
    private val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun observeChatMessageListByChatRoomId(chatRoomId: String, limit: Int): Flow<List<LocalChatMessage>> {
            requestedLimits += limit
            return flowOf(history.take(limit))
        }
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

    /** The loaded state once it holds [size] lines; the timeout bounds a broken build, it is not a wait. */
    private suspend fun loadedWith(size: Int): ChatMessageListUIState.Loaded =
        withTimeout<ChatMessageListUIState.Loaded>(10.seconds) {
            while (true) {
                val state = viewModel.chatMessageListUIState
                if (state is ChatMessageListUIState.Loaded && state.chatMessageList.size == size) return@withTimeout state
                yield()
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    @Test
    fun `the window starts at a page, widens by a page, and stops at the oldest line`(): Unit = runBlocking {
        val page = ChatMessageListViewModel.TRANSCRIPT_PAGE
        viewModel.observeChatRoomFeed()

        val first = loadedWith(page)
        assertEquals(history.take(page), first.chatMessageList, "the newest page, newest first")
        assertTrue(first.canLoadOlder, "a full page means there may be older lines")

        viewModel.loadOlderMessages()
        val second = loadedWith(2 * page)
        assertTrue(second.canLoadOlder)

        viewModel.loadOlderMessages()
        val all = loadedWith(history.size)
        assertFalse(all.canLoadOlder, "fewer lines than asked for: this is the oldest")
        assertEquals(listOf(page, 2 * page, 3 * page), requestedLimits.toList())

        viewModel.loadOlderMessages()
        assertEquals(3, requestedLimits.size, "nothing more is asked for past the oldest line")
    }

    @Test
    fun `a search reads the whole history`(): Unit = runBlocking {
        viewModel.observeChatRoomFeed()
        loadedWith(ChatMessageListViewModel.TRANSCRIPT_PAGE)

        viewModel.openSearch()
        val all = loadedWith(history.size)
        assertFalse(all.canLoadOlder)
        assertEquals(Int.MAX_VALUE, requestedLimits.last())
    }
}
