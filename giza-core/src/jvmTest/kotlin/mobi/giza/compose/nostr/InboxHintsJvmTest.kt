package mobi.giza.compose.nostr

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * docs/nip17-inbox-routing.md, Phase 4: a member's hint in a room is their inbox, never the
 * relay one of their wraps came in on, and it follows their inbox when that is found.
 */
class InboxHintsJvmTest {

    private val net = RelayNetwork()
    private val r1 = "wss://r1.example/"
    private val r2 = "wss://r2.example/"
    private val indexer = Relays.DefaultIndexerRelayList.first().url

    private val alice = net.device("alice")
    private val bob = net.device("bob")

    @AfterTest
    fun close() = runBlocking { net.closeAll() }

    private suspend fun RelayNetwork.Device.hintFor(who: RelayNetwork.Device): String? =
        db.participantDao().findParticipantByPublicKey(who.publicKey).single().relayHint

    @Test
    fun `hints are inboxes, set when the room is made and corrected when an inbox is found`() = runBlocking {
        alice.announceInbox(listOf(r1), on = listOf(indexer))
        bob.announceInbox(listOf(r2), on = listOf(indexer))
        alice.knows(bob)
        bob.knows(alice)

        // Alice has not asked where bob reads: her room hints him at the default DM relay -- where
        // every wrap goes anyway -- and herself at her inbox.
        val room = assertNotNull(alice.db.nostrNip17Dao().createNip17ChatRoom(alice.publicKey, listOf(bob.publicKey)))
        assertEquals(r1, alice.hintFor(alice))
        assertEquals(Relays.DefaultDMRelayList.first().url, alice.hintFor(bob))

        alice.chat.sendChatMessage(text = "hello bob", localChatRoom = room)
        net.pump()

        // Bob's room, made from a wrap that came in on the shared default: alice is hinted at her
        // inbox once bob has found it, never at the relay the wrap arrived on.
        assertEquals(listOf("hello bob"), bob.receivedTexts())
        assertEquals(r1, bob.hintFor(alice))
        assertEquals(r2, bob.hintFor(bob))
        // And alice, having had bob's inbox arrive through redelivery's discovery, hints him there.
        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        net.pump()
        assertEquals(r2, alice.hintFor(bob))
    }

    @Test
    fun `the p tags sent carry the hints`() = runBlocking {
        alice.announceInbox(listOf(r1), on = listOf(indexer))
        bob.announceInbox(listOf(r2), on = listOf(indexer))
        alice.knows(bob)
        bob.knows(alice)
        DirectMessagePeerSync.queue(alice.nostr, bob.publicKey)
        net.pump()

        val room = assertNotNull(alice.db.nostrNip17Dao().createNip17ChatRoom(alice.publicKey, listOf(bob.publicKey)))
        alice.chat.sendChatMessage(text = "hinted", localChatRoom = room)
        net.pump()

        val received = bob.db.giftWrapPayloadDao().getByKinds(listOf(14)).single { it.content == "hinted" }
        val bobTag = received.tags.single { it.size >= 2 && it[0] == "p" && it[1] == bob.publicKey }
        assertEquals(r2, bobTag.getOrNull(2), "the p tag for bob does not hint his inbox: ${bobTag.toList()}")
    }
}
