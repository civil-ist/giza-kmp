package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.ExperimentalFeatures
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.LiveSubscriptionManager.Companion.CONFEDERATION_SUB_ID
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.LiveSubscriptionTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.NostrRepository

/**
 * The confederation on the wire (docs/confederation.md, Phase 5): what the live subscription
 * asks for, where what arrives goes, and the publisher that keeps at an owed event until a
 * relay takes it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfederationRelayTest {
    private val keyPair = KeyPair()
    private val me = keyPair.pubKey.toHexString()

    @AfterTest
    fun reset() {
        ExperimentalFeatures.confederationOverride = null
    }

    // --- the subscription

    @Test
    fun `it asks every public relay for what names our rooms and what answers open proposals`() = runTest {
        ExperimentalFeatures.confederationOverride = true
        val transport = ConfederationLiveTransport()
        val repository = FakeConfederationRepository(openIds = listOf("p1"))
        val running = start(transport, listOf(room("room-a"), room("dm", mlsGroupState = null)), repository)
        settle()

        val opened = transport.opened.filter { it.reqCommand.subId == CONFEDERATION_SUB_ID }
        assertEquals(Relays.eventPublishRelaySet.map { it.url }.toSet(), opened.map { it.relayUrl }.toSet())
        val filters = opened.first().reqCommand.filters
        assertEquals(mapOf("p" to listOf("room-a")), filters[0].tags, "a NIP-17 room is never named")
        assertEquals(ConfederationKinds.ALL.toList(), filters[0].kinds)
        assertEquals(mapOf("e" to listOf("p1")), filters[1].tags)
        assertEquals(ConfederationKinds.ANSWERS.toList(), filters[1].kinds)

        running.cancelAndJoin()
    }

    @Test
    fun `a new proposal widens what it asks for`() = runTest {
        ExperimentalFeatures.confederationOverride = true
        val transport = ConfederationLiveTransport()
        val repository = FakeConfederationRepository(openIds = emptyList())
        val running = start(transport, listOf(room("room-a")), repository)
        settle()

        repository.openIds.value = listOf("p2")
        settle()

        val latest = transport.opened.last { it.reqCommand.subId == CONFEDERATION_SUB_ID }
        assertEquals(mapOf("e" to listOf("p2")), latest.reqCommand.filters[1].tags)

        running.cancelAndJoin()
    }

    @Test
    fun `what arrives is filed as the confederation's, never as a nostr event`() = runTest {
        ExperimentalFeatures.confederationOverride = true
        val transport = ConfederationLiveTransport()
        val repository = FakeConfederationRepository(openIds = emptyList())
        val nostr = ConfederationRecordingNostr()
        val running = start(transport, listOf(room("room-a")), repository, nostr)
        settle()

        val subscription = transport.opened.first { it.reqCommand.subId == CONFEDERATION_SUB_ID }
        subscription.messages.emit(
            NostrIncomingMessage.EventMessage(subscriptionId = CONFEDERATION_SUB_ID, nostrEvent = wire("ev-1"))
        )
        settle()

        assertEquals(listOf("ev-1"), repository.recorded.map { it.id })
        assertEquals(emptyList(), nostr.saved)

        running.cancelAndJoin()
    }

    @Test
    fun `with the feature off it asks for nothing`() = runTest {
        ExperimentalFeatures.confederationOverride = false
        val transport = ConfederationLiveTransport()
        val running = start(transport, listOf(room("room-a")), FakeConfederationRepository(openIds = listOf("p1")))
        settle()

        assertTrue(transport.opened.none { it.reqCommand.subId == CONFEDERATION_SUB_ID })

        running.cancelAndJoin()
    }

    // --- the publisher

    @Test
    fun `an owed event goes to the publish set and the proposal's hints, and is marked once a relay takes it`() = runTest {
        val repository = FakeConfederationRepository(openIds = emptyList(), hints = listOf("wss://hint.example"))
        repository.owed.value = listOf(owed("ev-1"))
        val transport = ConfederationFakePublisher(accept = true)

        val running = launch { ConfederationPublisher(repository, transport).run() }
        settle()

        val asked = transport.asked.single()
        assertTrue("wss://hint.example" in asked.second)
        assertTrue(Relays.eventPublishRelaySet.map { it.url }.all { it in asked.second })
        assertEquals(listOf("ev-1"), repository.published)

        running.cancelAndJoin()
    }

    @Test
    fun `an event no relay takes is tried again, later`() = runTest {
        val repository = FakeConfederationRepository(openIds = emptyList())
        repository.owed.value = listOf(owed("ev-1"))
        val transport = ConfederationFakePublisher(accept = false)

        val running = launch { ConfederationPublisher(repository, transport, firstRetry = 1.minutes).run() }
        settle()
        assertEquals(1, transport.asked.size)

        settle(30.seconds)
        assertEquals(1, transport.asked.size, "not before the back-off")

        transport.accept = true
        settle(1.minutes)
        assertEquals(2, transport.asked.size)
        assertEquals(listOf("ev-1"), repository.published)

        running.cancelAndJoin()
    }

    // --- harness

    private fun TestScope.settle(duration: Duration = 1.seconds) {
        advanceTimeBy(duration)
        runCurrent()
    }

    private fun TestScope.start(
        transport: ConfederationLiveTransport,
        rooms: List<LocalChatRoom>,
        repository: ConfederationRepository,
        nostr: ConfederationRecordingNostr = ConfederationRecordingNostr(),
    ) = launch {
        LiveSubscriptionManager(
            relaysSocketManager = transport,
            nostrRepository = nostr,
            chatRepository = ConfederationRooms(MutableStateFlow(rooms)),
            holdConnections = MutableStateFlow(true),
            confederationRepository = repository,
        ).observe(keyPair)
    }

    private fun room(id: String, mlsGroupState: String? = "state") = LocalChatRoom(
        chatRoom = ChatRoom(id = id, userPublicKey = me, subject = null, description = null, mlsGroupState = mlsGroupState)
    )

    private fun wire(id: String) = NostrEvent(
        id = id, pubKey = "a".repeat(64), createdAt = Instant.fromEpochSeconds(1_000),
        kind = ConfederationKinds.PROPOSAL, tags = emptyArray(), content = "", sig = "",
    )

    private fun owed(id: String) = ConfederationEvent(
        id = id, kind = ConfederationKinds.ACCEPTANCE, pubKey = "a".repeat(64), proposalId = "p1",
        eventCreatedAt = 1_000,
        eventJson = Event(id, "a".repeat(64), 1_000, ConfederationKinds.ACCEPTANCE, emptyArray(), "", "").toJson(),
        ownSessionId = "s1",
    )
}

private class ConfederationLiveSubscription(val reqCommand: ReqCmd, val relayUrl: String) {
    val messages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 32)
}

private class ConfederationLiveTransport : LiveSubscriptionTransport {
    val opened = mutableListOf<ConfederationLiveSubscription>()

    override suspend fun openLiveSubscription(reqCommand: ReqCmd, relayUrl: String): Flow<NostrIncomingMessage> =
        ConfederationLiveSubscription(reqCommand, relayUrl).also { opened += it }.messages.asSharedFlow()

    override suspend fun updateLiveSubscription(reqCommand: ReqCmd, relayUrl: String) = Unit
    override suspend fun closeLiveSubscription(subId: String, relayUrl: String) = Unit
    override suspend fun reconnectAll() = Unit
}

private class ConfederationFakePublisher(var accept: Boolean) : EventPublishTransport {
    /** (event id, relays asked) */
    val asked = mutableListOf<Pair<String, Set<String>>>()

    override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> {
        asked += nostrEvent.id to relays.map { it.url }.toSet()
        val ok = accept
        return flow {
            relays.forEach { relay ->
                emit(
                    NostrPublishResult(
                        result = NostrIncomingMessage.OkMessage(eventId = nostrEvent.id, success = ok, message = ""),
                        relayUrl = relay.url,
                    )
                )
            }
        }
    }
}

