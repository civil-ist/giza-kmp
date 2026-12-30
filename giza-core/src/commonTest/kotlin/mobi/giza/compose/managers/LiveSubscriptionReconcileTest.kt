package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.mls.group.MlsGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.nostr.MemberProfileSync
import mobi.giza.compose.managers.LiveSubscriptionManager.Companion.GIFT_WRAP_SUB_ID
import mobi.giza.compose.managers.LiveSubscriptionManager.Companion.groupSubId
import mobi.giza.compose.network.relays.LiveSubscriptionTransport
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The requirement this whole change exists to meet: the group subscription has to follow group
 * membership, without anyone remembering to call a subscribe function when a group is joined.
 *
 * The failure this guards against is entirely silent. A group whose id never makes it into the
 * `#h` filter is not an error anywhere — it is a conversation that simply never delivers, on a
 * screen that looks exactly like an empty one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveSubscriptionReconcileTest {

    private val keyPair = KeyPair()
    private val me = keyPair.pubKey.toHexString()

    @Test
    fun `opens a group subscription for the groups we are in`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("group-a"), room("group-b")))
        val running = start(transport, rooms)

        settle()

        val opened = transport.opened.single { it.reqCommand.subId == groupSubId(0) }
        assertEquals(
            mapOf("h" to listOf("group-a", "group-b")),
            opened.reqCommand.filters.single().tags,
        )

        running.cancelAndJoin()
    }

    /**
     * The loop that closes: a Welcome arrives on the gift wrap subscription, a ChatRoom row is
     * written, the room list re-emits, and the filter widens — with no chat screen involved.
     *
     * It has to widen *in place*. Closing and re-opening would drop the live tail of every
     * group already in that chunk for as long as the round trip takes, so joining one group
     * would briefly stop delivery on all the others.
     */
    @Test
    fun `joining a group widens the filter without reopening the subscription`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("group-a")))
        val running = start(transport, rooms)
        settle()

        val opensBefore = transport.opened.count { it.reqCommand.subId == groupSubId(0) }

        rooms.value = listOf(room("group-a"), room("group-new"))
        settle()

        val updated = transport.updated.last { it.reqCommand.subId == groupSubId(0) }
        assertEquals(
            mapOf("h" to listOf("group-a", "group-new")),
            updated.reqCommand.filters.single().tags,
        )
        assertEquals(
            opensBefore,
            transport.opened.count { it.reqCommand.subId == groupSubId(0) },
            "widening must not re-open the subscription",
        )

        running.cancelAndJoin()
    }

    @Test
    fun `leaving a group drops it from the filter`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("group-a"), room("group-b")))
        val running = start(transport, rooms)
        settle()

        rooms.value = listOf(room("group-a"), room("group-b", leftGroupAt = Instant.fromEpochSeconds(1)))
        settle()

        val updated = transport.updated.last { it.reqCommand.subId == groupSubId(0) }
        assertEquals(mapOf("h" to listOf("group-a")), updated.reqCommand.filters.single().tags)

        running.cancelAndJoin()
    }

    @Test
    fun `leaving every group closes the subscription`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("group-a")))
        val running = start(transport, rooms)
        settle()

        rooms.value = emptyList()
        settle()

        assertTrue(transport.closed.any { it.subId == groupSubId(0) })

        running.cancelAndJoin()
    }

    /**
     * Membership churn inside the debounce window must collapse. Joining a group writes the
     * room, its participants and placeholder profiles in quick succession, each of which
     * re-emits the list — so without this a single join re-sends the filter several times.
     */
    @Test
    fun `rapid membership changes collapse into one update`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("group-a")))
        val running = start(transport, rooms)
        settle()

        val updatesBefore = transport.updated.size

        rooms.value = listOf(room("group-a"), room("group-b"))
        advanceTimeBy(100)
        rooms.value = listOf(room("group-a"), room("group-b"), room("group-c"))
        advanceTimeBy(100)
        rooms.value = listOf(room("group-a"), room("group-b"), room("group-c"), room("group-d"))
        settle()

        assertEquals(1, transport.updated.size - updatesBefore, "expected one update, not three")

        running.cancelAndJoin()
    }

    @Test
    fun `a NIP-17 room never becomes a group subscription`() = runTest {
        val transport = FakeTransport()
        val rooms = MutableStateFlow(listOf(room("dm-room", mlsGroupState = null)))
        val running = start(transport, rooms)
        settle()

        assertTrue(transport.opened.none { it.reqCommand.subId.startsWith("live-groups-") })

        running.cancelAndJoin()
    }

    // --- peer signals for files in chat (docs/p2p-media-webtorrent.md, D4) ---------------

    @Test
    fun `every DM relay gets an ephemeral-wrap subscription to us`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val running = start(transport, MutableStateFlow(emptyList()), nostr)
        settle()

        val signals = transport.opened.filter { it.reqCommand.subId == LiveSubscriptionManager.PEER_SIGNAL_SUB_ID }
        assertEquals(
            mobi.giza.compose.nostr.Relays.DefaultDMRelayList.map { it.url }.toSet(),
            signals.map { it.relayUrl }.toSet(),
        )
        val filter = signals.first().reqCommand.filters.single()
        assertEquals(listOf(mobi.giza.compose.nostr.media.PeerSignals.WRAP_KIND), filter.kinds)
        assertEquals(listOf(me), filter.tags?.get("p"))

        // What arrives goes to the peer-signal inbox, never to the NostrEvent table.
        signals.first().messages.emit(
            NostrIncomingMessage.EventMessage(subscriptionId = LiveSubscriptionManager.PEER_SIGNAL_SUB_ID, nostrEvent = event("signal-1"))
        )
        settle()
        assertTrue(nostr.saved.none { it.first == "signal-1" })

        running.cancelAndJoin()
    }

    // --- what arrives on a subscription -------------------------------------------------

    @Test
    fun `events are stored against the relay they arrived from`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val running = start(transport, MutableStateFlow(emptyList()), nostr)
        settle()

        val subscription = transport.opened.single { it.reqCommand.subId == GIFT_WRAP_SUB_ID }
        subscription.messages.emit(
            NostrIncomingMessage.EventMessage(subscriptionId = GIFT_WRAP_SUB_ID, nostrEvent = event("ev-1"))
        )
        settle()

        val saved = nostr.saved.single()
        assertEquals("ev-1", saved.first)
        assertEquals(subscription.relayUrl, saved.second)

        running.cancelAndJoin()
    }

    /** EOSE is a marker, not an end: what follows it is the whole point. */
    @Test
    fun `an event after EOSE is still stored`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val running = start(transport, MutableStateFlow(emptyList()), nostr)
        settle()

        val subscription = transport.opened.single { it.reqCommand.subId == GIFT_WRAP_SUB_ID }
        subscription.messages.emit(NostrIncomingMessage.EoseMessage(subscriptionId = GIFT_WRAP_SUB_ID))
        subscription.messages.emit(
            NostrIncomingMessage.EventMessage(subscriptionId = GIFT_WRAP_SUB_ID, nostrEvent = event("after-eose"))
        )
        settle()

        assertEquals(listOf("after-eose"), nostr.saved.map { it.first })

        running.cancelAndJoin()
    }

    @Test
    fun `a relay that closes the subscription gets it re-opened`() = runTest {
        val transport = FakeTransport()
        val running = start(transport, MutableStateFlow(emptyList()))
        settle()

        val first = transport.opened.single { it.reqCommand.subId == GIFT_WRAP_SUB_ID }
        first.messages.emit(
            NostrIncomingMessage.ClosedMessage(subscriptionId = GIFT_WRAP_SUB_ID, message = "shutting down")
        )

        settle(1.seconds)
        assertEquals(
            1,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "should still be inside the back-off, not hammering the relay",
        )

        settle(30.seconds)
        assertEquals(
            2,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "a CLOSED subscription should have been re-opened once the back-off elapsed",
        )

        running.cancelAndJoin()
    }

    /**
     * Back-pressure is the one refusal that must NOT be answered promptly — opening another
     * subscription is exactly what the relay just asked us to stop doing.
     */
    @Test
    fun `a rate-limited close waits far longer before re-opening`() = runTest {
        val transport = FakeTransport()
        val running = start(transport, MutableStateFlow(emptyList()))
        settle()

        transport.opened.single { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: too many concurrent REQs",
            )
        )
        settle(30.seconds)
        assertEquals(
            1,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "must not re-open within the window a plain failure would have",
        )

        // ...but it is a back-off, not a give-up.
        settle(5.minutes)
        assertEquals(
            2,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "the subscription should come back once the relay has had its breathing room",
        )

        running.cancelAndJoin()
    }

    @Test
    fun `auth-required CLOSED reopens after 500ms first and backs off on repeated auth failures`() = runTest {
        val transport = FakeTransport()
        val running = start(transport, MutableStateFlow(emptyList()))
        settle()

        // 1st auth-required CLOSED -> 500ms retry
        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "auth-required: authenticate to read kind 1059",
            )
        )
        settle(400.milliseconds)
        assertEquals(1, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(200.milliseconds)
        assertEquals(2, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        // 2nd consecutive auth-required CLOSED -> 2s retry
        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "auth-required: authenticate to read kind 1059",
            )
        )
        settle(1900.milliseconds)
        assertEquals(2, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(200.milliseconds)
        assertEquals(3, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        // 3rd consecutive auth-required CLOSED -> escalates to 10s exponential backoff
        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "auth-required: authenticate to read kind 1059",
            )
        )
        settle(9.seconds)
        assertEquals(3, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(2.seconds)
        assertEquals(4, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        // Reaching EOSE resets auth-required fast retry budget back to 500ms.
        val fourth = transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }
        fourth.messages.emit(NostrIncomingMessage.EoseMessage(subscriptionId = GIFT_WRAP_SUB_ID))
        fourth.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "auth-required: session expired",
            )
        )
        settle(600.milliseconds)
        assertEquals(5, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        running.cancelAndJoin()
    }

    @Test
    fun `a rate-limited close backs off 60s first and doubles to 2m on repeat`() = runTest {
        val transport = FakeTransport()
        val running = start(transport, MutableStateFlow(emptyList()))
        settle()

        transport.opened[0].messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: REQ budget exhausted",
            )
        )
        settle(59.seconds)
        assertEquals(
            1,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "must stay backed off before 60s",
        )

        settle(2.seconds)
        assertEquals(
            2,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "first rate-limited reopen should run after 60s",
        )

        // Second consecutive rate-limited close (never reached EOSE) doubles 60s -> 2m.
        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: REQ budget exhausted",
            )
        )
        settle(119.seconds)
        assertEquals(
            2,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "second consecutive rate-limited close must wait 2m",
        )

        settle(2.seconds)
        assertEquals(
            3,
            transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID },
            "subscription should reopen after 2m backoff",
        )

        // Third -> 4m, fourth -> 5m (capped), fifth -> still 5m.
        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: REQ budget exhausted",
            )
        )
        settle(239.seconds)
        assertEquals(3, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(2.seconds)
        assertEquals(4, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: REQ budget exhausted",
            )
        )
        settle(299.seconds)
        assertEquals(4, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(2.seconds)
        assertEquals(5, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        transport.opened.last { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.messages.emit(
            NostrIncomingMessage.ClosedMessage(
                subscriptionId = GIFT_WRAP_SUB_ID,
                message = "rate-limited: REQ budget exhausted",
            )
        )
        settle(299.seconds)
        assertEquals(5, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })
        settle(2.seconds)
        assertEquals(6, transport.opened.count { it.reqCommand.subId == GIFT_WRAP_SUB_ID })

        running.cancelAndJoin()
    }

    @Test
    fun `unions announced DM relays for live subs and catch-up sync and dynamic relay updates`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val relayOne = RelayUrlNormalizer.normalize("wss://dm-one.example")
        val relayTwo = RelayUrlNormalizer.normalize("wss://dm-two.example")
        val relayThree = RelayUrlNormalizer.normalize("wss://dm-three.example")
        val dmRelays = MutableStateFlow(listOf(relayOne, relayTwo))
        val running = start(
            transport = transport,
            rooms = MutableStateFlow(listOf(room("group-a"))),
            nostr = nostr,
            dmRelays = dmRelays,
        )
        settle()

        assertEquals(
            setOf(relayOne.url, relayTwo.url),
            transport.opened.filter { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.map { it.relayUrl }.toSet(),
        )
        assertEquals(
            setOf(relayOne.url, relayTwo.url),
            transport.opened.filter { it.reqCommand.subId == groupSubId(0) }.map { it.relayUrl }.toSet(),
        )
        assertEquals(
            setOf(relayOne.url, relayTwo.url),
            nostr.queued.filter { it.purpose == "chat" }.map { it.relayURL }.toSet(),
        )
        assertEquals(
            setOf(relayOne.url, relayTwo.url),
            nostr.queued.filter { it.purpose == "mlsMessages" }.map { it.relayURL }.toSet(),
        )

        val relayOneOpensBefore = transport.opened.count { it.relayUrl == relayOne.url }
        val relayOneChatQueuedBefore = nostr.queued.count { it.purpose == "chat" && it.relayURL == relayOne.url }

        // Adding a new kind:10050 relay opens it without reopening existing relayOne subscriptions,
        // queues a chat catch-up reconciliation for the newly added relay without duplicating relayOne,
        // and removing relayTwo closes relayTwo's gift-wrap and group subscriptions.
        dmRelays.value = listOf(relayOne, relayThree)
        settle()

        assertEquals(
            relayOneOpensBefore,
            transport.opened.count { it.relayUrl == relayOne.url },
            "existing DM relay subscriptions must remain open without re-opening",
        )
        assertEquals(
            relayOneChatQueuedBefore,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayOne.url },
            "already caught-up DM relay must not be duplicated",
        )
        assertEquals(
            1,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayThree.url },
            "newly added DM relay must queue a chat catch-up reconciliation",
        )
        // Every DM relay carries the peer-signal subscription too (docs/p2p-media-webtorrent.md, D4),
        // and it follows the 10050 the same way.
        val perDmRelay = setOf(GIFT_WRAP_SUB_ID, groupSubId(0), LiveSubscriptionManager.PEER_SIGNAL_SUB_ID)
        assertEquals(
            perDmRelay,
            transport.opened.filter { it.relayUrl == relayThree.url }.map { it.reqCommand.subId }.toSet(),
        )
        assertEquals(
            perDmRelay,
            transport.closed.filter { it.relayUrl == relayTwo.url }.map { it.subId }.toSet(),
        )

        running.cancelAndJoin()
    }

    @Test
    fun `group subscriptions and catch-up sync include room-announced relays and respect extra cap`() = runTest {
        val dmRelay = RelayUrlNormalizer.normalize("wss://dm-base.example")
        val extraRelays = (1..(LiveSubscriptionManager.MAX_EXTRA_ROOM_RELAYS + 4))
            .map { "wss://room-$it.example/" }
        val creator = KeyPair()
        val roomStateHex = MlsGroup.create(
            identity = creator.pubKey.toHexKey().hexToByteArray(),
            initialExtensions = listOf(
                MarmotGroupData(
                    nostrGroupId = "c".repeat(64),
                    name = "room-relays-test",
                    description = "",
                    adminPubkeys = listOf(creator.pubKey.toHexKey()),
                    relays = extraRelays,
                ).toExtension()
            ),
            policy = MarmotGroupPolicy,
        ).saveState().encodeTls().toHexString()

        // groupRelaysFrom caps extra room relays at MAX_EXTRA_ROOM_RELAYS while keeping base DM relays first.
        val resolved = LiveSubscriptionManager.groupRelaysFrom(
            rooms = listOf(room("group-room-relays", mlsGroupState = roomStateHex)),
            dmRelays = listOf(dmRelay),
        )
        // Each MarmotGroupData room can contribute up to DmRelayRouting.MAX_ANNOUNCED_DM_RELAYS (= 5);
        // create 3 rooms with distinct relays to verify MAX_EXTRA_ROOM_RELAYS (= 10) across rooms.
        val threeRooms = (0 until 3).map { batch ->
            val batchRelays = (1..5).map { idx -> "wss://batch-$batch-$idx.example/" }
            val stateHex = MlsGroup.create(
                identity = creator.pubKey.toHexKey().hexToByteArray(),
                initialExtensions = listOf(
                    MarmotGroupData(
                        nostrGroupId = "${batch}".repeat(64),
                        name = "room-$batch",
                        description = "",
                        adminPubkeys = listOf(creator.pubKey.toHexKey()),
                        relays = batchRelays,
                    ).toExtension()
                ),
                policy = MarmotGroupPolicy,
            ).saveState().encodeTls().toHexString()
            room("group-batch-$batch", mlsGroupState = stateHex)
        }
        val capped = LiveSubscriptionManager.groupRelaysFrom(threeRooms, listOf(dmRelay))
        val cappedReversed = LiveSubscriptionManager.groupRelaysFrom(threeRooms.reversed(), listOf(dmRelay))
        assertEquals(1 + LiveSubscriptionManager.MAX_EXTRA_ROOM_RELAYS, capped.size)
        assertEquals(dmRelay.url, capped.first())
        assertEquals(capped, cappedReversed, "Extra room relays must not depend on active room list order")
        assertEquals(capped.drop(1).sorted(), capped.drop(1), "Extra room relays must be deterministically sorted")
        assertTrue(resolved.containsAll(listOf(dmRelay.url, "wss://room-1.example/")))

        // End-to-end: live group sub + mlsMessages catch-up include room-announced relay, while gift wraps stay on dmRelay.
        val singleRoom = threeRooms.first()
        val singleStateHex = MlsGroup.create(
            identity = creator.pubKey.toHexKey().hexToByteArray(),
            initialExtensions = listOf(
                MarmotGroupData(
                    nostrGroupId = "d".repeat(64),
                    name = "single-extra-room",
                    description = "",
                    adminPubkeys = listOf(creator.pubKey.toHexKey()),
                    relays = listOf("wss://room-only.example/"),
                ).toExtension()
            ),
            policy = MarmotGroupPolicy,
        ).saveState().encodeTls().toHexString()
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val running = start(
            transport = transport,
            rooms = MutableStateFlow(listOf(room(singleRoom.chatRoom.id, mlsGroupState = singleStateHex))),
            nostr = nostr,
            dmRelays = MutableStateFlow(listOf(dmRelay)),
        )
        settle()

        assertEquals(
            setOf(dmRelay.url),
            transport.opened.filter { it.reqCommand.subId == GIFT_WRAP_SUB_ID }.map { it.relayUrl }.toSet(),
        )
        assertEquals(
            setOf(dmRelay.url, "wss://room-only.example/"),
            transport.opened.filter { it.reqCommand.subId == groupSubId(0) }.map { it.relayUrl }.toSet(),
        )
        assertEquals(
            setOf(dmRelay.url, "wss://room-only.example/"),
            nostr.queued.filter { it.purpose == "mlsMessages" }.map { it.relayURL }.toSet(),
        )

        running.cancelAndJoin()
    }

    // --- lifecycle -----------------------------------------------------------------------

    @Test
    fun `backgrounding closes the subscriptions and foregrounding rebuilds them`() = runTest {
        val transport = FakeTransport()
        val foreground = MutableStateFlow(true)
        val running = start(transport, MutableStateFlow(emptyList()), holdConnections = foreground)
        settle()

        val openedWhileForeground = transport.opened.size
        assertTrue(openedWhileForeground > 0)

        foreground.value = false
        settle()
        assertTrue(transport.closed.any { it.subId == GIFT_WRAP_SUB_ID }, "should have said goodbye")

        foreground.value = true
        settle()
        assertTrue(transport.opened.size > openedWhileForeground, "should have re-subscribed")

        running.cancelAndJoin()
    }

    /**
     * A live subscription covers the window we are connected for; it cannot answer for the gap
     * we were away. That is negentropy's job, and returning to the foreground is precisely
     * when it needs asking.
     */
    @Test
    fun `foregrounding reconnects and queues a catch-up reconciliation`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val running = start(transport, MutableStateFlow(listOf(room("group-a"))), nostr)
        settle()

        assertEquals(1, transport.reconnects, "the socket must not be trusted after a gap")

        val purposes = nostr.queued.map { it.purpose }.toSet()
        assertTrue("chat" in purposes, "gift wraps should be reconciled")
        assertTrue("mlsMessages" in purposes, "group events should be reconciled")

        // What lets a member away for longer than the live window catch up: the live subscription
        // hands back only its newest events, so the reconciliation is what reaches a backlog older
        // than that, and a limit or a `since` on it would put that backlog out of reach again
        // (Curare's F5, docs/frost-round-robin-porting.md there).
        nostr.queued.filter { it.purpose == "mlsMessages" }.forEach { request ->
            assertEquals(null, request.synchronizationFilter.limit, "a group reconciliation is not a window")
            assertEquals(null, request.synchronizationFilter.since, "a group reconciliation reaches the whole history")
            assertEquals(listOf("group-a"), request.synchronizationFilter.tags?.get("h"))
        }

        running.cancelAndJoin()
    }

    @Test
    fun `newly materialized room with unresolved members queues MemberProfileSync promptly without re-spamming`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val customDmRelay = RelayUrlNormalizer.normalize("wss://user-dm.example/")
        val rooms = MutableStateFlow<List<LocalChatRoom>>(emptyList())
        val running = start(
            transport = transport,
            rooms = rooms,
            nostr = nostr,
            dmRelays = MutableStateFlow(listOf(customDmRelay)),
        )
        settle()

        assertTrue(nostr.queued.none { it.purpose == MemberProfileSync.PURPOSE })
        assertTrue(nostr.queuedEvents.none { it.purpose == MemberProfileSync.PURPOSE })

        val alice = "1".repeat(64)
        val placeholderRoom = room("linked-room").copy(
            localParticipants = listOf(
                LocalParticipant(
                    participant = Participant(participantPublicKey = alice, chatRoomId = "linked-room", relayHint = null),
                    profile = Profile(publicKey = alice, displayName = "LOADING...", nostrEventId = "ev", createdAt = GENESIS_AT),
                )
            )
        )
        rooms.value = listOf(placeholderRoom)
        settle()

        val profileNegentropy = nostr.queued.filter { it.purpose == MemberProfileSync.PURPOSE }
        assertTrue(profileNegentropy.any { it.relayURL == customDmRelay.url })
        assertTrue(profileNegentropy.all { it.synchronizationFilter.authors?.toList() == listOf(alice) })
        assertTrue(nostr.queuedEvents.any { it.purpose == MemberProfileSync.PURPOSE })

        val negCountAfterFirst = profileNegentropy.size
        val reqCountAfterFirst = nostr.queuedEvents.count { it.purpose == MemberProfileSync.PURPOSE }

        // Emitting another room containing the same unresolved member must not re-queue alice.
        rooms.value = listOf(
            placeholderRoom,
            room("second-room").copy(localParticipants = placeholderRoom.localParticipants),
        )
        settle()

        assertEquals(negCountAfterFirst, nostr.queued.count { it.purpose == MemberProfileSync.PURPOSE })
        assertEquals(reqCountAfterFirst, nostr.queuedEvents.count { it.purpose == MemberProfileSync.PURPOSE })

        running.cancelAndJoin()
    }

    @Test
    fun `removing and re-adding a DM relay in the same foreground session re-queues chat catch-up`() = runTest {
        val transport = FakeTransport()
        val nostr = RecordingNostrRepository()
        val relayOne = RelayUrlNormalizer.normalize("wss://dm-stay.example")
        val relayTwo = RelayUrlNormalizer.normalize("wss://dm-cycle.example")
        val dmRelays = MutableStateFlow(listOf(relayOne, relayTwo))
        val running = start(
            transport = transport,
            rooms = MutableStateFlow(listOf(room("group-a"))),
            nostr = nostr,
            dmRelays = dmRelays,
        )
        settle()

        assertEquals(1, nostr.queued.count { it.purpose == "chat" && it.relayURL == relayTwo.url })

        dmRelays.value = listOf(relayOne)
        settle()
        assertTrue(
            transport.closed.any { it.subId == GIFT_WRAP_SUB_ID && it.relayUrl == relayTwo.url },
            "removed relay must close its gift-wrap subscription",
        )

        dmRelays.value = listOf(relayOne, relayTwo)
        settle()
        assertEquals(
            2,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayTwo.url },
            "re-added relay must queue a fresh chat catch-up reconciliation",
        )
        assertEquals(
            1,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayOne.url },
            "relay that stayed connected must not be re-queued",
        )

        running.cancelAndJoin()
    }

    @Test
    fun `transient queue failures do not kill live subscriptions and retry until markers commit`() = runTest {
        val transport = FakeTransport()
        val alice = "2".repeat(64)
        val dmRelay = RelayUrlNormalizer.normalize("wss://dm-retry.example")
        var failChatNeg = true
        var failProfileNeg = true
        var failProfileReq = true
        val nostr = object : RecordingNostrRepository() {
            override suspend fun queueNegentropySynchronizeRequest(
                negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
            ) {
                if (failChatNeg && negentropySynchronizeRequests.any { it.purpose == "chat" }) {
                    failChatNeg = false
                    throw IllegalStateException("simulated chat catch-up queue failure")
                }
                if (failProfileNeg && negentropySynchronizeRequests.any { it.purpose == MemberProfileSync.PURPOSE }) {
                    failProfileNeg = false
                    throw IllegalStateException("simulated profile negentropy queue failure")
                }
                super.queueNegentropySynchronizeRequest(negentropySynchronizeRequests)
            }

            override suspend fun queueSynchronizeNostrEvent(
                synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>,
            ) {
                if (failProfileReq && synchronizeNostrEventRequests.any { it.purpose == MemberProfileSync.PURPOSE }) {
                    failProfileReq = false
                    throw IllegalStateException("simulated profile REQ queue failure")
                }
                super.queueSynchronizeNostrEvent(synchronizeNostrEventRequests)
            }
        }
        val rooms = MutableStateFlow(
            listOf(
                room("linked-retry-room").copy(
                    localParticipants = listOf(
                        LocalParticipant(
                            participant = Participant(participantPublicKey = alice, chatRoomId = "linked-retry-room", relayHint = null),
                            profile = Profile(publicKey = alice, displayName = "LOADING...", nostrEventId = "ev", createdAt = GENESIS_AT),
                        )
                    )
                )
            )
        )
        val running = start(
            transport = transport,
            rooms = rooms,
            nostr = nostr,
            dmRelays = MutableStateFlow(listOf(dmRelay)),
        )
        settle()

        // Live subscriptions must remain active despite queue failures on attempt 0.
        assertTrue(transport.opened.any { it.reqCommand.subId == GIFT_WRAP_SUB_ID && it.relayUrl == dmRelay.url })
        assertTrue(transport.opened.any { it.reqCommand.subId == groupSubId(0) && it.relayUrl == dmRelay.url })
        assertEquals(0, nostr.queued.count { it.purpose == "chat" && it.relayURL == dmRelay.url })
        assertEquals(0, nostr.queued.count { it.purpose == MemberProfileSync.PURPOSE })
        assertEquals(0, nostr.queuedEvents.count { it.purpose == MemberProfileSync.PURPOSE })

        // First retry delay (2s) must succeed and commit both chat catch-up and profile sync requests.
        settle(3.seconds)
        assertEquals(1, nostr.queued.count { it.purpose == "chat" && it.relayURL == dmRelay.url })
        assertTrue(nostr.queued.any { it.purpose == MemberProfileSync.PURPOSE && it.synchronizationFilter.authors?.toList() == listOf(alice) })
        assertTrue(nostr.queuedEvents.any { it.purpose == MemberProfileSync.PURPOSE })

        running.cancelAndJoin()
    }

    @Test
    fun `re-adding a removed DM relay after retry empty decision and before cleanup queues exactly one catch-up`() = runTest {
        val transport = FakeTransport()
        val relayOne = RelayUrlNormalizer.normalize("wss://dm-stay-latch.example")
        val relayTwo = RelayUrlNormalizer.normalize("wss://dm-cycle-latch.example")
        var failRelayTwoOnce = true
        val nostr = object : RecordingNostrRepository() {
            override suspend fun queueNegentropySynchronizeRequest(
                negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
            ) {
                if (
                    failRelayTwoOnce &&
                    negentropySynchronizeRequests.any { it.purpose == "chat" && it.relayURL == relayTwo.url }
                ) {
                    failRelayTwoOnce = false
                    throw IllegalStateException("simulated initial chat catch-up failure for relayTwo")
                }
                super.queueNegentropySynchronizeRequest(negentropySynchronizeRequests)
            }
        }
        val emptyDecisionReached = CompletableDeferred<Unit>()
        val allowCleanup = CompletableDeferred<Unit>()
        val dmRelays = MutableStateFlow(listOf(relayOne))
        val running = start(
            transport = transport,
            rooms = MutableStateFlow(listOf(room("group-latch"))),
            nostr = nostr,
            dmRelays = dmRelays,
            configure = { manager ->
                manager.onGiftWrapCatchUpRetryEmptyForTest = {
                    emptyDecisionReached.complete(Unit)
                    allowCleanup.await()
                }
            },
        )
        settle()

        // Add relayTwo in isolation so the failing worker owns only relayTwo (relayOne is already caught up).
        dmRelays.value = listOf(relayOne, relayTwo)
        settle()

        // Remove relayTwo and advance to the first retry delay so the retry worker hits the empty decision
        // and pauses right before its `finally` block.
        dmRelays.value = listOf(relayOne)
        settle(2.seconds)

        assertTrue(emptyDecisionReached.isCompleted, "retry worker must reach empty decision before re-add")
        assertEquals(0, nostr.queued.count { it.purpose == "chat" && it.relayURL == relayTwo.url })

        // Re-add relayTwo while the old retry worker is still paused before `finally`.
        dmRelays.value = listOf(relayOne, relayTwo)
        settle()

        assertEquals(
            1,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayTwo.url },
            "re-adding relayTwo before old worker cleanup must immediately queue one fresh catch-up",
        )

        // Release the old retry worker so its `finally` executes; no duplicate or dropped request.
        allowCleanup.complete(Unit)
        settle(5.seconds)

        assertEquals(
            1,
            nostr.queued.count { it.purpose == "chat" && it.relayURL == relayTwo.url },
            "old worker cleanup must neither drop nor duplicate the fresh catch-up request",
        )
        assertTrue(
            transport.opened.any { it.reqCommand.subId == GIFT_WRAP_SUB_ID && it.relayUrl == relayTwo.url },
            "relayTwo gift-wrap live subscription must be open after re-add",
        )

        running.cancelAndJoin()
    }

    // --- harness -------------------------------------------------------------------------

    /**
     * Advances virtual time by exactly [duration] and runs what that makes due.
     *
     * Deliberately not `advanceUntilIdle()`: that runs until nothing is scheduled at all,
     * which means it fast-forwards through *any* pending delay — including the five-minute
     * back-off this suite needs to assert has NOT elapsed. A test that cannot tell "waited"
     * from "did not wait" cannot test a back-off at all.
     */
    private fun kotlinx.coroutines.test.TestScope.settle(duration: Duration = 1.seconds) {
        advanceTimeBy(duration)
        runCurrent()
    }

    private fun kotlinx.coroutines.test.TestScope.start(
        transport: FakeTransport,
        rooms: MutableStateFlow<List<LocalChatRoom>>,
        nostr: RecordingNostrRepository = RecordingNostrRepository(),
        holdConnections: MutableStateFlow<Boolean> = MutableStateFlow(true),
        dmRelays: StateFlow<List<NormalizedRelayUrl>> = MutableStateFlow(mobi.giza.compose.nostr.Relays.DefaultDMRelayList),
        configure: (LiveSubscriptionManager) -> Unit = {},
    ) = launch {
        LiveSubscriptionManager(
            relaysSocketManager = transport,
            nostrRepository = nostr,
            chatRepository = FakeChatRepository(rooms, dmRelays),
            holdConnections = holdConnections,
        ).also(configure).observe(keyPair)
    }

    private fun room(
        id: String,
        mlsGroupState: String? = "state",
        leftGroupAt: Instant? = null,
    ) = LocalChatRoom(
        chatRoom = ChatRoom(
            id = id,
            userPublicKey = me,
            subject = null,
            description = null,
            mlsGroupState = mlsGroupState,
            leftGroupAt = leftGroupAt,
        )
    )

    private fun event(id: String) = NostrEvent(
        id = id,
        pubKey = me,
        createdAt = Instant.fromEpochSeconds(1_000),
        kind = 1059,
        tags = emptyArray(),
        content = "",
        sig = "",
    )
}

