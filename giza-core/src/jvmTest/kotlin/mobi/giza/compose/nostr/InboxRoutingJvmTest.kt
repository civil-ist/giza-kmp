package mobi.giza.compose.nostr

import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * docs/nip17-inbox-routing.md: two people whose DM inboxes share no relay can talk.
 *
 * Alice reads R1 and Bob reads R2. Each announced their inbox (kind 10050) and outbox (kind
 * 10002) the way most clients do: on their own relay and on an indexer. Each can name the other
 * -- a kind 0 is held -- and nothing more. The relay every copy of this library shares by
 * default is down, so nothing arrives by that coincidence.
 */
class InboxRoutingJvmTest {

    private val net = RelayNetwork()
    private val r1 = "wss://r1.example/"
    private val r2 = "wss://r2.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url
    private val sharedDefault = RelayNetwork.normalize(Relays.ephemeral.url)

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    private suspend fun announceDisjointInboxes() {
        alice.announceInbox(listOf(r1), on = listOf(r1, indexer))
        alice.announceOutbox(listOf(r1), on = listOf(indexer))
        bob.announceInbox(listOf(r2), on = listOf(r2, indexer))
        bob.announceOutbox(listOf(r2), on = listOf(indexer))
        alice.knows(bob)
        bob.knows(alice)
    }

    /** What the chat screen does on opening a conversation with [peer], then the message itself. */
    private suspend fun RelayNetwork.Device.startChatAndSend(peer: RelayNetwork.Device, text: String): LocalChatRoom {
        nostr.queueNegentropySynchronizeRequest(DirectMessagePeerSync.requests(peer.publicKey))
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(publicKey, listOf(peer.publicKey)))
        chat.sendChatMessage(text = text, localChatRoom = room)
        return room
    }

    /** A reply in the room the first message made on this device. */
    private suspend fun RelayNetwork.Device.reply(text: String) {
        val room = assertNotNull(db.chatRoomDao().getChatRoomListByUserPublicKey(publicKey).singleOrNull(), "$name has no room to reply in")
        chat.sendChatMessage(text = text, localChatRoom = room)
    }

    @Test
    fun `with the shared default up, both directions arrive`() = runBlocking {
        announceDisjointInboxes()

        alice.startChatAndSend(bob, "hello bob")
        net.pump()
        assertEquals(listOf("hello bob"), bob.receivedTexts())

        bob.reply("hello alice")
        net.pump()
        assertEquals(listOf("hello alice"), alice.receivedTexts())
    }

    @Ignore("docs/nip17-inbox-routing.md: passes once Phase 2 routes to an inbox Phase 1 found")
    @Test
    fun `with no shared relay, both directions arrive`() = runBlocking {
        net.down += sharedDefault
        announceDisjointInboxes()

        alice.startChatAndSend(bob, "hello bob")
        net.pump()
        assertEquals(listOf("hello bob"), bob.receivedTexts(), "alice's message did not reach bob's inbox")
        assertEquals(1, net.relay(r2).values.count { it.kind == 1059 && it.tags.any { t -> t[0] == "p" && t[1] == bob.publicKey } })

        bob.reply("hello alice")
        net.pump()
        assertEquals(listOf("hello alice"), alice.receivedTexts(), "bob's reply did not reach alice's inbox")
    }

    @Ignore("docs/nip17-inbox-routing.md: passes once Phase 2 routes to an inbox Phase 1 found")
    @Test
    fun `with no shared relay, a message sent while the reader is off arrives when they return`() = runBlocking {
        net.down += sharedDefault
        announceDisjointInboxes()

        net.offline += bob
        alice.startChatAndSend(bob, "while you were out")
        net.pump()
        assertEquals(emptyList(), bob.receivedTexts())

        net.offline -= bob
        net.pump()
        assertEquals(listOf("while you were out"), bob.receivedTexts())
    }

    @Test
    fun `every relay that delivers a wrap is recorded, first arrival first`() = runBlocking {
        announceDisjointInboxes()
        alice.startChatAndSend(bob, "hello bob")
        net.pump()
        val wrap = net.relay(sharedDefault).values.single { it.kind == 1059 && it.tags.any { t -> t[0] == "p" && t[1] == bob.publicKey } }

        // The same wrap, found later on the relay bob reads as his inbox.
        net.publish(r2, wrap)
        net.pump()

        assertEquals(listOf(sharedDefault, RelayNetwork.normalize(r2)), bob.arrivalRelays(wrap.id))
        assertEquals(listOf("hello bob"), bob.receivedTexts(), "a second arrival is not a second line")
    }
}