private class FakeConfederationRepository(
    openIds: List<HexKey>,
    private val hints: List<String> = emptyList(),
) : ConfederationRepository by ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY {
    val openIds = MutableStateFlow(openIds)
    val owed = MutableStateFlow<List<ConfederationEvent>>(emptyList())
    val recorded = mutableListOf<Event>()
    val published = mutableListOf<HexKey>()

    override suspend fun record(event: Event): Boolean {
        recorded += event
        return true
    }

    override fun observeUnpublished(): Flow<List<ConfederationEvent>> = owed
    override suspend fun markPublished(eventId: HexKey, at: Instant) {
        published += eventId
        owed.value = owed.value.filterNot { it.id == eventId }
    }

    override fun observeOpenProposalIds(): Flow<List<HexKey>> = openIds
    override suspend fun relayHintsFor(proposalId: HexKey): List<String> = hints
}

private class ConfederationRooms(private val rooms: StateFlow<List<LocalChatRoom>>) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
    override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = rooms
    override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> = rooms.value
}

private class ConfederationRecordingNostr : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
    val saved = mutableListOf<String>()

    override suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
    ) {
        saved += nostrEvent.id
    }

    override suspend fun queueNegentropySynchronizeRequest(
        negentropySynchronizeRequests: List<mobi.giza.compose.database.model.NegentropySynchronizeRequest>,
    ) = Unit
}