private class OpenedSubscription(val reqCommand: ReqCmd, val relayUrl: String) {
    val messages = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 32)
}

private class FakeTransport : LiveSubscriptionTransport {
    val opened = mutableListOf<OpenedSubscription>()
    val updated = mutableListOf<OpenedSubscription>()
    val closed = mutableListOf<ClosedSubscription>()
    var reconnects = 0

    data class ClosedSubscription(val subId: String, val relayUrl: String)

    override suspend fun openLiveSubscription(reqCommand: ReqCmd, relayUrl: String): Flow<NostrIncomingMessage> =
        OpenedSubscription(reqCommand, relayUrl).also { opened += it }.messages.asSharedFlow()

    override suspend fun updateLiveSubscription(reqCommand: ReqCmd, relayUrl: String) {
        updated += OpenedSubscription(reqCommand, relayUrl)
    }

    override suspend fun closeLiveSubscription(subId: String, relayUrl: String) {
        closed += ClosedSubscription(subId, relayUrl)
    }

    override suspend fun reconnectAll() {
        reconnects++
    }
}

private class FakeChatRepository(
    private val rooms: StateFlow<List<LocalChatRoom>>,
    private val dmRelays: StateFlow<List<NormalizedRelayUrl>>,
) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {

    override suspend fun observeChatRoomSummaryListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = observeChatRoomListByPublicKey(publicKey)

    override suspend fun observeChatRoomListByPublicKey(publicKey: String): Flow<List<LocalChatRoom>> = rooms

    override suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> = getChatRoomListByPublicKey(publicKey)

    override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> = rooms.value

    override fun observeDmRelaysForPublicKey(publicKey: String): Flow<List<NormalizedRelayUrl>> = dmRelays

    override suspend fun getDmRelaysForPublicKey(publicKey: String): List<NormalizedRelayUrl> = dmRelays.value
}

private open class RecordingNostrRepository : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
    /** (event id, relay it arrived from) */
    val saved = mutableListOf<Pair<String, String>>()
    val queued = mutableListOf<NegentropySynchronizeRequest>()
    val queuedEvents = mutableListOf<SynchronizeNostrEventRequest>()

    override suspend fun saveNostrEvent(
        nostrEvent: NostrEvent,
        relayURL: String,
        synchronizationRelayURLs: List<String>,
        level: Int,
        activeKeyPair: KeyPair,
    ) {
        saved += nostrEvent.id to relayURL
    }

    override suspend fun queueNegentropySynchronizeRequest(
        negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
    ) {
        queued += negentropySynchronizeRequests
    }

    override suspend fun queueSynchronizeNostrEvent(
        synchronizeNostrEventRequests: List<SynchronizeNostrEventRequest>,
    ) {
        queuedEvents += synchronizeNostrEventRequests
    }
}
