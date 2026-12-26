package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.GroupDmWrapState
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.nostr.groupdm.EcdhPurpose

/**
 * Phase 7 of docs/group-threshold-ecdh.md: a person on a stock NIP-17 client writes to the
 * group's npub, and the admins' devices read it, with a share-holder who is not an admin
 * reading nothing.
 */
class GroupDmReceiveJvmTest {
    private val net = GroupDmNetwork(n = 4, t = 2)
    private val a get() = net.devices[0]
    private val b get() = net.devices[1]
    private val c get() = net.devices[2]
    private val d get() = net.devices[3]

    @BeforeTest
    fun setUp() = runBlocking {
        net.admins = net.members.take(3).toSet()
        net.install()
        net.all()
        net.openMessages()
    }

    @AfterTest
    fun tearDown() {
        net.close()
        GroupDmReceiver.maxNewWrapRoundsPerHour = 60
        GroupDmReceiver.maxQueuedWrapsPerRoom = 64
        GroupDmReceiver.maxWrapWorkPerPass = 64
    }

    private val sender = KeyPair()
    private val holdC = { from: GroupDmNetwork.Device, _: MarmotInnerEvent -> from === c }

    private suspend fun texts(device: GroupDmNetwork.Device) =
        device.db.groupDmDao().getMessages(net.roomId).sortedBy { it.createdAt }.map { Event.fromJson(it.rumorJson).content }

    private suspend fun wrapAt(sender: KeyPair, text: String, createdAt: Long): GiftWrapEvent {
        val rumor = Event("", sender.pubKey.toHexKey(), 1_700_000_000, 14, arrayOf(arrayOf("p", net.roomId)), text, "")
        val seal = SealEvent.create(rumor, net.roomId, NostrSignerInternal(sender))
        return GiftWrapEvent.create(event = seal, recipientPubKey = net.roomId, createdAt = createdAt)
    }

    @Test
    fun `a message from an outside identity opens on all three admin devices once two have answered`(): Unit = runBlocking {
        val wrap = net.wrapFrom(sender, "dumela, group")
        net.receive(wrap, a, b, c, d)
        net.pump(hold = holdC)

        listOf(a, b, c).forEach { device ->
            assertEquals(listOf("dumela, group"), texts(device), "$device")
            val message = device.db.groupDmDao().getMessages(net.roomId).single()
            assertEquals(sender.pubKey.toHexKey(), message.senderPublicKey)
            assertFalse(message.outgoing)
            assertEquals(GroupDmWrapState.OPENED, device.db.groupDmDao().getWrap(wrap.id)?.state)
        }
    }

    @Test
    fun `a share-holder who is not an admin files nothing, and no NostrEvent or gift wrap row is written`(): Unit = runBlocking {
        val wrap = net.wrapFrom(sender, "for the admins")
        net.receive(wrap, a, b, c, d)
        net.pump()

        assertFalse(GroupDmReceiver.readsFor(d.db, net.roomId, d.publicKey))
        assertEquals(emptyList(), d.db.groupDmDao().getMessages(net.roomId))
        assertEquals(null, d.db.groupDmDao().getWrap(wrap.id))
        // On an admin's device, through storeNostrEvent as the old path would see it.
        val relay = "wss://dm.example.com"
        val again = net.wrapFrom(sender, "through the old door")
        a.db.nostrDao().storeNostrEvent(
            mobi.giza.compose.database.model.NostrEvent(
                id = again.id, pubKey = again.pubKey, kind = again.kind, tags = again.tags, content = again.content,
                sig = again.sig, createdAt = kotlin.time.Instant.fromEpochSeconds(again.createdAt),
            ),
            relay, listOf(relay), 0, a.keyPair,
        )
        assertEquals(null, a.db.nostrEventDao().getNostrEventById(again.id), "no NostrEvent row")
        assertEquals(emptyList(), a.db.giftWrapMessageDao().getAllGiftWrapMessages(), "no GiftWrapMessage row")
        assertTrue(a.db.groupDmDao().getWrap(again.id) != null, "the group's ledger has it")
    }

