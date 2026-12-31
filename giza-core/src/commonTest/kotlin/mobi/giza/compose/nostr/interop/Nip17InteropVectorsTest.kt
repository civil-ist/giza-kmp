package mobi.giza.compose.nostr.interop

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Gift wraps other clients made, opened along giza's inbound path ([openAsGiza]): nostr-tools'
 * NIP-17 (and NIP-17's own example, which nostr-tools reopened), Quartz's NIP17Factory as Amethyst
 * sends, and the example in NIP-59. Each has to come out as its author wrote it -- same author,
 * text, recipients, reply, subject, file -- with the rumor id the other client would cite, and in
 * the room the conversation's members derive.
 *
 * The vectors and where each came from: src/commonTest/vectors/README.md.
 */
class Nip17InteropVectorsTest {

    private val nostrTools = Nip17Golden(InteropVectors.nip17NostrTools)
    private val quartz = Nip17Golden(InteropVectors.nip17QuartzReadByNostrTools)

    /** The room every member derives: the author and everyone the rumor tags. */
    private fun roomOf(expect: JsonObject): String {
        val tagged = (expect["recipients"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        return ChatRoom.deriveChatRoomId((tagged + expect.str("pubkey")).toSet())
    }

    @Test
    fun `the fixture keys are the ones the goldens were made with`() {
        for (golden in listOf(nostrTools, quartz)) {
            for ((who, publicKey) in golden.users) {
                assertEquals(publicKey, Nip17Golden.keyPair(who).pubKey.toHexKey(), "$who in ${golden.source}")
            }
        }
    }

    @Test
    fun `giza reads nostr-tools wraps as nostr-tools wrote them`() = runTest {
        val read = mutableListOf<String>()
        val mismatches = mutableListOf<String>()
        for (case in nostrTools.cases) {
            val name = case.str("name")
            if (name == "impersonation") continue
            val expect = case.getValue("expect").jsonObject
            val opened = openAsGiza(case.getValue("wrap").toString(), nostrTools.recipient(case))
            if (opened == null) {
                mismatches += "$name: giza did not open it"
                continue
            }
            mismatches += diff(name, opened.payload.readAs(expect), expect)
            if (opened.payload.chatRoomId != roomOf(expect)) mismatches += "$name: filed in ${opened.payload.chatRoomId}, not ${roomOf(expect)}"
            read += name
        }
        assertEquals(emptyList(), mismatches)
        assertEquals(
            listOf("text", "reply_with_subject", "reply_sender_copy", "group_to_bob", "group_to_carol", "reaction_in_group", "file", "nip17_spec_example"),
            read,
        )
    }

    /** The other Kotlin client: Amethyst's wraps, read as nostr-tools read them. */
    @Test
    fun `giza reads Quartz wraps as nostr-tools read them`() = runTest {
        val mismatches = mutableListOf<String>()
        for (case in quartz.cases) {
            val name = case.str("name")
            val expect = case.getValue("nostr_tools").jsonObject
            val opened = openAsGiza(case.getValue("wrap").toString(), quartz.recipient(case))
            if (opened == null) {
                mismatches += "$name: giza did not open it"
                continue
            }
            mismatches += diff(name, opened.payload.readAs(expect), expect)
        }
        assertEquals(emptyList(), mismatches)
        assertEquals(8, quartz.cases.size)
    }

    /**
     * A NIP-17 group is one rumor tagging every member, wrapped once each, so every member files it
     * in the same room. nostr-tools 2.26.1 writes one rumor per recipient instead, each tagging only
     * that recipient -- and its sender copy tags only the sender. Giza files what it is given: each
     * copy lands in a two-person room, and the sender's copy in their notes to self.
     */
    @Test
    fun `rooms follow the rumor's tags, Quartz's group stays one room and nostr-tools' does not`() = runTest {
        val alice = nostrTools.users.getValue("alice")
        val bob = nostrTools.users.getValue("bob")
        val carol = nostrTools.users.getValue("carol")

        suspend fun room(golden: Nip17Golden, name: String): String {
            val case = golden.case(name)
            return assertNotNull(openAsGiza(case.getValue("wrap").toString(), golden.recipient(case)), name).payload.chatRoomId
        }

        val quartzGroup = ChatRoom.deriveChatRoomId(setOf(alice, bob, carol))
        assertEquals(quartzGroup, room(quartz, "group_to_bob"))
        assertEquals(quartzGroup, room(quartz, "group_to_carol"))
        assertEquals(ChatRoom.deriveChatRoomId(setOf(alice, bob)), room(quartz, "text_sender_copy"), "Quartz's sender copy is the conversation's")

        assertEquals(ChatRoom.deriveChatRoomId(setOf(alice, bob)), room(nostrTools, "group_to_bob"))
        assertEquals(ChatRoom.deriveChatRoomId(setOf(alice, carol)), room(nostrTools, "group_to_carol"))
        assertEquals(ChatRoom.deriveChatRoomId(setOf(alice)), room(nostrTools, "reply_sender_copy"), "nostr-tools' sender copy tags only the sender")
    }

    /**
     * Mallory seals a rumor that names alice as its author. NIP-17 says to check the rumor's pubkey
     * against the seal's; nostr-tools refuses the message. Quartz's unseal replaces the rumor's
     * pubkey with the seal's before giza sees it, so giza files it as Mallory's: the claimed author
     * never shows, and it cannot reach the room alice shares with bob.
     */
    @Test
    fun `a rumor claiming another author is filed as the seal's signer`() = runTest {
        val case = nostrTools.case("impersonation")
        val expect = case.getValue("expect").jsonObject
        val opened = assertNotNull(openAsGiza(case.getValue("wrap").toString(), nostrTools.recipient(case)))

        assertEquals(expect.str("seal_pubkey"), opened.seal.publicKey)
        assertEquals(expect.str("seal_pubkey"), opened.payload.publicKey)
        assertNotEquals(expect.str("claimed_pubkey"), opened.payload.publicKey)
        assertNotEquals(
            ChatRoom.deriveChatRoomId(setOf(nostrTools.users.getValue("alice"), nostrTools.users.getValue("bob"))),
            opened.payload.chatRoomId,
        )
    }

    @Test
    fun `a wrap opens only for its recipient`() = runTest {
        for (case in nostrTools.cases.filter { "recipient_sk" !in it }) {
            val wrap = case.getValue("wrap").toString()
            val others = Nip17Golden.SECRET_KEYS.keys - case.str("recipient")
            for (other in others) {
                assertNull(openAsGiza(wrap, Nip17Golden.keyPair(other)), "${case.str("name")} opened for $other")
                // Past the address check too: the key itself cannot open it.
                val message = assertNotNull(NostrEvent.fromEvent(Event.fromJson(wrap))?.toGiftWrapMessageWithReceiverPTag())
                    .copy(receiverPublicKey = Nip17Golden.keyPair(other).pubKey.toHexKey())
                assertNull(message.decryptGiftWrapSeal(Nip17Golden.keyPair(other)), "${case.str("name")} unwrapped by $other")
            }
        }
    }

    /** NIP-59's worked example: keys, rumor, seal and wrap, every layer checked. */
    @Test
    fun `the NIP-59 example opens layer by layer`() = runTest {
        val example = vectorJson(InteropVectors.nip59SpecExample)
        val rumor = example.getValue("rumor").jsonObject
        val seal = example.getValue("seal").jsonObject
        val wrap = example.getValue("wrap").jsonObject
        val recipient = KeyPair(example.hex("recipient_sk"))

        assertEquals(wrap.str("pubkey"), KeyPair(example.hex("wrapper_sk")).pubKey.toHexKey())
        assertEquals(rumor.str("pubkey"), KeyPair(example.hex("author_sk")).pubKey.toHexKey())

        val opened = assertNotNull(openAsGiza(wrap.toString(), recipient))
        assertEquals(wrap.str("id"), opened.message.id)

        assertEquals(seal.str("id"), opened.seal.id)
        assertEquals(seal.str("pubkey"), opened.seal.publicKey)
        assertEquals(seal.str("sig"), opened.seal.signature)
        assertEquals(seal.str("content"), opened.seal.content)

        assertEquals(rumor.str("id"), opened.payload.rumorEventId())
        assertEquals(rumor.str("pubkey"), opened.payload.publicKey)
        assertEquals(rumor.str("content"), opened.payload.content)
        assertEquals(rumor.getValue("kind").jsonPrimitive.content.toInt(), opened.payload.kind)
        assertEquals(rumor.getValue("created_at").jsonPrimitive.content.toLong(), opened.payload.createdAt.epochSeconds)
        assertEquals(ChatRoom.deriveChatRoomId(setOf(rumor.str("pubkey"))), opened.payload.chatRoomId)
    }

    /** A wrap altered after signing fails the relay check, before anything is decrypted. */
    @Test
    fun `a wrap changed after signing is refused`() = runTest {
        val case = nostrTools.case("text")
        val wrap = case.getValue("wrap").jsonObject
        val createdAt = wrap.getValue("created_at").jsonPrimitive.content.toLong()
        val altered = JsonObject(wrap + ("created_at" to JsonPrimitive(createdAt + 1)))

        assertNotNull(openAsGiza(wrap.toString(), nostrTools.recipient(case)))
        assertNull(openAsGiza(altered.toString(), nostrTools.recipient(case)))
    }

    @Test
    fun `the vectors carry no expiration, so nothing here is disappearing`() = runTest {
        for (golden in listOf(nostrTools, quartz)) {
            for (case in golden.cases) {
                val opened = openAsGiza(case.getValue("wrap").toString(), golden.recipient(case)) ?: continue
                assertNull(opened.message.expiresAt, case.str("name"))
                assertNull(opened.payload.expiresAt, case.str("name"))
            }
        }
    }
}
