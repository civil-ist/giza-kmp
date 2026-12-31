package mobi.giza.compose.nostr.interop

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The interop vectors through the real inbox: [mobi.giza.compose.database.dao.NostrDao.storeNostrEvent]
 * into an in-memory database, as a wrap from a relay arrives. The commonTest suites check the
 * opening on every target; this checks what is filed -- the room, its members and name, the rows
 * -- which needs Room, and so the JVM.
 */
class Nip17InteropIngestJvmTest {

    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private val relay = "wss://relay.example"
    private val nostrTools = Nip17Golden(InteropVectors.nip17NostrTools)
    private val quartz = Nip17Golden(InteropVectors.nip17QuartzReadByNostrTools)

    private fun pubKey(who: String) = Nip17Golden.keyPair(who).pubKey.toHexKey()

    /** One device: its own database, receiving as [who]. */
    private inner class Device(who: String) {
        val keys: KeyPair = Nip17Golden.keyPair(who)
        val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

        suspend fun receive(wrapJson: String) {
            val event = assertNotNull(NostrEvent.fromEvent(Event.fromJson(wrapJson)), "a wrap the relay check passes")
            db.nostrDao().storeNostrEvent(event, relay, listOf(relay), 0, keys)
        }

        suspend fun receive(golden: Nip17Golden, name: String) = receive(golden.case(name).getValue("wrap").toString())

        suspend fun members(room: String) = db.participantDao().findParticipantsByChatRoomId(room).map { it.participantPublicKey }.toSet()

        suspend fun texts(room: String) =
            db.giftWrapPayloadDao().getByChatRoomAndKinds(room, listOf(ChatMessageEvent.KIND, 15)).map { it.content }.toSet()
    }

    @Test
    fun `a nostr-tools conversation is filed in one room with its subject`() = runTest {
        val bob = Device("bob")
        bob.receive(nostrTools, "text")
        bob.receive(nostrTools, "reply_with_subject")
        bob.receive(nostrTools, "file")

        val room = ChatRoom.deriveChatRoomId(setOf(pubKey("alice"), pubKey("bob")))
        val filed = assertNotNull(bob.db.chatRoomDao().findChatRoomById(room), "the room alice and bob share")
        assertEquals(setOf(pubKey("alice"), pubKey("bob")), bob.members(room))
        assertEquals("Pizza night", filed.chatRoom.subject)
        assertEquals(
            setOf(
                "hello bob, from nostr-tools",
                "nostr-tools replies",
                "https://blossom.example/" + "ab".repeat(32),
            ),
            bob.texts(room),
        )
    }

    @Test
    fun `NIP-17's own example is filed for its receiver`() = runTest {
        val case = nostrTools.case("nip17_spec_example")
        val receiver = nostrTools.recipient(case)
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        db.nostrDao().storeNostrEvent(assertNotNull(NostrEvent.fromEvent(Event.fromJson(case.getValue("wrap").toString()))), relay, listOf(relay), 0, receiver)

        val expect = case.getValue("expect").jsonObject
        val room = ChatRoom.deriveChatRoomId(setOf(expect.str("pubkey"), receiver.pubKey.toHexKey()))
        assertEquals(listOf("Hola, que tal?"), db.giftWrapPayloadDao().getByChatRoomAndKinds(room, listOf(ChatMessageEvent.KIND)).map { it.content })
    }

    /** Amethyst's group: one rumor tagging bob and carol, so both devices file the same room. */
    @Test
    fun `a Quartz group lands in the same room on each member's device`() = runTest {
        val bob = Device("bob")
        val carol = Device("carol")
        bob.receive(quartz, "group_to_bob")
        carol.receive(quartz, "group_to_carol")

        val room = ChatRoom.deriveChatRoomId(setOf(pubKey("alice"), pubKey("bob"), pubKey("carol")))
        for (device in listOf(bob, carol)) {
            assertEquals(setOf(pubKey("alice"), pubKey("bob"), pubKey("carol")), device.members(room))
            assertEquals(setOf("group hello from quartz"), device.texts(room))
        }
    }

    /**
     * NostrDao refuses a payload whose author is not the seal's, but Quartz has already made them
     * equal by the time it looks (Rumor.mergeWith), so the forged rumor is filed -- as Mallory's,
     * in the room Mallory shares with bob, never as alice's.
     */
    @Test
    fun `a rumor claiming alice as its author is filed as Mallory's`() = runTest {
        val bob = Device("bob")
        bob.receive(nostrTools, "impersonation")

        val alicesRoom = ChatRoom.deriveChatRoomId(setOf(pubKey("alice"), pubKey("bob")))
        assertEquals(null, bob.db.chatRoomDao().findChatRoomById(alicesRoom))
        val filed = bob.db.giftWrapPayloadDao().getAllGiftWrapUnsigned()
        assertEquals(listOf(pubKey("mallory")), filed.map { it.publicKey })
    }

    /**
     * Mallory sends bob a message, then a second seal claiming the first's id -- the key bob's
     * device filed it under -- signed over that id. The first message must stay as it was sent.
     */
    @Test
    fun `a seal claiming an earlier message's id does not rewrite it`() = runTest {
        val bob = Device("bob")
        val mallory = Nip17Golden.keyPair("mallory")
        val first = seal(mallory, to = bob.keys, text = "see you at 8", createdAt = T0)
        bob.receive(wrap(first, bob.keys))

        val second = seal(mallory, to = bob.keys, text = "see you at 6", createdAt = T0 + 60)
        val claimingFirst = SealEvent(
            id = first.id,
            pubKey = second.pubKey,
            createdAt = second.createdAt,
            tags = second.tags,
            content = second.content,
            sig = Nip01Crypto.sign(first.id.hexToByteArray(), mallory.privKey!!).toHexKey(),
        )
        runCatching { bob.receive(wrap(claimingFirst, bob.keys)) }

        assertEquals("see you at 8", bob.db.giftWrapPayloadDao().getById(first.id)?.content)
    }

    private fun seal(author: KeyPair, to: KeyPair, text: String, createdAt: Long): SealEvent {
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = author.pubKey.toHexKey(),
            ev = EventTemplate(createdAt, ChatMessageEvent.KIND, arrayOf(arrayOf("p", to.pubKey.toHexKey())), text),
        )
        val signer = NostrSignerSync(author)
        return signer.signNormal(createdAt, SealEvent.KIND, emptyArray(), signer.nip44Encrypt(rumor.toJson(), to.pubKey.toHexKey()))
    }

    private fun wrap(seal: SealEvent, to: KeyPair): String =
        GiftWrapEvent.create(event = seal, recipientPubKey = to.pubKey.toHexKey(), createdAt = seal.createdAt).toJson()

    private companion object {
        const val T0 = 1_767_225_600L
    }
}
