package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * docs/nip17-inbox-routing.md, Phase 1: a peer's inbox is found wherever they announced it.
 */
class InboxDiscoveryJvmTest {

    private val net = RelayNetwork()
    private val r2 = "wss://r2.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url
    private val sharedDefault = RelayNetwork.normalize(Relays.ephemeral.url)

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    private suspend fun RelayNetwork.Device.heldInbox(of: RelayNetwork.Device): List<String> =
        DmRelayRouting.extractVerifiedAnnouncedRelays(
            db.nostrEventDao().getNostrEventsByPublicKeyAndKind(of.publicKey, DmRelayListEvent.KIND),
            of.publicKey,
        ).map { it.url }

    @Test
    fun `an inbox announced only on an indexer is found from an npub`() = runBlocking {
        net.down += sharedDefault
        bob.announceInbox(listOf(r2), on = listOf(indexer))
        alice.knows(bob)

        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        net.pump()

        assertEquals(listOf(r2), alice.heldInbox(bob))
    }

    @Test
    fun `an inbox announced only on the peer's own relay is found through their outbox list`() = runBlocking {
        net.down += sharedDefault
        bob.announceInbox(listOf(r2), on = listOf(r2))
        bob.announceOutbox(listOf(r2), on = listOf(indexer))
        alice.knows(bob)

        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        net.pump()

        assertEquals(listOf(r2), alice.heldInbox(bob))
        val hop = alice.db.synchronizeNostrEventRequestDao().getAll().filter { it.purpose == InboxDiscovery.PURPOSE && it.level == 1 }
        assertEquals(listOf(r2), hop.map { it.relayURL }, "one hop, to the relay bob writes to")
    }

    @Test
    fun `a wrap from a member whose inbox is unknown asks for it, hinting the relay it came in on`() = runBlocking {
        alice.announceInbox(listOf("wss://r1.example/"), on = listOf(indexer))
        alice.knows(bob)
        bob.knows(alice)

        val room = assertNotNull(alice.db.nostrNip17Dao().createNip17ChatRoom(alice.publicKey, listOf(bob.publicKey)))
        alice.chat.sendChatMessage(text = "hello bob", localChatRoom = room)
        net.pump()

        assertEquals(listOf("hello bob"), bob.receivedTexts())
        val asked = bob.db.synchronizeNostrEventRequestDao().getAll().filter { it.purpose == InboxDiscovery.PURPOSE }
        assertTrue(asked.any { it.relayURL == indexer }, "the indexers were not asked: ${asked.map { it.relayURL }}")
        assertTrue(asked.any { it.relayURL == sharedDefault }, "the relay the wrap came in on was not asked")
        assertEquals(listOf("wss://r1.example/"), bob.heldInbox(alice))
    }

    @Test
    fun `asking twice in a day queues nothing new`() = runBlocking {
        alice.knows(bob)
        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        val once = alice.db.synchronizeNostrEventRequestDao().getAll().count { it.purpose == InboxDiscovery.PURPOSE }
        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        assertEquals(once, alice.db.synchronizeNostrEventRequestDao().getAll().count { it.purpose == InboxDiscovery.PURPOSE })
        assertEquals(InboxDiscovery.relaysToAsk().size, once)
    }

    @Test
    fun `an inbox is looked up when none is held or the one held is a day old`() = runBlocking {
        val event = bob.announceInbox(listOf(r2), on = emptyList())
        val now = Clock.System.now()
        val fresh = assertNotNull(NostrEvent.fromEvent(event)).copy(savedAt = now - 1.hours)
        val stale = fresh.copy(savedAt = now - 25.hours)

        assertTrue(InboxDiscovery.needsLookup(emptyList(), bob.publicKey, now))
        assertFalse(InboxDiscovery.needsLookup(listOf(fresh), bob.publicKey, now))
        assertTrue(InboxDiscovery.needsLookup(listOf(stale), bob.publicKey, now))
        // Someone else's list is no inbox for bob.
        assertTrue(InboxDiscovery.needsLookup(listOf(fresh), alice.publicKey, now))
    }

    @Test
    fun `the hop asks only relays not already asked, at level 1, for the inbox alone`() {
        val tags = arrayOf(
            arrayOf("r", r2, "write"),
            arrayOf("r", indexer),
            arrayOf("r", "wss://read-only.example/", "read"),
        )
        val hop = InboxDiscovery.outboxRequests(bob.publicKey, tags)
        assertEquals(listOf(r2), hop.map { it.relayURL })
        assertTrue(hop.all { it.level == 1 })
        assertEquals(listOf(DmRelayListEvent.KIND), hop.single().synchronizationFilters.single().kinds?.toList())
    }

    @Test
    fun `peers without an inbox are those with no verified list held`() = runBlocking {
        val list = bob.announceInbox(listOf(r2), on = emptyList())
        assertEquals(setOf(bob.publicKey), alice.chat.peersWithoutInbox(listOf(bob.publicKey)))

        alice.db.nostrEventDao().upsert(assertNotNull(NostrEvent.fromEvent(list)))
        assertEquals(emptySet(), alice.chat.peersWithoutInbox(listOf(bob.publicKey)))
    }
}
