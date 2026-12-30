package mobi.giza.compose.managers

import androidx.room3.Room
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DeliveryReceiptAsk
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.nostr.DeliveryStatus
import mobi.giza.compose.nostr.MarmotDirectMessage

/**
 * docs/delivery-receipts.md, Phase 7: receipts between Giza devices in Marmot groups. A member asks on
 * each message (R2), a device with receipts on owes one for each message that asks (R4), and pays
 * them in one receipt sent into the group, only while every member asks (R1, R2), where it confirms
 * the authors' recipient rows (R7). NIP-17 chats do not ask (R8).
 */
class DeliveryReceiptsJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val userKeys = KeyPair()
    private val aliceKeys = KeyPair()
    private val bobKeys = KeyPair()
    private val user = userKeys.pubKey.toHexKey()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = bobKeys.pubKey.toHexKey()
    private val relay = "wss://relay.example"

    private val chats = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
    private val marmot = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val nostr = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Unconfined))
    private val settings = DeliveryReceiptSettingsStore(db)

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
        return ownLine(room.chatRoom.id)
    }

    private suspend fun ownLine(chatRoomId: String): LocalChatMessage =
        db.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId).single { it.chatMessage.isUserMessage }

    /** A rumor from [from] to the user, wrapped the way a NIP-17 client wraps it. */
    private fun wrapFrom(
        from: KeyPair,
        to: List<String>,
        tags: List<Array<String>>,
        content: String = "hi",
        kind: Int = 14,
        createdAt: Long = TimeUtils.now(),
    ): Pair<NostrEvent, String> {
        val rumor = RumorAssembler.assembleRumor(
            from.pubKey.toHexKey(),
            EventTemplate(createdAt, kind, (to.map { arrayOf("p", it) } + tags).toTypedArray(), content),
        )
        val signer = NostrSignerSync(from)
        val seal = signer.signNormal<SealEvent>(
            createdAt = createdAt - 100,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = signer.nip44Encrypt(plaintext = rumor.toJson(), toPublicKey = user),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = user, createdAt = createdAt - 200)
        val event = NostrEvent(
            id = wrap.id, pubKey = wrap.pubKey, kind = wrap.kind, tags = wrap.tags,
            content = wrap.content, sig = wrap.sig, createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )
        return event to rumor.id
    }

    private suspend fun receive(wrap: NostrEvent) =
        db.nostrDao().storeNostrEvent(nostrEvent = wrap, relayURL = relay, synchronizationRelayURLs = listOf(relay), level = 0, activeKeyPair = userKeys)

    private suspend fun owed() = db.deliveryReceiptDao().getUnsent(user)

    // -- The receipt ------------------------------------------------------------------------

    @Test
    fun `a receipt cites each message once, and a reader takes no more than the cap`() {
        val ids = (1..3).map { it.toString().repeat(64) }
        val tags = DeliveryReceipt.tagsFor(ids.map { it.uppercase() })
        assertEquals(ids.map { arrayOf("e", it).toList() }, tags.map { it.toList() })
        assertEquals(ids, DeliveryReceipt.citedIds(tags))
        assertFailsWith<IllegalArgumentException> { DeliveryReceipt.tagsFor((0..DeliveryReceipt.MAX_CITED).map { "%064x".format(it) }) }

        val tooMany = (0..150).map { arrayOf("e", "%064x".format(it)) }.toTypedArray()
        assertEquals(DeliveryReceipt.MAX_CITED, DeliveryReceipt.citedIds(tooMany).size)
    }

    @Test
    fun `the ask is one tag, added once, and another version is not an ask`() {
        val once = DeliveryReceipt.withRequest(DeliveryReceipt.withRequest(arrayOf(arrayOf("p", alice))))
        assertEquals(1, once.count { it[0] == DeliveryReceipt.REQUEST_TAG_NAME })
        assertTrue(DeliveryReceipt.asks(once))
        assertFalse(DeliveryReceipt.asks(arrayOf(arrayOf(DeliveryReceipt.REQUEST_TAG_NAME, "2"))))
    }

    @Test
    fun `the batching window is two to ten seconds from the oldest receipt owed`() {
        val oldest = Instant.fromEpochSeconds(1_000)
        assertEquals(Instant.fromEpochSeconds(1_002), DeliveryReceipts.dueAt(oldest, 0))
        assertEquals(Instant.fromEpochSeconds(1_007), DeliveryReceipts.dueAt(oldest, 7))
        assertEquals(Instant.fromEpochSeconds(1_010), DeliveryReceipts.dueAt(oldest, 60))
    }

    // -- A Marmot group, through the real receive path --------------------------------------

    private val amethyst = MarmotStandIn()

    private suspend fun marmotRoom(): String {
        MarmotStandIn.seedProfile(db, user, "us")
        return amethyst.inviteApp(db, marmot, userKeys, amethyst.createGroup("receipts"))
    }

    /** The group event a member's app event travels in; storing it twice is a redelivery. */
    private suspend fun groupEventFromAmethyst(
        roomId: String,
        content: String,
        tags: Array<Array<String>>,
        kind: Int = ChatEvent.KIND,
        createdAt: Long = TimeUtils.now(),
    ) =
        amethyst.outbound.buildAppEvent(
            roomId,
            MarmotAppEvent.build(pubKey = amethyst.hex, kind = kind, content = content, createdAt = createdAt, tags = tags),
        ).signedEvent

    private suspend fun store(event: com.vitorpamplona.quartz.nip01Core.core.Event) = MarmotStandIn.storeInApp(db, userKeys, event, relay)

    private suspend fun fromAmethyst(roomId: String, content: String, tags: Array<Array<String>>, kind: Int = ChatEvent.KIND) =
        store(groupEventFromAmethyst(roomId, content, tags, kind))

    /** The root this device sent into the group, as the stand-in decrypts it. */
    private suspend fun sentRoot(roomId: String): String {
        chats.sendChatMessage(text = "root", localChatRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId)))
        val rootId = assertNotNull(ownLine(roomId).chatMessage.marmotInnerEventId)
        marmot.encryptAndSendMarmotInnerEvent(assertNotNull(db.marmotInnerEventDao().getById(rootId)), NostrSignerSync(userKeys))
        return rootId
    }

    private suspend fun lines(roomId: String) = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)

    // -- Asking (R2, R8) ---------------------------------------------------------------------

    @Test
    fun `receipts are on for an identity that never chose, and stay off once turned off`(): Unit = runBlocking {
        assertTrue(settings.isEnabled(user), "receipts were not on by default (R3)")
        settings.save(user, false)
        assertFalse(settings.isEnabled(user))
    }

    @Test
    fun `a message sent into a group asks on its inner event only while receipts are on`(): Unit = runBlocking {
        val roomId = marmotRoom()
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        settings.save(user, false)
        chats.sendChatMessage(text = "off", localChatRoom = room)
        settings.save(user, true)
        chats.sendChatMessage(text = "on", localChatRoom = room)

        val asks = lines(roomId).filter { it.chatMessage.isUserMessage }.associate { line ->
            line.chatMessage.content to DeliveryReceipt.asks(assertNotNull(db.marmotInnerEventDao().getById(assertNotNull(line.chatMessage.marmotInnerEventId))).tags)
        }
        assertEquals(mapOf("off" to false, "on" to true), asks)
    }

    @Test
    fun `a nip17 chat never asks, even with receipts on`(): Unit = runBlocking {
        val room = nip17Room(alice)
        settings.save(user, true)
        val sent = sendNip17(room)
        assertFalse(DeliveryReceipt.asks(assertNotNull(db.giftWrapPayloadDao().getById(assertNotNull(sent.chatMessage.giftWrapPayloadId))).tags))
    }

    @Test
    fun `a member's latest message says whether they ask, whatever order the messages arrive in`(): Unit = runBlocking {
        val roomId = marmotRoom()
        val older = groupEventFromAmethyst(roomId, "older, no ask", emptyArray(), createdAt = TimeUtils.now() - 60)
        fromAmethyst(roomId, "newer, asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        assertTrue(DeliveryReceipts.everyoneAsks(db, user, roomId))

        store(older)

        assertTrue(DeliveryReceipts.everyoneAsks(db, user, roomId), "an older message overrode a newer ask")
        fromAmethyst(roomId, "turned it off", emptyArray())
        assertFalse(DeliveryReceipts.everyoneAsks(db, user, roomId))
    }

    @Test
    fun `an unreadable direct message does not overwrite the sender's ask in a three-member group`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        seedProfile(bob)
        db.participantDao().upsert(
            listOf(Participant(participantPublicKey = bob, chatRoomId = roomId, relayHint = relay))
        )
        db.deliveryReceiptDao().upsertAsk(
            DeliveryReceiptAsk(roomId, bob, asks = true, askedAt = TimeUtils.now().let(Instant::fromEpochSeconds))
        )
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        assertTrue(DeliveryReceipts.everyoneAsks(db, user, roomId))

        val wrap = MarmotDirectMessage.wrap(
            signer = amethyst.signer,
            recipientPublicKey = bob,
            kind = ChatEvent.KIND,
            createdAt = TimeUtils.now() + 5,
            tags = arrayOf(DeliveryReceipt.REQUEST_TAG),
            content = "private",
        )
        val envelope = MarmotDirectMessage.envelope(amethyst.hex, bob, wrap, wrap.createdAt)
        store(amethyst.outbound.buildAppEvent(roomId, envelope).signedEvent)

        assertEquals(true, db.deliveryReceiptDao().getAsk(roomId, amethyst.hex)?.asks)
        assertTrue(
            DeliveryReceipts.everyoneAsks(db, user, roomId),
            "an unreadable wrap's transport tags suppressed receipts for the whole group",
        )
    }

    // -- Owing (R4, R6, R8) ------------------------------------------------------------------

    @Test
    fun `a member's message that asks is owed one receipt, cited by its inner id, however often it arrives`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        val event = groupEventFromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))

        store(event)
        store(event)
        fromAmethyst(roomId, "does not", emptyArray())

        val owed = owed().single()
        assertEquals(amethyst.hex, owed.authorPublicKey)
        val line = lines(roomId).single { it.chatMessage.content == "asks" }
        assertEquals(line.chatMessage.marmotInnerEventId, owed.citedEventId)
    }

    @Test
    fun `nothing is owed for a group message that arrives while receipts are off, or for a nip17 one`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, false)
        fromAmethyst(roomId, "off", arrayOf(DeliveryReceipt.REQUEST_TAG))
        nip17Room(alice)
        settings.save(user, true)
        receive(wrapFrom(aliceKeys, to = listOf(user), tags = listOf(DeliveryReceipt.REQUEST_TAG)).first)

        assertEquals(emptyList(), owed())
    }

    @Test
    fun `turning receipts off drops what is still owed`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        assertEquals(1, owed().size)

        settings.save(user, false)

        assertEquals(emptyList(), owed())
        assertEquals(emptyList(), DeliveryReceipts.flush(db, user))
    }

    @Test
    fun `turning receipts off cancels a receipt queued but not sent`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        assertNull(receipt.marmotGroupEventId)

        settings.save(user, false)
        assertNull(db.marmotInnerEventDao().getById(receipt.id), "the queued receipt survived opt-out")

        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))
        assertNull(db.marmotInnerEventDao().getById(receipt.id), "the cancelled receipt was published")
    }

    @Test
    fun `the send boundary drops a queued receipt after a direct opt-out write`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        db.deliveryReceiptDao().upsertSetting(
            mobi.giza.compose.database.model.DeliveryReceiptSetting(
                userPublicKey = user,
                enabled = false,
                updatedAt = kotlin.time.Clock.System.now(),
            )
        )

        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))

        assertNull(db.marmotInnerEventDao().getById(receipt.id), "the send boundary published an opted-out receipt")
    }

    @Test
    fun `a stale queue emission cannot recreate a receipt deleted during opt-out`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        db.marmotInnerEventDao().deleteById(receipt.id)

        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))

        assertNull(
            db.marmotInnerEventDao().getById(receipt.id),
            "a stale queue emission recreated and published a deleted receipt",
        )
    }

    @Test
    fun `opt-out cannot commit between the transactional consent check and outbound creation`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        val localRoom = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        val mlsGroup = assertNotNull(localRoom.chatRoom.toMlsGroup())
        val guardReached = CompletableDeferred<Unit>()
        val releaseCreation = CompletableDeferred<Unit>()

        val send = async(Dispatchers.Default) {
            db.marmotOutboundDao().encryptAndSendMarmotInnerEventTx(
                localChatRoom = localRoom,
                mlsGroup = mlsGroup,
                marmotInnerEvent = receipt,
                senderPublicKey = user,
                beforeDeliveryReceiptCreation = {
                    guardReached.complete(Unit)
                    releaseCreation.await()
                },
            )
        }
        withTimeout(5_000) { guardReached.await() }
        val optOutStarted = CompletableDeferred<Unit>()
        val optOut = async(Dispatchers.Default) {
            optOutStarted.complete(Unit)
            settings.save(user, false)
        }
        withTimeout(5_000) { optOutStarted.await() }
        val optedOutDuringCreation = withTimeoutOrNull(100) {
            optOut.await()
            true
        }
        releaseCreation.complete(Unit)
        withTimeout(5_000) { send.await() }
        withTimeout(5_000) { optOut.await() }

        assertNull(optedOutDuringCreation, "opt-out committed inside the outbound write transaction")
        assertNotNull(db.marmotInnerEventDao().getById(receipt.id)?.marmotGroupEventId)
        assertFalse(settings.isEnabled(user))
    }

    @Test
    fun `offline receipt broadcasts are revoked on opt-out and fail the reconnect gate`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))
        val groupEventId = assertNotNull(db.marmotInnerEventDao().getById(receipt.id)).marmotGroupEventId!!
        val requests = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(groupEventId)
        assertTrue(requests.isNotEmpty())
        requests.forEach { nostr.broadcastProcessed(it, "failed") }
        assertTrue(nostr.isDeliveryReceiptBroadcastEnabled(groupEventId))

        settings.save(user, false)

        assertEquals(
            emptyList(),
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(groupEventId),
            "offline relay work survived opt-out",
        )
        assertFalse(
            nostr.isDeliveryReceiptBroadcastEnabled(groupEventId),
            "the reconnect publish gate still allows the receipt",
        )
        assertTrue(nostr.isDeliveryReceiptBroadcastEnabled("ab".repeat(32)), "a non-receipt was blocked")
    }

    // -- Sending (R1, R2, R4) ----------------------------------------------------------------

    @Test
    fun `one receipt per group, cut at a hundred, and each message is paid once`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        val ids = (0 until DeliveryReceipt.MAX_CITED + 1).map { n -> "%064x".format(n) }
        ids.forEach { id ->
            db.marmotInnerEventDao().upsert(
                mobi.giza.compose.database.model.MarmotInnerEvent(
                    id = id, publicKey = amethyst.hex, marmotGroupEventId = null, tags = arrayOf(DeliveryReceipt.REQUEST_TAG),
                    content = "m", chatRoomId = roomId, kind = ChatEvent.KIND, createdAt = Instant.fromEpochSeconds(1_000),
                )
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = amethyst.hex, isUserMessage = false, giftWrapPayloadId = null, marmotGroupEventId = null,
                    marmotInnerEventId = id, chatRoomId = roomId, content = "m",
                    createdAt = kotlin.time.Clock.System.now(),
                )
            )
            val filed = assertNotNull(db.chatMessageDao().getChatMessagesByMarmotInnerEventId(id))
            DeliveryReceipts.noteAsk(db, filed, arrayOf(DeliveryReceipt.REQUEST_TAG))
            assertTrue(DeliveryReceipts.owe(db, user, filed, arrayOf(DeliveryReceipt.REQUEST_TAG)))
        }

        val receipts = DeliveryReceipts.flush(db, user)

        assertEquals(listOf(DeliveryReceipt.MAX_CITED, 1), receipts.map { DeliveryReceipt.citedIds(it.tags).size })
        assertEquals(ids.toSet(), receipts.flatMap { DeliveryReceipt.citedIds(it.tags) }.toSet())
        receipts.forEach { receipt ->
            assertEquals(DeliveryReceipt.KIND, receipt.kind)
            assertEquals("", receipt.content)
            assertEquals(roomId, receipt.chatRoomId)
            assertEquals(user, receipt.publicKey)
            assertNull(receipt.marmotGroupEventId, "the receipt is not queued for the group")
        }
        assertEquals(emptyList(), owed())
        assertEquals(emptyList(), DeliveryReceipts.flush(db, user), "a receipt already sent was sent again")
    }

    @Test
    fun `a receipt goes into the group, and not as a wrap`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val wrapsBefore = db.giftWrapMessageDao().getAllGiftWrapMessages().size

        val receipt = DeliveryReceipts.flush(db, user).single()
        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))

        assertNotNull(assertNotNull(db.marmotInnerEventDao().getById(receipt.id)).marmotGroupEventId, "the receipt was not sent into the group")
        assertEquals(wrapsBefore, db.giftWrapMessageDao().getAllGiftWrapMessages().size, "the receipt went out as a wrap")
    }

    @Test
    fun `what is owed in a group where a member does not ask is withheld`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        fromAmethyst(roomId, "stopped asking", emptyArray())
        assertEquals(1, owed().size)

        assertEquals(emptyList(), DeliveryReceipts.flush(db, user))
        assertEquals(emptyList(), owed(), "a withheld receipt stays owed")
        assertEquals(emptyList(), db.marmotInnerEventDao().getByKinds(listOf(DeliveryReceipt.KIND)))
    }

    @Test
    fun `what was owed before leaving is withheld without queueing into the closed room`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        assertEquals(1, owed().size)

        chats.leaveChatRoom(assertNotNull(db.chatRoomDao().findChatRoomById(roomId))) {}
        assertNotNull(db.chatRoomDao().findChatRoomById(roomId)?.chatRoom?.leftGroupAt)

        assertEquals(emptyList(), DeliveryReceipts.flush(db, user))
        assertEquals(emptyList(), owed(), "a receipt owed by a former member was left unsent")
        assertEquals(emptyList(), db.marmotInnerEventDao().getByKinds(listOf(DeliveryReceipt.KIND)))
    }

    // -- Receiving (R7) ----------------------------------------------------------------------

    @Test
    fun `a member's receipt confirms them, names itself on the sheet, and files no line`(): Unit = runBlocking {
        val roomId = marmotRoom()
        val rootId = sentRoot(roomId)
        val linesBefore = lines(roomId).size

        fromAmethyst(roomId, "", DeliveryReceipt.tagsFor(listOf(rootId)), kind = DeliveryReceipt.KIND)

        val after = ownLine(roomId)
        assertEquals(DeliveryReceipt.KIND, after.recipients.single().confirmedByKind)
        assertEquals(DeliveryStatus.Delivered, after.deliveryStatus)
        assertEquals(linesBefore, lines(roomId).size, "the receipt became a line: ${lines(roomId).map { it.chatMessage.messageType }}")
    }

    @Test
    fun `a receipt that cites nothing of ours confirms nothing and files no line`(): Unit = runBlocking {
        val roomId = marmotRoom()
        sentRoot(roomId)
        val linesBefore = lines(roomId).size

        fromAmethyst(roomId, "", DeliveryReceipt.tagsFor(listOf("ab".repeat(32))), kind = DeliveryReceipt.KIND)

        assertNull(ownLine(roomId).recipients.single().confirmedAt)
        assertEquals(linesBefore, lines(roomId).size)
    }

    @Test
    fun `withholding over a thousand owed receipts chunks markSent without overflowing SQLite bind limits`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "no-ask", emptyArray())

        val count = 1_050
        val createdIds = ArrayList<Long>(count)
        (1..count).forEach { n ->
            val innerId = "%064x".format(n)
            db.marmotInnerEventDao().upsert(
                mobi.giza.compose.database.model.MarmotInnerEvent(
                    id = innerId,
                    publicKey = amethyst.hex,
                    marmotGroupEventId = null,
                    tags = arrayOf(DeliveryReceipt.REQUEST_TAG),
                    content = "m-$n",
                    chatRoomId = roomId,
                    kind = ChatEvent.KIND,
                    createdAt = Instant.fromEpochSeconds(1_000L + n),
                ),
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = amethyst.hex,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = innerId,
                    chatRoomId = roomId,
                    content = "m-$n",
                    createdAt = kotlin.time.Clock.System.now(),
                ),
            )
            val filed = assertNotNull(db.chatMessageDao().getChatMessagesByMarmotInnerEventId(innerId))
            createdIds += filed.id
            db.deliveryReceiptDao().insertOwed(
                mobi.giza.compose.database.model.DeliveryReceiptOwed(
                    chatMessageId = filed.id,
                    userPublicKey = user,
                    chatRoomId = roomId,
                    authorPublicKey = amethyst.hex,
                    citedEventId = innerId,
                    owedAt = Instant.fromEpochSeconds(1_000L + n),
                ),
            )
        }
        assertEquals(count, owed().size)

        val queued = DeliveryReceipts.flush(db, user)

        assertEquals(emptyList(), queued)
        assertEquals(emptyList(), owed())
        assertEquals(emptyList(), db.marmotInnerEventDao().getByKinds(listOf(DeliveryReceipt.KIND)))
        val firstRow = assertNotNull(db.deliveryReceiptDao().getByChatMessageId(createdIds.first()))
        val lastRow = assertNotNull(db.deliveryReceiptDao().getByChatMessageId(createdIds.last()))
        assertNotNull(firstRow.sentAt)
        assertNull(firstRow.receiptEventId)
        assertNotNull(lastRow.sentAt)
        assertNull(lastRow.receiptEventId)
    }

    @Test
    fun `late status callbacks cannot resurrect a deleted delivery receipt broadcast after opt-out`(): Unit = runBlocking {
        val roomId = marmotRoom()
        settings.save(user, true)
        fromAmethyst(roomId, "asks", arrayOf(DeliveryReceipt.REQUEST_TAG))
        val receipt = DeliveryReceipts.flush(db, user).single()
        marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))
        val groupEventId = assertNotNull(db.marmotInnerEventDao().getById(receipt.id)?.marmotGroupEventId)
        val queued = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(groupEventId)
        assertTrue(queued.isNotEmpty())

        val staleRequest = queued.first().also { req ->
            assertTrue(req.id != 0L)
            db.broadcastNostrEventRequestDao().upsert(req.copy(status = BroadcastStatus.PROCESSING))
        }

        // Opt-out deletes unfinished delivery receipt broadcasts inside the write transaction.
        settings.save(user, false)
        assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())

        // Simulate late in-flight completion callbacks arriving after opt-out deletion.
        listOf(
            BroadcastStatus.FAILED,
            BroadcastStatus.REJECTED,
            BroadcastStatus.PUBLISHED,
            BroadcastStatus.PENDING,
        ).forEach { lateStatus ->
            nostr.broadcastProcessed(staleRequest, lateStatus, reason = "late callback after opt-out")
            assertEquals(
                emptyList(),
                db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests(),
                "late $lateStatus callback resurrected deleted BroadcastNostrEventRequest",
            )
            assertEquals(
                emptyList(),
                db.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts(),
                "late $lateStatus callback created BroadcastNostrEventReceipt for deleted request",
            )
        }
    }

    @Test
    fun `concurrent opt-out between broadcastProcessed read and persist cannot resurrect row or write receipt`(): Unit = runBlocking {
        val roomId = marmotRoom()

        listOf(
            BroadcastStatus.FAILED,
            BroadcastStatus.REJECTED,
            BroadcastStatus.PUBLISHED,
            BroadcastStatus.PENDING,
        ).forEach { lateStatus ->
            settings.save(user, true)
            fromAmethyst(roomId, "asks-$lateStatus", arrayOf(DeliveryReceipt.REQUEST_TAG))
            val receipt = DeliveryReceipts.flush(db, user).single()
            marmot.encryptAndSendMarmotInnerEvent(receipt, NostrSignerSync(userKeys))
            val groupEventId = assertNotNull(db.marmotInnerEventDao().getById(receipt.id)?.marmotGroupEventId)
            val req = db.broadcastNostrEventRequestDao()
                .getBroadcastNostrEventRequestsByNostrEventId(groupEventId)
                .first()
                .also { row ->
                    assertTrue(row.id != 0L)
                    db.broadcastNostrEventRequestDao().upsert(row.copy(status = BroadcastStatus.PROCESSING))
                }

            val readLiveRow = CompletableDeferred<Unit>()
            val optOutCommitted = CompletableDeferred<Unit>()

            val callback = async(Dispatchers.Default) {
                nostr.broadcastProcessedInternal(
                    broadcastNostrEventRequest = req,
                    status = lateStatus,
                    reason = "concurrent opt-out race ($lateStatus)",
                    allowRecoveryFromRejected = false,
                    beforePersist = {
                        readLiveRow.complete(Unit)
                        optOutCommitted.await()
                    },
                )
            }

            withTimeout(5_000) { readLiveRow.await() }
            settings.save(user, false)
            assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
            optOutCommitted.complete(Unit)
            withTimeout(5_000) { callback.await() }

            assertEquals(
                emptyList(),
                db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests(),
                "concurrent opt-out before $lateStatus persist resurrected deleted request",
            )
            assertEquals(
                emptyList(),
                db.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts(),
                "concurrent opt-out before $lateStatus persist wrote orphaned receipt",
            )
        }
    }
}
