package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * docs/nip17-inbox-routing.md, Phase 2: a wrap sent while the recipient's inbox was unknown is
 * owed to that inbox once it is found, and to a new one if they move -- within the wrap's expiry.
 */
class InboxRedeliveryJvmTest {

    private val net = RelayNetwork()
    private val r2 = "wss://r2.example/"
    private val r3 = "wss://r3.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url
    private val sharedDefault = RelayNetwork.normalize(Relays.ephemeral.url)

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    private fun wrapsFor(relay: String, who: RelayNetwork.Device) =
        net.relay(relay).values.filter { it.kind == GiftWrapEvent.KIND && it.tags.any { t -> t[0] == "p" && t[1] == who.publicKey } }

    /** Alice writes to bob without having asked where he reads: the wrap leaves for the defaults alone. */
    private suspend fun sendBlind(text: String) {
        alice.knows(bob)
        bob.knows(alice)
        val room = assertNotNull(alice.db.nostrNip17Dao().createNip17ChatRoom(alice.publicKey, listOf(bob.publicKey)))
        alice.chat.sendChatMessage(text = text, localChatRoom = room)
        net.pump()
    }

    @Test
    fun `an inbox found after the send gets the wrap`() = runBlocking {
        net.down += sharedDefault
        val inbox = bob.announceInbox(listOf(r2), on = listOf(indexer))
        sendBlind("before you told me")
        assertEquals(emptyList(), bob.receivedTexts())

        net.ingest(alice, inbox, indexer)
        net.pump()

        assertEquals(1, wrapsFor(r2, bob).size)
        assertEquals(listOf("before you told me"), bob.receivedTexts())
    }

    @Test
    fun `the same list arriving twice queues nothing the second time`() = runBlocking {
        val inbox = bob.announceInbox(listOf(r2), on = listOf(indexer))
        sendBlind("once")
        net.ingest(alice, inbox, indexer)
        val after = alice.db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size

        assertEquals(0, InboxRedelivery.redeliver(alice.db, bob.publicKey))
        assertEquals(after, alice.db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size)
    }

    @Test
    fun `an expired wrap is never sent on`() = runBlocking {
        bob.announceInbox(listOf(r2), on = listOf(indexer))
        sendBlind("gone by then")
        val list = net.relay(indexer).values.single { it.pubKey == bob.publicKey }
        alice.db.nostrEventDao().upsert(assertNotNull(mobi.giza.compose.database.model.NostrEvent.fromEvent(list)))

        // A day's policy by default; the wrap is stamped to outlive the rumor by at most two more.
        val wellAfter = Clock.System.now() + 5.days
        assertEquals(0, InboxRedelivery.redeliver(alice.db, bob.publicKey, now = wellAfter))
        assertTrue(InboxRedelivery.redeliver(alice.db, bob.publicKey) > 0, "the same wrap, unexpired, is owed")
    }

    @Test
    fun `a moved inbox gets recent wraps`() = runBlocking {
        bob.announceInbox(listOf(r2), on = listOf(indexer))
        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        net.pump()
        sendBlind("to the old inbox")
        assertEquals(1, wrapsFor(r2, bob).size)

        val moved = bob.announceInbox(listOf(r3), on = listOf(indexer), createdAt = Clock.System.now().epochSeconds + 10.seconds.inWholeSeconds)
        net.ingest(alice, moved, indexer)
        net.pump()

        assertEquals(1, wrapsFor(r3, bob).size, "the newer list's relay was not given the wrap")
    }
}
