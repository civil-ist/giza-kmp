package mobi.giza.compose.ui.view.model

import androidx.lifecycle.viewModelScope
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.bunker.Nip34RepositoryState
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.ConfederationProfileManager
import mobi.giza.compose.managers.ConfederationStatementFixture
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.ui.view.state.FrostSigningUIState

@OptIn(ExperimentalCoroutinesApi::class)
class FrostSigningNip34JvmTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `refresh passes current confederation parent and child group keys to relay lookup`() = runBlocking {
        val current = key(1)
        val parent = key(2)
        val child = key(3)
        val confederation = key(4)
        val sibling = key(5)
        val unrelatedConfederation = key(6)
        val outsider = key(7)
        val chat = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun parentsOf(chatRoomId: String): List<HexKey> = listOf(parent)

            override suspend fun subgroupsOf(chatRoomId: String): List<SubgroupManager.Subgroup> =
                listOf(subgroup(current, child))

            override suspend fun memberConfederations(chatRoomId: String): List<Pair<String, String>> =
                listOf(confederation to "Reviewers", unrelatedConfederation to "Unrelated")
        }
        val confederations = object : ConfederationRepository by ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY {
            override suspend fun membership(confederationId: HexKey): ConfederationProfileManager.Membership? = when (confederationId) {
                confederation -> ConfederationProfileManager.Membership(
                    confederation = confederation,
                    name = "Reviewers",
                    groups = listOf(sibling, current),
                    threshold = 2,
                    fromRecord = true,
                )
                unrelatedConfederation -> ConfederationProfileManager.Membership(
                    confederation = unrelatedConfederation,
                    name = "Unrelated",
                    groups = listOf(outsider),
                    threshold = 1,
                    fromRecord = true,
                )
                else -> null
            }
        }
        val captured = CompletableDeferred<Set<HexKey>>()
        val viewModel = viewModel(
            chatRoomId = current,
            chatRepository = chat,
            confederationRepository = confederations,
        ) { _, _, trusted ->
            captured.complete(trusted)
        }

        try {
            viewModel.refreshNip34Context()
            assertEquals(
                setOf(current, parent, child, confederation, sibling),
                withTimeout(5_000) { captured.await() },
            )
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `refresh keeps an empty trust set when no valid known group key exists`() = runBlocking {
        val captured = CompletableDeferred<Set<HexKey>>()
        val viewModel = viewModel(
            chatRoomId = "not-a-public-key",
            proposedAuthor = key(8),
        ) { _, _, trusted ->
            captured.complete(trusted)
        }

        try {
            viewModel.refreshNip34Context()
            assertEquals(emptySet(), withTimeout(5_000) { captured.await() })
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun viewModel(
        chatRoomId: String,
        proposedAuthor: HexKey = chatRoomId,
        chatRepository: ChatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
        confederationRepository: ConfederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
        onEnrich: (Nip34RepositoryState.Nip34SigningPreview, Event, Set<HexKey>) -> Unit,
    ): FrostSigningViewModel {
        val sessionId = "9".repeat(64)
        val event = Event(
            id = "e".repeat(64),
            pubKey = proposedAuthor,
            createdAt = 1_797_589_000L,
            kind = Nip34RepositoryState.KIND_REPO_STATE,
            tags = arrayOf(
                arrayOf("d", "repo"),
                arrayOf("HEAD", "ref: refs/heads/main"),
                arrayOf("refs/heads/main", "a".repeat(40)),
            ),
            content = "",
            sig = "",
        )
        val room = LocalChatRoom(
            chatRoom = ChatRoom(
                id = chatRoomId,
                userPublicKey = proposedAuthor,
                subject = "Repository",
                description = null,
                mlsGroupState = null,
            ),
        )
        return FrostSigningViewModel(
            chatRoomId = chatRoomId,
            sessionId = sessionId,
            activeUserPublicKey = proposedAuthor,
            initialFrostSigningUIState = FrostSigningUIState.Loaded(
                localChatRoom = room,
                items = listOf(FrostSigningItem(sessionId, proposedAuthor, 0, event.toJson(), event.id, "f".repeat(64))),
            ),
            chatRepository = chatRepository,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            confederationRepository = confederationRepository,
            nip34RelayEnricher = { preview, proposedEvent, trusted ->
                onEnrich(preview, proposedEvent, trusted)
                preview
            },
        )
    }

    private fun subgroup(parent: String, child: String): SubgroupManager.Subgroup {
        val certificate = Event(
            id = "c".repeat(64),
            pubKey = parent,
            createdAt = 1L,
            kind = 30_304,
            tags = emptyArray(),
            content = "",
            sig = "",
        )
        return SubgroupManager.Subgroup(
            chatRoomId = child,
            parentChatRoomId = parent,
            certificate = GroupSignedEvent.fromEvent(certificate, parent),
            name = null,
            adminPublicKeys = emptyList(),
            room = null,
            keyState = null,
        )
    }

    private fun key(value: Int): HexKey = ConfederationStatementFixture.npub(value)
}
