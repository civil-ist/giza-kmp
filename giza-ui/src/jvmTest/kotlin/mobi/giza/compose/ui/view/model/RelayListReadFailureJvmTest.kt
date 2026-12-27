package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.database.model.NostrEvent
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures
import mobi.giza.compose.ui.view.state.BroadcastGroupSignedEventUIState
import mobi.giza.compose.ui.view.state.EditGroupRelaysUIState
import mobi.giza.compose.ui.view.state.GroupRelaysUIState

/**
 * A relay list that cannot be read is not a list the group never agreed (review of #189).
 *
 * Read as four unsigned lists, a failed read would lose the Blocked list, and broadcast
 * would then seed the publish set -- relays the group may have refused. So every screen
 * that reads the lists says it could not, and broadcast offers no send.
 */
class RelayListReadFailureJvmTest {
    private val chatRoomId = GroupSignedWorkFixtures.chatRoomId

    private val repository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom = GroupSignedWorkFixtures.localChatRoom()

        override suspend fun groupSignedEvent(chatRoomId: String, id: HexKey) = GroupSignedEvent(
            id = id,
            chatRoomId = chatRoomId,
            publicKey = chatRoomId,
            kind = TextNoteEvent.KIND,
            tags = emptyArray(),
            content = "The first chapter is out.",
            signature = "f".repeat(128),
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )

        override suspend fun groupRelayLists(chatRoomId: String): List<GroupRelayList> =
            throw IllegalStateException("the database is gone")
    }

    @Test
    fun `broadcast says it cannot read where the group lives, and offers no send`() = runTest {
        val viewModel = BroadcastGroupSignedEventViewModel(
            chatRoomId = chatRoomId,
            signedEventId = "b".repeat(64),
            activeUserPublicKey = "a".repeat(64),
            relayHint = null,
            initialBroadcastGroupSignedEventUIState = BroadcastGroupSignedEventUIState.Loading,
            chatRepository = repository,
            publishTransport = object : EventPublishTransport {
                override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> =
                    error("nothing is sent")
            },
        )

        assertIs<BroadcastGroupSignedEventUIState.Error>(viewModel.load())
    }

    @Test
    fun `the relays screen says it cannot read them`() = runTest {
        val viewModel = GroupRelaysViewModel(chatRoomId, GroupRelaysUIState.Loading, repository)

        assertIs<GroupRelaysUIState.Error>(viewModel.load())
    }

    @Test
    fun `the editor says it cannot read them, rather than offering defaults to propose over them`() = runTest {
        val viewModel = EditGroupRelaysViewModel(
            chatRoomId = chatRoomId,
            activeUserPublicKey = "a".repeat(64),
            relayHint = null,
            initialEditGroupRelaysUIState = EditGroupRelaysUIState.Loading,
            chatRepository = repository,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
        )

        assertIs<EditGroupRelaysUIState.Error>(viewModel.load())
    }
}
