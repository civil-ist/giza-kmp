package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.nostr.DeliveryStatus

/**
 * docs/delivery-receipts.md, Phase 3: a peer's message that cites one of ours confirms they have it
 * (D4), and in a group the message is delivered only once everyone has (D5).
 */
class DeliveryEvidenceJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val userKeys = KeyPair()
    private val aliceKeys = KeyPair()
    private val user = userKeys.pubKey.toHexKey()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = KeyPair().pubKey.toHexKey()
    private val relay = "wss://relay.example"

    private val chats = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
    private val nostr = DatabaseNostrRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
    private val marmot = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    private suspend fun nip17Room(vararg members: String): LocalChatRoom {
        seedProfile(user)
        members.forEach { seedProfile(it) }
        return assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, members.toList()))
    }

    private suspend fun sendNip17(room: LocalChatRoom, text: String = "hello"): LocalChatMessage {
        chats.sendChatMessage(text = text, localChatRoom = room)
        val payload = db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single()
        chats.sealGiftWrapPayload(payload, NostrSignerSync(userKeys))
        return line(room.chatRoom.id)
    }

    private suspend fun line(chatRoomId: String): LocalChatMessage =
        db.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId).single { it.chatMessage.isUserMessage }

    private suspend fun answer(chatRoomId: String, eventId: String, status: String) {
        line(chatRoomId).broadcastNostrEventRequests.filter { it.nostrEventId == eventId }.forEach {
            nostr.broadcastProcessed(it, status, reason = null)
        }
    }

    private fun LocalChatMessage.wrapFor(publicKey: String): String =
        assertNotNull(recipients.single { it.recipientPublicKey == publicKey }.wrapNostrEventId)

    /** A kind 14 from alice to [to], as her client would wrap it for the user. */
    private fun wrapFromAlice(to: List<String>, tags: List<Array<String>>, content: String = "got it", kind: Int = 14): NostrEvent {
        val createdAt = TimeUtils.now()
        val rumor = RumorAssembler.assembleRumor(
            alice,
            EventTemplate(createdAt, kind, (to.map { arrayOf("p", it) } + tags).toTypedArray(), content),
        )
        val signer = NostrSignerSync(aliceKeys)
        val seal = signer.signNormal<SealEvent>(
            createdAt = createdAt - 100,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = signer.nip44Encrypt(plaintext = rumor.toJson(), toPublicKey = user),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = user, createdAt = createdAt - 200)
        return NostrEvent(
            id = wrap.id, pubKey = wrap.pubKey, kind = wrap.kind, tags = wrap.tags,
            content = wrap.content, sig = wrap.sig, createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )
    }

    private suspend fun receive(wrap: NostrEvent) =
        db.nostrDao().storeNostrEvent(nostrEvent = wrap, relayURL = relay, synchronizationRelayURLs = listOf(relay), level = 0, activeKeyPair = userKeys)

    // -- What counts as a citation -----------------------------------------------------------

    @Test
    fun `e and q tags are citations, lowercased, and anything malformed is not`() {
        val id = "Ab".repeat(32)
        val other = "cd".repeat(32)
        val cited = DeliveryEvidence.referencedIds(
            arrayOf(
                arrayOf("e", id, "", "root"),
                arrayOf("q", other),
                arrayOf("p", "ef".repeat(32)),
                arrayOf("e", "not-hex"),
                arrayOf("e"),
                arrayOf("e", "12".repeat(31)),
            )
        )
        assertEquals(setOf(id.lowercase(), other), cited)
    }

    // -- NIP-17, through the real receive path -----------------------------------------------

    @Test
    fun `a reply from alice citing a message confirms her, and a one to one message is delivered`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val messageId = assertNotNull(sent.chatMessage.giftWrapPayloadId)

        receive(wrapFromAlice(to = listOf(user), tags = listOf(arrayOf("q", messageId))))

        val after = line(room.chatRoom.id)
        val recipient = after.recipients.single()
        assertNotNull(recipient.confirmedAt, "alice's citation did not confirm her")
        assertEquals(14, recipient.confirmedByKind)
        assertEquals(DeliveryStatus.Delivered, after.deliveryStatus)
    }

    @Test
    fun `a confirmation settles a message that looked refused`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        answer(room.chatRoom.id, sent.wrapFor(alice), BroadcastStatus.REJECTED)
        assertEquals(DeliveryStatus.NotSent, line(room.chatRoom.id).deliveryStatus)

        receive(wrapFromAlice(to = listOf(user), tags = listOf(arrayOf("e", assertNotNull(sent.chatMessage.giftWrapPayloadId)))))

        assertEquals(DeliveryStatus.Delivered, line(room.chatRoom.id).deliveryStatus)
    }

    @Test
    fun `a message from alice that cites nothing confirms nothing`(): Unit = runBlocking {
        val room = nip17Room(alice)
        sendNip17(room)

        receive(wrapFromAlice(to = listOf(user), tags = emptyList()))

        assertNull(line(room.chatRoom.id).recipients.single().confirmedAt)
    }

    // -- Groups ------------------------------------------------------------------------------

    @Test
    fun `in a group, delivered only once everyone is confirmed`(): Unit = runBlocking {
        val room = nip17Room(alice, bob)
        val sent = sendNip17(room)
        val messageId = assertNotNull(sent.chatMessage.giftWrapPayloadId)

        DeliveryEvidence.record(db, room.chatRoom.id, alice, arrayOf(arrayOf("e", messageId)), "aa".repeat(32), 14)
        assertEquals(DeliveryStatus.Sending, line(room.chatRoom.id).deliveryStatus, "bob's copy has not reached a relay")

        answer(room.chatRoom.id, sent.wrapFor(bob), BroadcastStatus.PUBLISHED)
        assertEquals(DeliveryStatus.Sent(1, 2), line(room.chatRoom.id).deliveryStatus)

        DeliveryEvidence.record(db, room.chatRoom.id, bob, arrayOf(arrayOf("e", messageId)), "bb".repeat(32), 7)
        assertEquals(DeliveryStatus.Delivered, line(room.chatRoom.id).deliveryStatus)
    }

    // -- What confirms nothing ---------------------------------------------------------------

    @Test
    fun `the sender citing their own message, another room, an unknown id or another kind confirms nothing`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val messageId = assertNotNull(sent.chatMessage.giftWrapPayloadId)
        val cites = arrayOf(arrayOf("e", messageId))

        assertEquals(0, DeliveryEvidence.record(db, room.chatRoom.id, user, cites, "01".repeat(32), 14), "the sender confirmed themself")
        assertEquals(0, DeliveryEvidence.record(db, "9".repeat(64), alice, cites, "02".repeat(32), 14), "a citation in another room counted")
        assertEquals(0, DeliveryEvidence.record(db, room.chatRoom.id, alice, arrayOf(arrayOf("e", "03".repeat(32))), "04".repeat(32), 14))
        assertEquals(0, DeliveryEvidence.record(db, room.chatRoom.id, alice, cites, "05".repeat(32), 1059), "a protocol kind counted")
        assertEquals(0, DeliveryEvidence.record(db, room.chatRoom.id, bob, cites, "06".repeat(32), 14), "someone it was not for was confirmed")
        assertNull(line(room.chatRoom.id).recipients.single().confirmedAt)
    }

    @Test
    fun `the first evidence is kept, and deleting the message deletes its confirmations`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val cites = arrayOf(arrayOf("e", assertNotNull(sent.chatMessage.giftWrapPayloadId)))

        assertEquals(1, DeliveryEvidence.record(db, room.chatRoom.id, alice, cites, "0a".repeat(32), 14))
        assertEquals(0, DeliveryEvidence.record(db, room.chatRoom.id, alice, cites, "0b".repeat(32), 7))
        assertEquals("0a".repeat(32), line(room.chatRoom.id).recipients.single().confirmedByEventId)

        db.useWriterConnection { connection ->
            connection.usePrepared("DELETE FROM ChatMessage WHERE id = ?") { statement ->
                statement.bindLong(1, sent.chatMessage.id)
                statement.step()
            }
        }
        assertTrue(db.chatMessageRecipientDao().getByChatMessageId(sent.chatMessage.id).isEmpty())
    }

    // -- Marmot, through the real receive path -----------------------------------------------

    private val amethyst = MarmotStandIn()

    /** A two-member group with the stand-in, and the root message this device sent into it. */
    private suspend fun marmotRootSent(): Pair<String, String> {
        MarmotStandIn.seedProfile(db, user, "us")
        val roomId = amethyst.inviteApp(db, marmot, userKeys, amethyst.createGroup("evidence"))
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        chats.sendChatMessage(text = "root", localChatRoom = room)
        val rootId = assertNotNull(line(roomId).chatMessage.marmotInnerEventId)
        marmot.encryptAndSendMarmotInnerEvent(assertNotNull(db.marmotInnerEventDao().getById(rootId)), NostrSignerSync(userKeys))
        return roomId to rootId
    }

    private suspend fun fromAmethyst(roomId: String, kind: Int, content: String, tags: Array<Array<String>>) =
        MarmotStandIn.storeInApp(
            db,
            userKeys,
            amethyst.outbound.buildAppEvent(
                roomId,
                MarmotAppEvent.build(pubKey = amethyst.hex, kind = kind, content = content, createdAt = TimeUtils.now(), tags = tags),
            ).signedEvent,
            relay,
        )

    private suspend fun root(roomId: String, rootId: String) =
        db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single { it.chatMessage.marmotInnerEventId == rootId }

    @Test
    fun `a member's thread reply in a marmot group confirms the root`(): Unit = runBlocking {
        val (roomId, rootId) = marmotRootSent()

        fromAmethyst(roomId, ChatEvent.KIND, "in the thread", arrayOf(arrayOf("e", rootId, "", "root")))

        val root = root(roomId, rootId)
        assertNotNull(root.recipients.single().confirmedAt, "the member's thread reply did not confirm the root")
        assertEquals(DeliveryStatus.Delivered, root.deliveryStatus)
    }

    // -- Phase 4: reactions ------------------------------------------------------------------

    /** The shape MDK sends: kind 7, the emoji as content, one `e` tag naming the inner id. */
    @Test
    fun `a white noise member's reaction confirms the message and writes no line`(): Unit = runBlocking {
        val (roomId, rootId) = marmotRootSent()
        val linesBefore = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).size

        fromAmethyst(roomId, 7, "\uD83D\uDC4D", arrayOf(arrayOf("e", rootId)))

        val lines = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        assertEquals(linesBefore, lines.size, "the reaction became a line: ${lines.map { it.chatMessage.messageType }}")
        val root = root(roomId, rootId)
        assertEquals(7, root.recipients.single().confirmedByKind)
        assertEquals(DeliveryStatus.Delivered, root.deliveryStatus)
    }

    @Test
    fun `a nip17 reaction from alice confirms the message`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)

        receive(wrapFromAlice(to = listOf(user), tags = listOf(arrayOf("e", assertNotNull(sent.chatMessage.giftWrapPayloadId))), content = "+", kind = 7))

        val after = line(room.chatRoom.id)
        assertEquals(7, after.recipients.single().confirmedByKind)
        assertEquals(DeliveryStatus.Delivered, after.deliveryStatus)
        assertEquals(1, db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).size, "the reaction became a line")
    }

    @Test
    fun `referencedIds and DeliveryEvidence record bound oversized tag lists without overflowing SQLite bind limits`(): Unit = runBlocking {
        val (roomId, rootId) = marmotRootSent()
        val extraTags = (1..600).map { n -> arrayOf("e", "%064x".format(n)) }
        val allTags = (listOf(arrayOf("e", rootId)) + extraTags).toTypedArray()

        val bounded = DeliveryEvidence.referencedIds(allTags)
        assertEquals(DeliveryEvidence.MAX_REFERENCED_IDS, bounded.size)
        assertTrue(rootId in bounded)

        fromAmethyst(roomId, mobi.giza.compose.nostr.DeliveryReceipt.KIND, "", allTags)

        val root = root(roomId, rootId)
        assertNotNull(root.recipients.single().confirmedAt)
        assertEquals(mobi.giza.compose.nostr.DeliveryReceipt.KIND, root.recipients.single().confirmedByKind)
        assertEquals(DeliveryStatus.Delivered, root.deliveryStatus)
    }
}
