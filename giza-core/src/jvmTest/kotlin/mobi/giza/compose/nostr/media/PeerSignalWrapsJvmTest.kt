package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.DisappearingMessages

/** docs/p2p-media-webtorrent.md, D4: the ephemeral gift wrap, and who offers go to. */
class PeerSignalWrapsJvmTest {

    private val alice = NostrSignerInternal(KeyPair())
    private val bob = NostrSignerInternal(KeyPair())
    private val mallory = NostrSignerInternal(KeyPair())
    private val createdAt = 1_800_000_000L

    private val offer = PeerSignal(
        type = PeerSignal.Type.OFFER,
        infoHashHex = "d54c6fd2d929b4b17310323aec5d2c149dfc4b6e",
        offerIdHex = "11".repeat(20),
        peerIdHex = "22".repeat(20),
        sdp = "v=0\r\n",
    )

    @Test
    fun `an ephemeral wrap hides the sender, expires in minutes, and opens to the signal`() = runBlocking {
        val wrap = PeerSignalWraps.wrap(alice, bob.pubKey, offer, createdAt)

        assertEquals(PeerSignals.WRAP_KIND, wrap.kind)
        assertNotEquals(alice.pubKey, wrap.pubKey, "the outer event is signed by a throwaway key")
        assertEquals(listOf(bob.pubKey), wrap.tags.filter { it[0] == "p" }.map { it[1] })
        assertEquals(createdAt + PeerSignals.LIFETIME_SECONDS, DisappearingMessages.expirationOf(wrap.tags, createdAt))

        val opened = PeerSignalWraps.open(wrap, bob)
        assertEquals(PeerSignalWraps.Opened(alice.pubKey, offer), opened?.copy(createdAt = null))
    }

    @Test
    fun `the stored fallback is a kind-1059 wrap that opens the same way`() = runBlocking {
        val wrap = PeerSignalWraps.wrap(alice, bob.pubKey, offer, createdAt, ephemeral = false)
        assertEquals(GiftWrapEvent.KIND, wrap.kind)
        assertEquals(PeerSignalWraps.Opened(alice.pubKey, offer), PeerSignalWraps.open(wrap, bob)?.copy(createdAt = null))
    }

    @Test
    fun `a wrap for someone else does not open`() = runBlocking {
        val wrap = PeerSignalWraps.wrap(alice, bob.pubKey, offer, createdAt)
        assertNull(runCatching { PeerSignalWraps.open(wrap, mallory) }.getOrNull())
    }

    @Test
    fun `offers go to the sender first, and to other members once a round has waited`() {
        val router = PeerSignalRouter(askOthersAfterSeconds = 20, othersPerRound = 2)
        val members = listOf(alice.pubKey, bob.pubKey, mallory.pubKey, "c".repeat(64))
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt)

