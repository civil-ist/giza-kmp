package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.Relays
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A NIP-17 room of five, each member receiving on a relay no other member announces (their kind
 * 10050). NIP-17 sends each member's wrap to that member's relays; giza adds the default DM relays
 * to every wrap (DmRelayRouting.unionWithDefaults), which are then the only relays the members
 * share.
 *
 * The real send path -- `sendChatMessage`, then `sealGiftWrapPayload` -- on the sender's device,
 * then each wrap delivered to its member's own device through `storeNostrEvent`, arriving on that
 * member's relay.
 */
class Nip17DistinctRelaysJvmTest {

    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private class Member(val name: String) {
        val keys = KeyPair()
        val publicKey: String = keys.pubKey.toHexKey()

        /** The one relay this member announces, normalized as the queue stores it. */
        val inbox = "wss://$name.inbox.example/"
    }

    private val sender = Member("sender")
    private val others = listOf("alice", "bob", "carol", "dave").map(::Member)
    private val everyone = listOf(sender) + others
    private val defaults: Set<String> = Relays.DefaultDMRelayList.map { it.url }.toSet()

    private fun database() = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

    private val senderDb = database()
    private val chats = DatabaseChatRepository(database = senderDb, scope = CoroutineScope(Dispatchers.Unconfined))

    /** [member]'s signed kind 10050, as a relay hands it to [db]. */
    private suspend fun announce(db: GizaDatabase, member: Member) {
        val event = NostrSignerSync(member.keys).signNormal<Event>(
            createdAt = 1_767_225_600L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", member.inbox)),
            content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id, pubKey = event.pubKey, kind = event.kind, tags = event.tags,
                content = event.content, sig = event.sig, createdAt = Instant.fromEpochSeconds(event.createdAt),
            )
        )
    }

    private suspend fun seedProfile(db: GizaDatabase, publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    /** The room on the sender's device, every member's relay list known there, and [text] sealed. */
    private suspend fun sendToTheRoom(text: String): Pair<LocalChatRoom, LocalChatMessage> {
        everyone.forEach {
            seedProfile(senderDb, it.publicKey)
            announce(senderDb, it)
        }
        val room = assertNotNull(senderDb.nostrNip17Dao().createNip17ChatRoom(sender.publicKey, others.map { it.publicKey }))
        chats.sendChatMessage(text = text, localChatRoom = room)
        val payload = senderDb.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single()
        chats.sealGiftWrapPayload(payload, NostrSignerSync(sender.keys))
        val line = senderDb.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single { it.chatMessage.isUserMessage }
        return room to line
    }

    /** Each wrap the message left as, by whom it is for: every member's, and the sender's own copy. */
    private suspend fun wrapsByMember(line: LocalChatMessage): Map<Member, String> {
        val forOthers = others.associateWith { member ->
            assertNotNull(line.recipients.single { it.recipientPublicKey == member.publicKey }.wrapNostrEventId, member.name)
        }
        val selfCopy = line.broadcastNostrEventRequests.map { it.nostrEventId }.distinct()
            .single { id -> forOthers.values.none { it == id } }
        return forOthers + (sender to selfCopy)
    }

    @Test
    fun `each member's wrap goes to their own relay and the defaults, never another member's`() = runBlocking {
        val (_, line) = sendToTheRoom("hello, five relays")
        val wraps = wrapsByMember(line)
        assertEquals(5, wraps.values.toSet().size, "one wrap for each member, the sender's copy included")

        for ((member, wrapId) in wraps) {
            val queued = line.broadcastNostrEventRequests.filter { it.nostrEventId == wrapId }.map { it.relayURL }.toSet()
            assertEquals(defaults + member.inbox, queued, "${member.name}'s wrap")
        }

        // Nothing addressed to one member reaches a relay only another announced.
        val inboxes = everyone.map { it.inbox }.toSet()
        for ((member, wrapId) in wraps) {
            val strays = line.broadcastNostrEventRequests.filter { it.nostrEventId == wrapId }.map { it.relayURL }.toSet() intersect (inboxes - member.inbox)
            assertTrue(strays.isEmpty(), "${member.name}'s wrap queued to $strays")
        }
    }

    @Test
    fun `each member's wrap tags only that member`() = runBlocking {
        val (_, line) = sendToTheRoom("hello, five relays")
        for ((member, wrapId) in wrapsByMember(line)) {
            val wrap = assertNotNull(senderDb.nostrEventDao().getNostrEventById(wrapId))
            assertEquals(listOf(member.publicKey), wrap.tags.filter { it[0] == "p" }.map { it[1] }, member.name)
        }
    }

    private fun normalized(url: String) = if (url.endsWith("/")) url else "$url/"

    /**
     * Each member's device, receiving its wrap on its own relay -- the sender's other device takes
     * the sender's copy -- files the same room with all five in it. What it records as each member's
     * relay is somewhere that member reads: their own relay, a default DM relay (every wrap goes to
     * those, and the sender's room hints the first of them for everyone), or nothing. Never the relay
     * the message happened to arrive on, which is the receiver's inbox, not the author's.
     */
    @Test
    fun `every member's device files one room of five, with no member given another's relay`() = runBlocking {
        val (room, line) = sendToTheRoom("hello, five relays")
        val wraps = wrapsByMember(line)
        val wrapEvents = wraps.mapValues { (_, id) -> assertNotNull(senderDb.nostrEventDao().getNostrEventById(id)) }

        val wrongHints = mutableListOf<String>()
        for (receiver in everyone) {
            val device = database()
            device.nostrDao().storeNostrEvent(wrapEvents.getValue(receiver), receiver.inbox, listOf(receiver.inbox), 0, receiver.keys)

            assertNotNull(device.chatRoomDao().findChatRoomById(room.chatRoom.id), "${receiver.name}'s device filed another room")
            val participants = device.participantDao().findParticipantsByChatRoomId(room.chatRoom.id)
            assertEquals(everyone.map { it.publicKey }.toSet(), participants.map { it.participantPublicKey }.toSet(), receiver.name)
            assertEquals(
                listOf("hello, five relays"),
                device.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).map { it.content },
                receiver.name,
            )

            for (participant in participants) {
                val member = everyone.single { it.publicKey == participant.participantPublicKey }
                val hint = participant.relayHint?.let(::normalized) ?: continue
                if (hint != member.inbox && hint !in defaults) {
                    wrongHints += "on ${receiver.name}'s device, ${member.name} is recorded at $hint"
                }
            }
        }
        assertEquals(emptyList(), wrongHints)
    }

    /** A receiver that already holds the author's relay list records the author where they read. */
    @Test
    fun `a receiver that knows the sender's relay list records the sender there`() = runBlocking {
        val (room, line) = sendToTheRoom("hello, five relays")
        val alice = others.first()
        val aliceWrap = assertNotNull(senderDb.nostrEventDao().getNostrEventById(wrapsByMember(line).getValue(alice)))

        val device = database()
        announce(device, sender)
        device.nostrDao().storeNostrEvent(aliceWrap, alice.inbox, listOf(alice.inbox), 0, alice.keys)

        val recorded = device.participantDao().findParticipantsByChatRoomId(room.chatRoom.id)
            .single { it.participantPublicKey == sender.publicKey }.relayHint
        assertEquals(sender.inbox, recorded?.let(::normalized))
    }
}
