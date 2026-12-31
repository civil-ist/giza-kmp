package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * docs/nip17-inbox-routing.md, Phase 3: our own inbox and outbox lists go where other people look.
 */
class InboxPublishingJvmTest {

    private val net = RelayNetwork()
    private val r1 = "wss://r1.example/"
    private val w1 = "wss://write.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url
    private val sharedDefault = RelayNetwork.normalize(Relays.ephemeral.url)

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    @Test
    fun `an inbox list goes to the defaults, its own relays, our write relays and the indexers`() {
        val relays = InboxPublishing.relaysFor(
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", r1)),
            ownWriteRelays = listOf(RelayUrlNormalizer.normalize(w1)),
        ).map { it.url }

        assertEquals(Relays.DefaultDMRelayList.map { it.url }, relays.take(Relays.DefaultDMRelayList.size))
        assertTrue(r1 in relays && w1 in relays)
        assertTrue(relays.containsAll(Relays.DefaultIndexerRelayList.map { it.url }))
        assertEquals(relays.distinct(), relays)
    }

    @Test
    fun `an outbox list goes to its write relays, not its read relays`() {
        val relays = InboxPublishing.relaysFor(
            kind = AdvertisedRelayListEvent.KIND,
            tags = arrayOf(arrayOf("r", w1, "write"), arrayOf("r", "wss://read.example/", "read")),
            ownWriteRelays = emptyList(),
        ).map { it.url }

        assertTrue(w1 in relays)
        assertTrue("wss://read.example/" !in relays)
    }

    @Test
    fun `an imported inbox list on one relay is spread where a stranger can find it`() = runBlocking {
        net.down += sharedDefault
        // As another client left it: on one relay, and nowhere this library or the indexers look.
        alice.announceInbox(listOf(r1), on = listOf(r1))
        val outbox = alice.announceOutbox(listOf(w1), on = emptyList())
        alice.db.nostrEventDao().upsert(assertNotNull(NostrEvent.fromEvent(outbox)))

        assertTrue(alice.nostr.ensureOwnListsAnnounced(alice.publicKey) > 0)
        net.pump()
        assertTrue(net.relay(indexer).values.any { it.kind == DmRelayListEvent.KIND && it.pubKey == alice.publicKey })
        assertTrue(net.relay(w1).values.any { it.kind == DmRelayListEvent.KIND && it.pubKey == alice.publicKey })

        bob.knows(alice)
        DirectMessagePeerSync.queue(bob.nostr, alice.publicKey)
        net.pump()
        assertEquals(
            listOf(r1),
            DmRelayRouting.extractVerifiedAnnouncedRelays(
                bob.db.nostrEventDao().getNostrEventsByPublicKeyAndKind(alice.publicKey, DmRelayListEvent.KIND),
                alice.publicKey,
            ).map { it.url },
        )
    }

    @Test
    fun `announcing again queues nothing new`() = runBlocking {
        alice.announceInbox(listOf(r1), on = emptyList())
        val first = alice.nostr.ensureOwnListsAnnounced(alice.publicKey)
        assertTrue(first > 0)
        assertEquals(0, alice.nostr.ensureOwnListsAnnounced(alice.publicKey))
    }
}
