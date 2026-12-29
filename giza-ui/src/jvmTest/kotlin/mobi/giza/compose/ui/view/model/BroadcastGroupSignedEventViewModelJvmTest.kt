package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.exceptions.NostrPublishException
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.GroupRelay
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.ui.view.model.BroadcastGroupSignedEventViewModel.RelayOutcome
import mobi.giza.compose.ui.view.state.BroadcastGroupSignedEventUIState
import mobi.giza.compose.extension.GizaExtensions
import mobi.giza.compose.extension.HostKind
import mobi.giza.compose.ui.composable.GroupSignedWorkFixtures
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The three decisions the broadcast screen makes that nothing else can check.
 *
 * **Where an event goes before anyone says otherwise.** The seeded list is what a
 * member who reads nothing and presses the button sends to: the group's General
 * list where it has agreed one, the app's publish set where it has not, less what
 * it blocked (docs/group-nostr-profile-and-posts.md, D1).
 *
 * **What each relay's answer becomes.** The pool answers once per relay in three
 * shapes -- an OK, a rejection wrapped in one exception type, and any other error
 * -- and the rows show them as three different things because a member can act
 * on "blocked: not on the allow list" and cannot act on a red icon.
 *
 * **What goes on the wire.** The seven fields the group hashed and nothing else,
 * so a relay checking the id and the signature finds the event the group signed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BroadcastGroupSignedEventViewModelJvmTest {
    private val chatRoomId = "d4c3b2a1".repeat(8)

    private val one = RelayUrlNormalizer.normalize("wss://relay.one.example")
    private val two = RelayUrlNormalizer.normalize("wss://relay.two.example")
    private val three = RelayUrlNormalizer.normalize("wss://relay.three.example")

    /** Answers each relay with whatever [answers] says, keyed by host, and remembers what it was handed. */
    private class FakeTransport(
        private val answers: Map<String, NostrPublishResult>
    ) : EventPublishTransport {
        var sent: NostrEvent? = null
        var askedRelays: Set<RelayDTO> = emptySet()

        override suspend fun publishEvent(
            nostrEvent: NostrEvent,
            relays: Set<RelayDTO>
        ): Flow<NostrPublishResult> {
            sent = nostrEvent
            askedRelays = relays
            return flowOf(*answers.values.toTypedArray())
        }
    }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(transport: EventPublishTransport = FakeTransport(emptyMap())) =
        BroadcastGroupSignedEventViewModel(
            chatRoomId = chatRoomId,
            signedEventId = "b".repeat(64),
            activeUserPublicKey = "a".repeat(64),
            relayHint = null,
            initialBroadcastGroupSignedEventUIState = BroadcastGroupSignedEventUIState.Loading,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            publishTransport = transport,
        )

    private fun signedEvent(kind: Int = TextNoteEvent.KIND, tags: Array<Array<String>> = emptyArray()) =
        GroupSignedEvent(
            id = "b".repeat(64),
            chatRoomId = chatRoomId,
            publicKey = chatRoomId,
            kind = kind,
            tags = tags,
            content = "The first chapter is out.",
            signature = "f".repeat(128),
            createdAt = Instant.fromEpochSeconds(1_700_000_000),
        )

    private fun ok(relay: NormalizedRelayUrl) = NostrPublishResult(
        result = NostrIncomingMessage.OkMessage(eventId = "b".repeat(64), success = true),
        relayUrl = relay.url,
    )

    private fun rejected(relay: NormalizedRelayUrl, reason: String) = NostrPublishResult(
        result = NostrIncomingMessage.OkMessage(eventId = "b".repeat(64), success = false, message = reason),
        error = NostrPublishException(message = reason),
        relayUrl = relay.url,
    )

    private fun failed(relay: NormalizedRelayUrl, reason: String) = NostrPublishResult(
        error = IllegalStateException(reason),
        relayUrl = relay.url,
    )

    // -- where an event goes before anyone says otherwise ------------------------

    /** Every set unsigned, which is a group that has said nothing about where it lives. */
    private fun nothingAgreed() = GroupRelayList.allAmong(emptyList(), chatRoomId)

    private fun agreed(vararg lists: Pair<GroupRelaySet, List<GroupRelay>>) = nothingAgreed().map { list ->
        lists.firstOrNull { it.first == list.set }?.let { (set, relays) ->
            GroupRelayList(set, signedEvent(kind = set.kind, tags = emptyArray()), relays)
        } ?: list
    }

    @Test
    fun `a group that has not said where it lives sends to the app's publish set`() {
        listOf(MetadataEvent.KIND, TextNoteEvent.KIND).forEach { kind ->
            assertEquals(
                Relays.eventPublishRelaySet.toList(),
                BroadcastGroupSignedEventViewModel.defaultRelaysFor(nothingAgreed(), kind),
                "kind $kind",
            )
        }
    }

    @Test
    fun `a group's own general list wins, and only the relays it writes to`() {
        val lists = agreed(
            GroupRelaySet.General to listOf(
                GroupRelay(one),
                GroupRelay(two, read = true, write = false),
                GroupRelay(three, read = false, write = true),
            )
        )

        assertEquals(
            listOf(one, three),
            BroadcastGroupSignedEventViewModel.defaultRelaysFor(lists, TextNoteEvent.KIND),
        )
    }

    @Test
    fun `a blocked relay is dropped whatever the other lists say`() {
        val lists = agreed(
            GroupRelaySet.General to listOf(GroupRelay(one), GroupRelay(two)),
            GroupRelaySet.Blocked to listOf(GroupRelay(two)),
        )

        assertEquals(listOf(one), BroadcastGroupSignedEventViewModel.defaultRelaysFor(lists, TextNoteEvent.KIND))
    }

    @Test
    fun `a relay list also goes to the indexers, since its readers do not yet know the relays it names`() {
        val lists = agreed(GroupRelaySet.General to listOf(GroupRelay(one)))

        GroupRelaySet.entries.forEach { set ->
            assertEquals(
                (listOf(one) + Relays.DefaultIndexerRelayList).distinct(),
                BroadcastGroupSignedEventViewModel.defaultRelaysFor(lists, set.kind),
                set.name,
            )
        }
    }

    @Test
    fun `the group's relay lists can be broadcast`() {
        assertTrue(GroupRelaySet.KINDS.all { it in BroadcastGroupSignedEventViewModel.BROADCASTABLE_KINDS })
    }

    // -- a host's own kinds ------------------------------------------------------

    private val hostKind = 31888

    /** A group that signed one event of the host's kind, which names [three] as where it belongs. */
    private fun repositoryWith(event: GroupSignedEvent, lists: List<GroupRelayList> = nothingAgreed()) =
        object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: String) =
                GroupSignedWorkFixtures.localChatRoom("state")

            override suspend fun groupSignedEvent(chatRoomId: String, id: String) = event.takeIf { it.id == id }

            override suspend fun groupSignedEvents(chatRoomId: String, kind: Int) =
                listOf(event).filter { it.kind == kind }

            override suspend fun groupRelayLists(chatRoomId: String) = lists
        }

    private fun hostViewModel(
        repository: ChatRepository,
        extensions: GizaExtensions,
        transport: EventPublishTransport = FakeTransport(emptyMap()),
    ) = BroadcastGroupSignedEventViewModel(
        chatRoomId = chatRoomId,
        signedEventId = "b".repeat(64),
        activeUserPublicKey = "a".repeat(64),
        relayHint = null,
        initialBroadcastGroupSignedEventUIState = BroadcastGroupSignedEventUIState.Loading,
        chatRepository = repository,
        publishTransport = transport,
        extensions = extensions,
    )

    /** Curare's schemas name the relays their entries live on; the host reads them off what the group signed. */
    private val curatedLists = GizaExtensions(
        kinds = listOf(
            HostKind(
                kind = hostKind,
                broadcast = { _, room -> room.signedEvents(hostKind).map { "wss://relay.three.example" } + "not a relay" },
            ),
        ),
    )

    @Test
    fun `a host's kind it says publicly is sent from here, to its relays as well as the group's`() = runTest {
        val event = signedEvent(kind = hostKind)

        val state = hostViewModel(repositoryWith(event), curatedLists).load()

        val loaded = state as BroadcastGroupSignedEventUIState.Loaded
        assertEquals(listOf(three), loaded.hostRelays, "the host's relay, and nothing for a URL that is not one")
        assertEquals(
            Relays.eventPublishRelaySet.toList() + three,
            BroadcastGroupSignedEventViewModel.defaultRelaysFor(loaded.relayLists, hostKind, loaded.hostRelays),
        )
    }

    @Test
    fun `a host's kind it does not mark as public is refused, as any other kind is`() = runTest {
        val event = signedEvent(kind = hostKind)
        val claimedOnly = GizaExtensions(kinds = listOf(HostKind(kind = hostKind)))

        assertTrue(hostViewModel(repositoryWith(event), claimedOnly).load() is BroadcastGroupSignedEventUIState.Error)
        assertTrue(hostViewModel(repositoryWith(event), GizaExtensions.NONE).load() is BroadcastGroupSignedEventUIState.Error)
    }

    @Test
    fun `a host's kind it says publicly goes on the wire, to the host's relay`() {
        val event = signedEvent(kind = hostKind)
        val transport = FakeTransport(mapOf("three" to ok(three)))
        val viewModel = hostViewModel(repositoryWith(event), curatedLists, transport)
        val loaded = runBlocking { viewModel.load() } as BroadcastGroupSignedEventUIState.Loaded
        viewModel.relays.clear()
        viewModel.seedRelays(loaded.relayLists, hostKind, loaded.hostRelays)

        val job = viewModel.broadcast(event, onNoRelays = {})
        runBlocking { withTimeout(5_000) { job!!.join() } }

        assertEquals(hostKind, transport.sent?.kind)
        assertTrue(RelayDTO(url = three.url, read = false, write = true) in transport.askedRelays)
        assertEquals(RelayOutcome.Accepted, viewModel.outcomes[three])
    }

    @Test
    fun `a host that cannot say where its kind goes is an error, not a crash`() = runTest {
        val event = signedEvent(kind = hostKind)
        val throwing = GizaExtensions(
            kinds = listOf(HostKind(kind = hostKind, broadcast = { _, _ -> error("the host's schema did not parse") })),
        )

        assertTrue(hostViewModel(repositoryWith(event), throwing).load() is BroadcastGroupSignedEventUIState.Error)
    }

    @Test
    fun `signed events the host cannot read are an error, not a crash`() = runTest {
        val event = signedEvent(kind = hostKind)
        val unreadable = object : ChatRepository by repositoryWith(event) {
            override suspend fun groupSignedEvents(chatRoomId: String, kind: Int): List<GroupSignedEvent> =
                error("disk I/O error")
        }

        assertTrue(hostViewModel(unreadable, curatedLists).load() is BroadcastGroupSignedEventUIState.Error)
    }

    @Test
    fun `whatever the load did not see coming is shown as an error`() {
        val broken = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun getChatRoomByIdentifier(id: String) = error("database closed")
        }
        val viewModel = hostViewModel(broken, GizaExtensions.NONE)

        runBlocking { withTimeout(5_000) { viewModel.initiateBroadcastGroupSignedEvent().join() } }

        assertTrue(viewModel.broadcastGroupSignedEventUIState is BroadcastGroupSignedEventUIState.Error)
    }

    @Test
    fun `an event of a kind not said publicly is never sent, whoever asks`() {
        val transport = FakeTransport(mapOf("one" to ok(one)))
        // As for a preview or a loaded state handed straight in: load() never ran.
        val viewModel = hostViewModel(repositoryWith(signedEvent(kind = hostKind)), GizaExtensions.NONE, transport)
        assertTrue(viewModel.addRelay(one.url))

        assertNull(viewModel.broadcast(signedEvent(kind = hostKind), onNoRelays = {}))
        assertNull(transport.sent)
        assertTrue(viewModel.outcomes.isEmpty())
        assertNull(viewModel.lastBroadcast)
        assertFalse(viewModel.isActionPending.value)

        val settled = runBlocking {
            BroadcastGroupSignedEventViewModel.sendToRelays(transport, signedEvent(kind = hostKind), listOf(one, two), GizaExtensions.NONE)
        }
        assertNull(transport.sent, "the transport is never asked")
        assertEquals(
            mapOf(
                one to RelayOutcome.Failed(BroadcastGroupSignedEventViewModel.NOT_PUBLIC),
                two to RelayOutcome.Failed(BroadcastGroupSignedEventViewModel.NOT_PUBLIC),
            ),
            settled,
        )
    }

    @Test
    fun `a host's relay the group blocked is dropped all the same`() {
        val lists = agreed(GroupRelaySet.General to listOf(GroupRelay(one)), GroupRelaySet.Blocked to listOf(GroupRelay(three)))

        assertEquals(listOf(one), BroadcastGroupSignedEventViewModel.defaultRelaysFor(lists, hostKind, listOf(three)))
    }

    @Test
    fun `seeding happens once, so an emptied list stays empty`() {
        val viewModel = viewModel()
        val event = signedEvent()

        viewModel.seedRelays(nothingAgreed(), event.kind)
        viewModel.seedRelays(nothingAgreed(), event.kind)
        assertEquals(Relays.eventPublishRelaySet.toList(), viewModel.relays.toList())

        viewModel.relays.toList().forEach(viewModel::removeRelay)
        viewModel.seedRelays(nothingAgreed(), event.kind)
        assertEquals(emptyList(), viewModel.relays.toList())
    }

    // -- what may be added ----------------------------------------------------------

    @Test
    fun `an add is refused by name, and a good one clears the refusal`() {
        val viewModel = viewModel()

        assertFalse(viewModel.addRelay("https://not-a-relay.example"))
        assertEquals(BroadcastGroupSignedEventViewModel.AddFailure.NotARelay, viewModel.addFailure)

        assertTrue(viewModel.addRelay(one.url))
        assertNull(viewModel.addFailure)

        assertFalse(viewModel.addRelay(one.url))
        assertEquals(BroadcastGroupSignedEventViewModel.AddFailure.AlreadyListed, viewModel.addFailure)

        assertEquals(listOf(one), viewModel.relays.toList())
    }

    // -- what each relay's answer becomes ---------------------------------------------

    @Test
    fun `each relay's answer lands on its own row, and the sum counts only the OKs`() {
        val transport = FakeTransport(
            mapOf(
                "one" to ok(one),
                "two" to rejected(two, "blocked: not on the allow list"),
                "three" to failed(three, "Connection refused"),
            )
        )
        val viewModel = viewModel(transport)
        listOf(one, two, three).forEach { assertTrue(viewModel.addRelay(it.url)) }

        var toldNoRelays = false
        val job = viewModel.broadcast(signedEvent(), onNoRelays = { toldNoRelays = true })
        runBlocking { withTimeout(5_000) { job!!.join() } }

        assertFalse(toldNoRelays)
        assertEquals(RelayOutcome.Accepted, viewModel.outcomes[one])
        assertEquals(RelayOutcome.Rejected("blocked: not on the allow list"), viewModel.outcomes[two])
        assertEquals(RelayOutcome.Failed("Connection refused"), viewModel.outcomes[three])
        assertEquals(
            BroadcastGroupSignedEventViewModel.BroadcastSummary(accepted = 1, asked = 3),
            viewModel.lastBroadcast,
        )
        assertFalse(viewModel.isActionPending.value)

        // Asked as write relays: the pool would otherwise read from them too.
        assertEquals(
            setOf(one, two, three).map { RelayDTO(url = it.url, read = false, write = true) }.toSet(),
            transport.askedRelays,
        )
    }

    @Test
    fun `an answer is matched by host, since the pool may spell the relay with a trailing slash`() {
        val transport = FakeTransport(
            mapOf("one" to ok(one).copy(relayUrl = one.url.trimEnd('/') + "/"))
        )
        val viewModel = viewModel(transport)
        assertTrue(viewModel.addRelay(one.url))

        val job = viewModel.broadcast(signedEvent(), onNoRelays = {})
        runBlocking { withTimeout(5_000) { job!!.join() } }

        assertEquals(RelayOutcome.Accepted, viewModel.outcomes[one])
    }

    @Test
    fun `a relay that never answers is marked so, which is not the same as refused`() {
        // The pool answers for one relay and then the flow ends, which is what a
        // send that ran out of time looks like from here.
        val transport = FakeTransport(mapOf("one" to ok(one)))
        val viewModel = viewModel(transport)
        assertTrue(viewModel.addRelay(one.url))
        assertTrue(viewModel.addRelay(two.url))

        val job = viewModel.broadcast(signedEvent(), onNoRelays = {})
        runBlocking { withTimeout(5_000) { job!!.join() } }

        assertEquals(RelayOutcome.Accepted, viewModel.outcomes[one])
        assertEquals(RelayOutcome.NoAnswer, viewModel.outcomes[two])
        assertEquals(
            BroadcastGroupSignedEventViewModel.BroadcastSummary(accepted = 1, asked = 2),
            viewModel.lastBroadcast,
        )
    }

    @Test
    fun `an empty list asks nobody and says so`() {
        val transport = FakeTransport(emptyMap())
        val viewModel = viewModel(transport)

        var toldNoRelays = false
        val job = viewModel.broadcast(signedEvent(), onNoRelays = { toldNoRelays = true })

        assertNull(job)
        assertTrue(toldNoRelays)
        assertNull(transport.sent)
        assertFalse(viewModel.isActionPending.value)
    }

    // -- what goes on the wire ------------------------------------------------------------

    @Test
    fun `what goes on the wire is the event the group signed, field for field`() {
        val event = signedEvent(
            kind = MetadataEvent.KIND,
            tags = arrayOf(arrayOf("alt", "The group's profile")),
        )

        val wire = BroadcastGroupSignedEventViewModel.wireEventOf(event).toNostrJsonObject()

        assertEquals(event.id, wire["id"]!!.jsonPrimitive.content)
        assertEquals(event.publicKey, wire["pubkey"]!!.jsonPrimitive.content)
        assertEquals(event.createdAt.epochSeconds.toString(), wire["created_at"]!!.jsonPrimitive.content)
        assertEquals(event.kind.toString(), wire["kind"]!!.jsonPrimitive.content)
        assertEquals(event.content, wire["content"]!!.jsonPrimitive.content)
        assertEquals(event.signature, wire["sig"]!!.jsonPrimitive.content)
        assertEquals("""[["alt","The group's profile"]]""", wire["tags"].toString())
    }
}