        assertEquals(listOf(alice.pubKey), router.targetsFor(offer.infoHashHex, offerCount = 4, now = createdAt + 5))
        assertEquals(
            listOf(alice.pubKey, bob.pubKey, mallory.pubKey),
            router.targetsFor(offer.infoHashHex, offerCount = 4, now = createdAt + 20),
        )
        assertEquals(
            listOf(alice.pubKey, "c".repeat(64), bob.pubKey),
            router.targetsFor(offer.infoHashHex, offerCount = 4, now = createdAt + 50),
        )
        assertEquals(emptyList(), router.targetsFor("ff".repeat(20), offerCount = 4, now = createdAt))
    }

    @Test
    fun `only the chat's people may talk about a torrent, and an answer goes back to its offerer once`() {
        val router = PeerSignalRouter()
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = listOf(bob.pubKey), now = createdAt)
        assertTrue(router.mayTalkAbout(offer.infoHashHex, alice.pubKey))
        assertTrue(router.mayTalkAbout(offer.infoHashHex, bob.pubKey))
        assertFalse(router.mayTalkAbout(offer.infoHashHex, mallory.pubKey))

        router.rememberOffer(offer.offerIdHex, bob.pubKey, now = 1_800_000_000)
        assertEquals(bob.pubKey, router.answerTargetFor(offer.offerIdHex))
        assertNull(router.answerTargetFor(offer.offerIdHex))
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `offers waiting for an answer are bounded - by age and by count`() {
        val router = PeerSignalRouter()
        router.rememberOffer("old", bob.pubKey, now = createdAt)
        router.rememberOffer("new", bob.pubKey, now = createdAt + PeerSignals.LIFETIME_SECONDS + 1)
        assertNull(router.answerTargetFor("old"), "an offer outlived its signal")
        assertEquals(bob.pubKey, router.answerTargetFor("new"))

        repeat(PeerSignalRouter.MAX_PENDING_OFFERS + 10) { router.rememberOffer("o$it", bob.pubKey, now = createdAt) }
        assertNull(router.answerTargetFor("o0"), "the oldest was kept past the cap")
        assertEquals(bob.pubKey, router.answerTargetFor("o${PeerSignalRouter.MAX_PENDING_OFFERS + 9}"))
    }

    @Test
    fun `a signal older than its lifetime - or from the future - is not acted on`() = runBlocking {
        val router = PeerSignalRouter()
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = listOf(bob.pubKey), now = createdAt)
        val relay = NostrPeerSignalRelay(bob, router, WrapPublisher { _, _ -> true }, now = { createdAt })

        relay.receiveOpened(PeerSignalWraps.Opened(alice.pubKey, offer, createdAt - PeerSignals.LIFETIME_SECONDS - 1))
        relay.receiveOpened(PeerSignalWraps.Opened(alice.pubKey, offer.copy(offerIdHex = "aa".repeat(10)), createdAt + 3_600))
        assertNull(router.answerTargetFor(offer.offerIdHex), "a stale offer was taken")
        assertNull(router.answerTargetFor("aa".repeat(10)), "an offer from the future was taken")

        relay.receiveOpened(PeerSignalWraps.Opened(alice.pubKey, offer, createdAt - 10))
        assertEquals(alice.pubKey, router.answerTargetFor(offer.offerIdHex))
    }

    @Test
    fun `someone removed from the group is neither written to nor heard from - whatever the torrent was registered with`() = runBlocking {
        val router = PeerSignalRouter(askOthersAfterSeconds = 0)
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = listOf(alice.pubKey, bob.pubKey), now = createdAt)
        val inRoom = mutableSetOf(alice.pubKey, bob.pubKey, mallory.pubKey)
        val sentTo = mutableListOf<String>()
        val relay = NostrPeerSignalRelay(
            mallory, router, WrapPublisher { _, to -> sentTo += to; true }, now = { createdAt },
            currentMembers = { room -> if (room == "room") inRoom.toSet() else null },
        )

        // Bob offers while still a member; then a commit removes him.
        relay.receiveOpened(PeerSignalWraps.Opened(bob.pubKey, offer, createdAt))
        inRoom -= bob.pubKey

        relay.sendAnswer(offer.copy(type = PeerSignal.Type.ANSWER), toPeerIdHex = offer.peerIdHex)
        assertTrue(sentTo.isEmpty(), "an answer, with this device's addresses, went to someone removed")

        repeat(2) { relay.sendOffer(offer.copy(offerIdHex = "3$it".repeat(20))) }
        assertEquals(listOf(alice.pubKey), sentTo, "an offer went to someone removed")

        relay.receiveOpened(PeerSignalWraps.Opened(bob.pubKey, offer.copy(offerIdHex = "44".repeat(20)), createdAt))
        assertNull(router.answerTargetFor("44".repeat(20)), "someone removed was heard from")

        // The sender too, once removed, hears of the torrent no more.
        inRoom -= alice.pubKey
        sentTo.clear()
        relay.sendOffer(offer.copy(offerIdHex = "55".repeat(20)))
        assertTrue(sentTo.isEmpty())
    }

    @Test
    fun `a round's offers reach every member once, in turn - none is asked twice while another waits`() = runBlocking {
        val carol = NostrSignerInternal(KeyPair())
        val router = PeerSignalRouter(askOthersAfterSeconds = 0, othersPerRound = 3)
        router.register(
            offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey,
            members = listOf(alice.pubKey, bob.pubKey, carol.pubKey, mallory.pubKey), now = createdAt,
        )
        val sentTo = mutableListOf<String>()
        val relay = NostrPeerSignalRelay(NostrSignerInternal(KeyPair()), router, WrapPublisher { _, to -> sentTo += to; true }, now = { createdAt })

        repeat(4) { relay.sendOffer(offer.copy(offerIdHex = "6$it".repeat(20))) }

        assertEquals(listOf(alice.pubKey, bob.pubKey, carol.pubKey, mallory.pubKey), sentTo)
    }

    @Test
    fun `a signal opened for one profile is never handed to another profile's engine`() = runBlocking {
        while (PeerSignalInbox.pollOpened() != null) Unit
        val profileA = NostrSignerInternal(KeyPair())
        val profileB = NostrSignerInternal(KeyPair())
        val router = PeerSignalRouter()
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = listOf(alice.pubKey), now = createdAt)
        val relayB = NostrPeerSignalRelay(profileB, router, WrapPublisher { _, _ -> true }, now = { createdAt })
        val delivered = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        relayB.tracker = SignalDelivery { delivered.trySend(it.offerIdHex); true }

        // Queued for A as the app switched to B, then one for B.
        PeerSignalInbox.offerOpened(profileA.pubKey, PeerSignalWraps.Opened(alice.pubKey, offer.copy(offerIdHex = "aa".repeat(20)), createdAt))
        PeerSignalInbox.offerOpened(profileB.pubKey.uppercase(), PeerSignalWraps.Opened(alice.pubKey, offer.copy(offerIdHex = "bb".repeat(20)), createdAt))
        val draining = launch { PeerSignalInbox.forwardTo(relayB, recipient = profileB.pubKey) }

        assertEquals("bb".repeat(20), kotlinx.coroutines.withTimeout(5_000) { delivered.receive() })
        kotlinx.coroutines.delay(100)
        assertTrue(delivered.isEmpty, "profile A's signal reached profile B's engine")
        draining.cancel()
    }

    @Test
    fun `re-registering a torrent preserves the sender delay and peer rotation cursor`() {
        val carol = NostrSignerInternal(KeyPair()).pubKey
        val dave = NostrSignerInternal(KeyPair()).pubKey
        val router = PeerSignalRouter(askOthersAfterSeconds = 20, othersPerRound = 1)
        val members = listOf(alice.pubKey, bob.pubKey, carol, dave)

        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt)
        assertEquals(listOf(alice.pubKey), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt))
        assertEquals(listOf(alice.pubKey, bob.pubKey), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 20))

        // Retrying register() must not reset registeredAt back to createdAt+25 or rewind nextOther to bob.
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt + 25)
        assertEquals(listOf(alice.pubKey, carol), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 25))
    }

    @Test
    fun `forget with preserveProgress keeps retry state inactive until re-registered, and plain forget clears it`() {
        val carol = NostrSignerInternal(KeyPair()).pubKey
        val router = PeerSignalRouter(askOthersAfterSeconds = 20, othersPerRound = 1)
        val members = listOf(alice.pubKey, bob.pubKey, carol)

        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt)
        assertEquals(listOf(alice.pubKey, bob.pubKey), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 20))

        router.forget(offer.infoHashHex, preserveProgress = true, now = createdAt + 21)
        assertFalse(router.mayTalkAbout(offer.infoHashHex, alice.pubKey))
        assertEquals(emptyList(), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 25))

        // Re-register restores elapsed delay and rotation cursor (carol comes next, not bob).
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt + 30)
        assertEquals(listOf(alice.pubKey, carol), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 30))

        // Plain forget drops saved progress completely.
        router.forget(offer.infoHashHex, preserveProgress = false, now = createdAt + 31)
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = members, now = createdAt + 40)
        assertEquals(listOf(alice.pubKey), router.targetsFor(offer.infoHashHex, offerCount = 2, now = createdAt + 40))
    }

    @Test
    fun `same-account fallback targets are retained while the sender device drops only its own echoed offer`() = runBlocking {
        val routerDev1 = PeerSignalRouter(askOthersAfterSeconds = 0, othersPerRound = 2)
        val routerDev2 = PeerSignalRouter(askOthersAfterSeconds = 0, othersPerRound = 2)
        val members = listOf(alice.pubKey.uppercase(), bob.pubKey.uppercase())
        routerDev1.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey.uppercase(), members = members, now = createdAt)
        routerDev2.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey.uppercase(), members = members, now = createdAt)

        // Case-insensitive permission check succeeds across uppercase registration and lowercase queries.
        assertTrue(routerDev1.mayTalkAbout(offer.infoHashHex, bob.pubKey))

        val deliveredToDev1 = mutableListOf<PeerSignal>()
        val deliveredToDev2 = mutableListOf<PeerSignal>()
        lateinit var relayDev1: NostrPeerSignalRelay
        lateinit var relayDev2: NostrPeerSignalRelay
        val publisher = WrapPublisher { wrap, recipient ->
            // Alice is offline; wraps addressed to Bob fan out to both Bob devices.
            if (recipient.equals(bob.pubKey, ignoreCase = true)) {
                relayDev1.receive(wrap)
                relayDev2.receive(wrap)
            }
            true
        }
        relayDev1 = NostrPeerSignalRelay(bob, routerDev1, publisher, now = { createdAt })
            .also { it.tracker = SignalDelivery { s -> deliveredToDev1 += s; true } }
        relayDev2 = NostrPeerSignalRelay(bob, routerDev2, publisher, now = { createdAt })
            .also { it.tracker = SignalDelivery { s -> deliveredToDev2 += s; true } }

        // Offer 0 goes to Alice (offline); Offer 1 falls back to Bob (shared pubkey of Device 1 & Device 2).
        assertTrue(relayDev2.sendOffer(offer.copy(offerIdHex = "aa".repeat(20))))
        assertTrue(relayDev2.sendOffer(offer.copy(offerIdHex = "bb".repeat(20))))

        // Device 2 drops its own echoed offer; Device 1 receives it and can answer back to Bob.
        assertEquals(emptyList(), deliveredToDev2.map { it.offerIdHex }, "fetcher must drop its own echoed offer")
        assertEquals(listOf("bb".repeat(20)), deliveredToDev1.map { it.offerIdHex }, "seeder on same account must receive offer")

        relayDev1.sendAnswer(offer.copy(type = PeerSignal.Type.ANSWER, offerIdHex = "bb".repeat(20)), toPeerIdHex = offer.peerIdHex)
        assertEquals(listOf("bb".repeat(20)), deliveredToDev2.filter { it.type == PeerSignal.Type.ANSWER }.map { it.offerIdHex })
    }

    @Test
    fun `echoed offers sent by this relay are dropped before reaching tracker deliver`() = runBlocking {
        val router = PeerSignalRouter()
        router.register(offer.infoHashHex, chatRoomId = "room", sender = alice.pubKey, members = listOf(alice.pubKey, bob.pubKey), now = createdAt)
        val relay = NostrPeerSignalRelay(alice, router, WrapPublisher { _, _ -> true }, now = { createdAt })
        var deliveredCount = 0
        relay.tracker = SignalDelivery {
            deliveredCount++
            true
        }

        // Alice (e.g. a second device on the same account) sends this offer.
        assertTrue(relay.sendOffer(offer))
        // An echo of that exact offerId back to this relay must be dropped cleanly before tracker.deliver().
        val delivered = relay.receiveOpened(PeerSignalWraps.Opened(alice.pubKey, offer, createdAt))
        assertFalse(delivered, "echoed self-offer must be dropped before tracker.deliver")
        assertEquals(0, deliveredCount)
        assertNull(router.answerTargetFor(offer.offerIdHex))
    }
}
