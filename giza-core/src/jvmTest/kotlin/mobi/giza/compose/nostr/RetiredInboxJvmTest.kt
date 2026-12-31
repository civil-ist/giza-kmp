package mobi.giza.compose.nostr

import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * docs/nip17-inbox-routing.md, Phase 5: moving your inbox loses nothing sent under the old list.
 */
class RetiredInboxJvmTest {

    private val net = RelayNetwork()
    private val r2 = "wss://r2.example/"
    private val r3 = "wss://r3.example/"
    private val r4 = "wss://r4.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url
    private val sharedDefault = RelayNetwork.normalize(Relays.ephemeral.url)

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    private val now = Clock.System.now()

    @Test
    fun `a wrap sent to the inbox bob just left still reaches him`() = runBlocking {
        net.down += sharedDefault
        val old = bob.announceInbox(listOf(r2), on = listOf(indexer), createdAt = (now - 1.hours).epochSeconds)
        // Alice learned the old list and has not asked since.
        net.ingest(alice, old, indexer)
        bob.announceInbox(listOf(r3), on = emptyList(), createdAt = now.epochSeconds)
        alice.knows(bob)
        bob.knows(alice)

        val room = assertNotNull(alice.db.nostrNip17Dao().createNip17ChatRoom(alice.publicKey, listOf(bob.publicKey)))
        alice.chat.sendChatMessage(text = "to where you were", localChatRoom = room)
        net.pump()

        assertEquals(listOf("to where you were"), bob.receivedTexts())
    }

    @Test
    fun `a retired relay is read and never written to`() = runBlocking {
        bob.announceInbox(listOf(r2), on = emptyList(), createdAt = (now - 1.hours).epochSeconds)
        bob.announceInbox(listOf(r3), on = emptyList(), createdAt = now.epochSeconds)

        val read = (bob.chat.getDmRelaysForPublicKey(bob.publicKey) + bob.chat.getRetiredInboxRelays(bob.publicKey)).map { it.url }
        val sendTo = bob.chat.getDmRelaysForPublicKey(bob.publicKey).map { it.url }
        assertTrue(r2 in read && r3 in read)
        assertTrue(r2 !in sendTo && r3 in sendTo)
    }

    @Test
    fun `the grace runs from the list that dropped a relay, and ends`() = runBlocking {
        val first = NostrEvent.fromEvent(bob.announceInbox(listOf(r2), on = emptyList(), createdAt = (now - 20.days).epochSeconds))!!
        val second = NostrEvent.fromEvent(bob.announceInbox(listOf(r3), on = emptyList(), createdAt = (now - 2.days).epochSeconds))!!
        val third = NostrEvent.fromEvent(bob.announceInbox(listOf(r3, r4), on = emptyList(), createdAt = now.epochSeconds))!!
        val lists = listOf(first, second, third)

        // r2 was named twenty days ago, but the list that dropped it is two days old: still read.
        assertEquals(listOf(r2), RetiredInbox.relays(lists, bob.publicKey, now).map { it.url })
        // Six days on, the list that dropped r2 is past its grace.
        assertEquals(emptyList(), RetiredInbox.relays(lists, bob.publicKey, now + 6.days).map { it.url })
        // A relay the newest list still names is never "retired".
        assertTrue(RetiredInbox.relays(lists, bob.publicKey, now).none { it.url == r3 })
        // One list is nothing to retire from.
        assertEquals(emptyList(), RetiredInbox.relays(listOf(third), bob.publicKey, now))
    }
}