    @Test
    fun `a second message from the same sender takes one round`(): Unit = runBlocking {
        net.receive(net.wrapFrom(sender, "one"), a, b, c)
        net.pump()
        val roundsBefore = a.db.groupDmDao().getAllOpenRounds().size to roundsOn(a)

        net.receive(net.wrapFrom(sender, "two"), a, b, c)
        net.pump()
        assertEquals(listOf("one", "two"), texts(a).sorted())
        assertEquals(roundsBefore.second + 1, roundsOn(a), "the wrap's round only; the seal's key was kept")
    }

    private suspend fun roundsOn(device: GroupDmNetwork.Device): Int =
        device.db.groupDmDao().countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)) +
            listOf(EcdhPurpose.SEAL).sumOf { 0 } +
            device.db.groupDmDao().getConversationKeys(net.roomId).size

    @Test
    fun `the same rumor in two wraps is one message`(): Unit = runBlocking {
        val rumor = Event("", sender.pubKey.toHexKey(), 1_700_000_000, 14, arrayOf(arrayOf("p", net.roomId)), "once", "")
        val seal = SealEvent.create(rumor, net.roomId, NostrSignerInternal(sender))
        net.receive(GiftWrapEvent.create(seal, net.roomId), a, b, c)
        net.receive(GiftWrapEvent.create(seal, net.roomId), a, b, c)
        net.pump()
        listOf(a, b, c).forEach { assertEquals(listOf("once"), texts(it)) }
    }

    private suspend fun wrapWith(ephemeral: KeyPair, sender: KeyPair, text: String): GiftWrapEvent {
        val rumor = Event("", sender.pubKey.toHexKey(), 1_700_000_000, 14, arrayOf(arrayOf("p", net.roomId)), text, "")
        val seal = SealEvent.create(rumor, net.roomId, NostrSignerInternal(sender))
        val signer = NostrSignerSync(ephemeral)
        return signer.sign(GiftWrapEvent.build(seal, PTag(net.roomId), signer))
    }

    @Test
    fun `two wraps reusing one ephemeral key and a seal equal to its wrap key both open`(): Unit = runBlocking {
        val ephemeral = KeyPair()
        net.receive(wrapWith(ephemeral, sender, "first reused wrap"), a, b, c)
        net.receive(wrapWith(ephemeral, sender, "second reused wrap"), a, b, c)
        net.receive(wrapWith(sender, sender, "seal and wrap share a key"), a, b, c)
        net.pump()

        listOf(a, b, c).forEach { device ->
            assertEquals(
                listOf("first reused wrap", "seal and wrap share a key", "second reused wrap"),
                texts(device).sorted(),
            )
        }
    }

    @Test
    fun `a promoted admin's device opens a wrap from before the promotion`(): Unit = runBlocking {
        net.admins = setOf(net.members[0], net.members[1])
        val wrap = net.wrapFrom(sender, "before you were an admin")
        net.receive(wrap, a, b, c)
        net.pump()
        assertEquals(emptyList(), texts(c), "not an admin yet")

        net.admins = net.members.take(3).toSet()
        net.receive(wrap, c)
        net.pump()
        assertEquals(listOf("before you were an admin"), texts(c))
    }

    @Test
    fun `the rate cap queues rather than drops`(): Unit = runBlocking {
        GroupDmReceiver.maxNewWrapRoundsPerHour = 2
        val wraps = (1..3).map { net.wrapFrom(KeyPair(), "message $it") }
        wraps.forEach { net.receive(it, a) }
        val dao = a.db.groupDmDao()
        assertEquals(1, dao.getWrapsInState(net.roomId, GroupDmWrapState.QUEUED.name).size, "one waits")
        assertEquals(2, dao.countWrapRoundsSince(net.roomId, Clock.System.now() - 1.hours))

        // An hour on: the queued one opens.
        dao.getAllOpenRounds().forEach { dao.upsertRound(it.copy(openedAt = Clock.System.now() - 2.hours)) }
        GroupEcdhManager.advance(a.db, a.context()!!)
        assertEquals(emptyList(), dao.getWrapsInState(net.roomId, GroupDmWrapState.QUEUED.name))
        net.receive(wraps[0], b); net.receive(wraps[1], b); net.receive(wraps[2], b)
        GroupDmReceiver.maxNewWrapRoundsPerHour = 60
        net.pump(between = listOf(a, b))
        assertEquals(listOf("message 1", "message 2", "message 3"), texts(a).sorted())
    }

    @Test
    fun `a far-future wrap cannot poison the live subscription watermark`(): Unit = runBlocking {
        val futureAt = 4_000_000_000L
        val wrap = wrapAt(sender, "from the future", futureAt)
        net.receive(wrap, a)

        val dao = a.db.groupDmDao()
        val ledger = dao.getWrap(wrap.id)!!
        val watermark = dao.newestWrapCreatedAt(net.roomId)!!
        assertEquals(futureAt, ledger.createdAt.epochSeconds)
        assertEquals(ledger.receivedAt, watermark)
        assertTrue(watermark.epochSeconds <= Clock.System.now().epochSeconds)

        val filters = LiveSubscriptionManager.groupDmFilters(
            listOf(GroupDmInbox(net.roomId, listOf("wss://one.example/"), watermark.epochSeconds))
        )
        assertEquals(watermark.epochSeconds - 2 * 24 * 60 * 60, filters.getValue("wss://one.example/").single().since)
    }

    @Test
    fun `a far-future queued wrap does not overtake a later local receipt and still resumes`(): Unit = runBlocking {
        GroupDmReceiver.maxNewWrapRoundsPerHour = 1
        val first = wrapAt(KeyPair(), "first", 1_700_000_000)
        val future = wrapAt(KeyPair(), "future", 4_000_000_000)
        val latest = wrapAt(KeyPair(), "latest", 1_700_000_000)
        net.receive(first, a)
        net.receive(future, a)
        net.receive(latest, a)

        val dao = a.db.groupDmDao()
        val received = Clock.System.now()
        dao.upsertWrap(dao.getWrap(first.id)!!.copy(receivedAt = received))
        dao.upsertWrap(dao.getWrap(future.id)!!.copy(receivedAt = received + 1.seconds))
        dao.upsertWrap(dao.getWrap(latest.id)!!.copy(receivedAt = received + 2.seconds))
        dao.getAllOpenRounds().forEach { dao.upsertRound(it.copy(openedAt = Clock.System.now() - 2.hours)) }

        GroupEcdhManager.advance(a.db, a.context()!!)
        assertEquals(GroupDmWrapState.QUEUED, dao.getWrap(future.id)?.state)
        assertEquals(GroupDmWrapState.WAITING, dao.getWrap(latest.id)?.state)
        assertEquals(2, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))

        GroupDmReceiver.maxNewWrapRoundsPerHour = 60
        GroupEcdhManager.advance(a.db, a.context()!!)
        assertEquals(GroupDmWrapState.WAITING, dao.getWrap(future.id)?.state)
        assertEquals(3, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
    }

    @Test
    fun `duplicate redelivery does not advance a queued wrap but an explicit restart does`(): Unit = runBlocking {
        GroupDmReceiver.maxNewWrapRoundsPerHour = 0
        val wrap = wrapAt(sender, "redelivered", 1_700_000_000)
        net.receive(wrap, a)
        val dao = a.db.groupDmDao()
        assertEquals(GroupDmWrapState.QUEUED, dao.getWrap(wrap.id)?.state)

        GroupDmReceiver.maxNewWrapRoundsPerHour = 1
        net.receive(wrap, a)
        assertEquals(GroupDmWrapState.QUEUED, dao.getWrap(wrap.id)?.state)
        assertEquals(0, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))

        GroupEcdhManager.advance(a.db, a.context()!!)
        assertEquals(GroupDmWrapState.WAITING, dao.getWrap(wrap.id)?.state)
        assertEquals(1, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
    }

    @Test
    fun `queued storage is capped per room without accepting excess arrivals`(): Unit = runBlocking {
        GroupDmReceiver.maxNewWrapRoundsPerHour = 0
        GroupDmReceiver.maxQueuedWrapsPerRoom = 2
        val wraps = (1..4).map { wrapAt(KeyPair(), "message $it", 1_700_000_000L + it) }
        wraps.forEach { net.receive(it, a) }

        val dao = a.db.groupDmDao()
        assertEquals(2, dao.getWrapsInState(net.roomId, GroupDmWrapState.QUEUED.name).size)
        assertEquals(setOf(wraps[0].id, wraps[1].id), wraps.take(2).mapNotNull { dao.getWrap(it.id)?.id }.toSet())
        assertEquals(null, dao.getWrap(wraps[2].id))
        assertEquals(null, dao.getWrap(wraps[3].id))
        assertEquals(0, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
    }

    @Test
    fun `waiting wraps count against the pending storage cap`(): Unit = runBlocking {
        GroupDmReceiver.maxQueuedWrapsPerRoom = 2
        val wraps = (1..4).map { wrapAt(sender, "message $it", 1_700_000_000L + it) }
        wraps.forEach { net.receive(it, a) }

        val dao = a.db.groupDmDao()
        assertTrue(dao.getWrap(wraps[0].id) != null)
        assertTrue(dao.getWrap(wraps[1].id) != null)
        assertEquals(null, dao.getWrap(wraps[2].id))
        assertEquals(null, dao.getWrap(wraps[3].id))
        assertEquals(2, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
    }

    @Test
    fun `each receiver step opens only its work budget and resumes the remainder`(): Unit = runBlocking {
        GroupDmReceiver.maxWrapWorkPerPass = 2
        val wraps = (1..5).map { wrapAt(KeyPair(), "message $it", 1_700_000_000L + it) }
        wraps.forEach { net.ledger(a, it) }
        val dao = a.db.groupDmDao()

        assertTrue(GroupDmReceiver.step(a.db, a.context()!!))
        assertEquals(2, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
        assertTrue(GroupDmReceiver.step(a.db, a.context()!!))
        assertEquals(4, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
        assertTrue(GroupDmReceiver.step(a.db, a.context()!!))
        assertEquals(5, dao.countWrapRoundsSince(net.roomId, kotlin.time.Instant.fromEpochSeconds(0)))
        assertFalse(GroupDmReceiver.step(a.db, a.context()!!))
    }

    @Test
    fun `live-group-dm asks each relay for the groups that list it, two days before the newest wrap`() {
        val dm = mobi.giza.compose.nostr.Relays.DefaultDMRelayList.first().url
        val filters = LiveSubscriptionManager.groupDmFilters(
            listOf(
                GroupDmInbox("a".repeat(64), listOf("wss://one.example/"), newestWrapAt = 1_700_000_000),
                GroupDmInbox("b".repeat(64), listOf("wss://two.example/"), newestWrapAt = null),
            )
        )
        val one = filters.getValue("wss://one.example/").single()
        assertEquals(listOf(GiftWrapEvent.KIND), one.kinds)
        assertEquals(listOf("a".repeat(64)), one.tags?.get("p"))
        assertEquals(1_700_000_000L - 2 * 24 * 60 * 60, one.since)
        assertEquals(null, filters.getValue("wss://two.example/").single().since, "a room with nothing yet asks from the start")
        assertEquals(listOf("a".repeat(64), "b".repeat(64)), filters.getValue(dm).single().tags?.get("p"), "the app's own DM relays carry every room")
        assertEquals(emptyMap(), LiveSubscriptionManager.groupDmFilters(emptyList()))
    }
}
