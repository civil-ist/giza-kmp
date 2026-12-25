package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.nostr.DeliveryStatus

/**
 * docs/delivery-receipts.md, Phase 2: who a sent message was for is recorded as it leaves, and
 * the sender's own copy reaching a relay no longer shows it as sent (D2, D3).
 *
 * Real keys and the real send path: `sendChatMessage`, then sealing for NIP-17 or encrypting for
 * Marmot, then the queue's own `broadcastProcessed` for each relay's answer.
 */
class DeliveryRecipientsJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val userKeys = KeyPair()
    private val user = userKeys.pubKey.toHexKey()
    private val aliceKeys = KeyPair()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = KeyPair().pubKey.toHexKey()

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

    /** Sends [text] and seals it, as the notary would. */
    private suspend fun sendNip17(room: LocalChatRoom, text: String = "hello"): LocalChatMessage {
        chats.sendChatMessage(text = text, localChatRoom = room)
        val payload = db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single()
        chats.sealGiftWrapPayload(payload, NostrSignerSync(userKeys))
        return line(room.chatRoom.id)
    }

    private suspend fun line(chatRoomId: String): LocalChatMessage =
        db.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId).single { it.chatMessage.isUserMessage }

    /** Every relay's answer for [eventId]: the queue's own path, receipt and all. */
    private suspend fun answer(chatRoomId: String, eventId: String, status: String) {
        line(chatRoomId).broadcastNostrEventRequests.filter { it.nostrEventId == eventId }.forEach {
            nostr.broadcastProcessed(it, status, reason = null)
        }
    }

    private fun LocalChatMessage.wrapFor(publicKey: String): String =
        assertNotNull(recipients.single { it.recipientPublicKey == publicKey }.wrapNostrEventId)

    private fun LocalChatMessage.selfWrap(): String =
        broadcastNostrEventRequests.map { it.nostrEventId }.distinct()
            .single { id -> recipients.none { it.wrapNostrEventId == id } }

    // -- NIP-17 ------------------------------------------------------------------------------

    @Test
    fun `a nip17 message records each recipient with their own wrap, and never the sender`() = runBlocking {
        val room = nip17Room(alice, bob)
        val sent = sendNip17(room)

        assertEquals(setOf(alice, bob), sent.recipients.map { it.recipientPublicKey }.toSet())
        assertTrue(sent.recipients.none { it.recipientPublicKey == user }, "the sender was recorded as a recipient")
        assertEquals(2, sent.recipients.mapNotNull { it.wrapNostrEventId }.distinct().size)
        sent.recipients.forEach { recipient ->
            val wrap = assertNotNull(db.nostrEventDao().getNostrEventById(assertNotNull(recipient.wrapNostrEventId)))
            assertEquals(listOf(listOf("p", recipient.recipientPublicKey)), wrap.tags.filter { it[0] == "p" }.map { it.take(2) })
        }
        assertEquals(DeliveryStatus.Sending, sent.deliveryStatus)
    }

    @Test
    fun `only the sender's own copy accepted is still sending`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)

        answer(room.chatRoom.id, sent.selfWrap(), BroadcastStatus.PUBLISHED)

        val after = line(room.chatRoom.id)
        assertTrue(after.broadcastNostrEventReceipts.isNotEmpty(), "the self-copy's acceptance was not recorded")
        assertEquals(DeliveryStatus.Sending, after.deliveryStatus, "the sender's own copy counted as the message being sent")
    }

    @Test
    fun `refused for the recipient but accepted for the sender is not sent`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)

        answer(room.chatRoom.id, sent.selfWrap(), BroadcastStatus.PUBLISHED)
        answer(room.chatRoom.id, sent.wrapFor(alice), BroadcastStatus.REJECTED)

        assertEquals(DeliveryStatus.NotSent, line(room.chatRoom.id).deliveryStatus)
    }

    @Test
    fun `sent once every recipient's wrap is accepted`() = runBlocking {
        val room = nip17Room(alice, bob)
        val sent = sendNip17(room)

        answer(room.chatRoom.id, sent.wrapFor(alice), BroadcastStatus.PUBLISHED)
        assertEquals(DeliveryStatus.Sending, line(room.chatRoom.id).deliveryStatus)

        answer(room.chatRoom.id, sent.wrapFor(bob), BroadcastStatus.PUBLISHED)
        assertEquals(DeliveryStatus.Sent(0, 2), line(room.chatRoom.id).deliveryStatus)
    }

    // -- Marmot ------------------------------------------------------------------------------

    private val amethyst = MarmotStandIn()

    private suspend fun marmotRoom(): String {
        MarmotStandIn.seedProfile(db, user, "us")
        return amethyst.inviteApp(db, marmot, userKeys, amethyst.createGroup("delivery"))
    }

    private suspend fun sendMarmot(roomId: String, text: String = "hello", directTo: String? = null): LocalChatMessage {
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        chats.sendChatMessage(text = text, localChatRoom = room, directMessageRecipientPublicKey = directTo)
        val queued = assertNotNull(db.marmotInnerEventDao().getById(assertNotNull(line(roomId).chatMessage.marmotInnerEventId)))
        marmot.encryptAndSendMarmotInnerEvent(queued, NostrSignerSync(userKeys))
        return line(roomId)
    }

    @Test
    fun `a marmot message records the members of its epoch, and never the sender`() = runBlocking {
        val roomId = marmotRoom()
        val sent = sendMarmot(roomId)

        assertEquals(listOf(amethyst.hex), sent.recipients.map { it.recipientPublicKey })
        assertNull(sent.recipients.single().wrapNostrEventId, "a marmot recipient has no wrap of their own")
        assertNotNull(sent.chatMessage.marmotGroupEventId)
        assertEquals(DeliveryStatus.Sending, sent.deliveryStatus)

        answer(roomId, assertNotNull(sent.chatMessage.marmotGroupEventId), BroadcastStatus.PUBLISHED)
        assertEquals(DeliveryStatus.Sent(0, 1), line(roomId).deliveryStatus)
    }

    @Test
    fun `an in-group direct message records the one person it names`() = runBlocking {
        val roomId = marmotRoom()
        val sent = sendMarmot(roomId, directTo = amethyst.hex)

        assertEquals(listOf(amethyst.hex), sent.recipients.map { it.recipientPublicKey })
    }

    // -- Phase 5: sending again (D7) ---------------------------------------------------------

    private suspend fun announceDmRelays(keys: KeyPair, vararg relays: String) {
        val event = NostrSignerSync(keys).signNormal<Event>(
            createdAt = TimeUtils.now(),
            kind = DmRelayListEvent.KIND,
            tags = relays.map { arrayOf("relay", it) }.toTypedArray(),
            content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id, pubKey = event.pubKey, kind = event.kind, tags = event.tags,
                content = event.content, sig = event.sig, createdAt = Instant.fromEpochSeconds(event.createdAt),
            )
        )
    }

    @Test
    fun `sending again re-queues the same signed wraps, and nothing new is built`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val aliceWrap = sent.wrapFor(alice)
        answer(room.chatRoom.id, aliceWrap, BroadcastStatus.REJECTED)
        val eventsBefore = line(room.chatRoom.id).broadcastNostrEventRequests.map { it.nostrEventId }.toSet()

        val queued = chats.sendAgain(sent.chatMessage.id)

        val after = line(room.chatRoom.id)
        assertEquals(after.broadcastNostrEventRequests.count { it.nostrEventId == aliceWrap }, queued)
        assertTrue(after.broadcastNostrEventRequests.filter { it.nostrEventId == aliceWrap }.all { it.status == BroadcastStatus.PENDING })
        assertEquals(eventsBefore, after.broadcastNostrEventRequests.map { it.nostrEventId }.toSet(), "a new event was built")
        assertEquals(DeliveryStatus.Sending, after.deliveryStatus)
    }

    @Test
    fun `sending again re-queues failed-only attempts with the same signed events`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val aliceWrap = sent.wrapFor(alice)
        answer(room.chatRoom.id, aliceWrap, BroadcastStatus.FAILED)
        val refusedNip17 = line(room.chatRoom.id)
        assertEquals(DeliveryStatus.NotSent, refusedNip17.deliveryStatus)

        val queuedNip17 = chats.sendAgain(sent.chatMessage.id)
        val requeuedNip17 = line(room.chatRoom.id)
        assertEquals(requeuedNip17.broadcastNostrEventRequests.count { it.nostrEventId == aliceWrap }, queuedNip17)
        assertTrue(requeuedNip17.broadcastNostrEventRequests.filter { it.nostrEventId == aliceWrap }.all { it.status == BroadcastStatus.PENDING })
        assertEquals(DeliveryStatus.Sending, requeuedNip17.deliveryStatus)

        val groupRoomId = marmotRoom()
        val sentGroup = sendMarmot(groupRoomId)
        val groupEventId = assertNotNull(sentGroup.chatMessage.marmotGroupEventId)
        answer(groupRoomId, groupEventId, BroadcastStatus.FAILED)
        assertEquals(DeliveryStatus.NotSent, line(groupRoomId).deliveryStatus)

        val queuedGroup = chats.sendAgain(sentGroup.chatMessage.id)
        val requeuedGroup = line(groupRoomId)
        assertEquals(requeuedGroup.broadcastNostrEventRequests.size, queuedGroup)
        assertTrue(requeuedGroup.broadcastNostrEventRequests.all { it.nostrEventId == groupEventId && it.status == BroadcastStatus.PENDING })
        assertEquals(DeliveryStatus.Sending, requeuedGroup.deliveryStatus)
    }

    @Test
    fun `sending again goes to relays the recipient announced since, and only once`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        val aliceWrap = sent.wrapFor(alice)
        answer(room.chatRoom.id, aliceWrap, BroadcastStatus.REJECTED)
        announceDmRelays(aliceKeys, "wss://relay.alicerelay.com")

        chats.sendAgain(sent.chatMessage.id)
        val relays = line(room.chatRoom.id).broadcastNostrEventRequests.filter { it.nostrEventId == aliceWrap }.map { it.relayURL }
        assertTrue(relays.any { it.startsWith("wss://relay.alicerelay.com") }, "the newly announced relay was not tried: $relays")

        chats.sendAgain(sent.chatMessage.id)
        val again = line(room.chatRoom.id).broadcastNostrEventRequests.filter { it.nostrEventId == aliceWrap }.map { it.relayURL }
        assertEquals(relays.sorted(), again.sorted(), "a relay was queued twice")
    }

    @Test
    fun `nothing is sent again for a message no relay refused`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        answer(room.chatRoom.id, sent.wrapFor(alice), BroadcastStatus.PUBLISHED)

        assertEquals(0, chats.sendAgain(sent.chatMessage.id))
    }

    @Test
    fun `the info sheet's relay rows leave out the sender's own copy`() = runBlocking {
        val room = nip17Room(alice)
        val sent = sendNip17(room)
        answer(room.chatRoom.id, sent.selfWrap(), BroadcastStatus.PUBLISHED)
        answer(room.chatRoom.id, sent.wrapFor(alice), BroadcastStatus.REJECTED)

        val rows = mobi.giza.compose.ui.composable.widgets.chat.relayRows(line(room.chatRoom.id).recipientAttempts)
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.second == BroadcastStatus.REJECTED }, "the self-copy's acceptance showed as a relay taking the message: $rows")
    }
}
