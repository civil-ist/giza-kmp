package mobi.giza.compose.database.repository

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventReceipt
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies broadcast delivery receipt reconciliation and failure-state invariants:
 * - Relay echo (live / sync) matching our pre-existing stored signed event turns a timed-out
 *   `failed` broadcast into `published` and attaches the chat message receipt so the UI clock clears.
 * - A late timeout cannot regress an already-`published` row or emit duplicate receipts.
 * - Forged echoes (including later-`createdAt` payloads) cannot overwrite our local outbound event
 *   or spoof delivery.
 * - Partial failure during `PUBLISHED` finalization leaves the request non-terminal and safely
 *   recoverable without duplicating receipts or receipt relations.
 * - Terminal `rejected` rows stay `rejected` and surface `isBroadcastRejectedEverywhere`.
 * - Bounded in-session requeue only touches `failed` rows.
 */
class BroadcastReceiptReconciliationJvmTest {

    private val database: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val repository = DatabaseNostrRepository(
        database = database,
        scope = CoroutineScope(Dispatchers.Default),
    )

    private val keyPair = KeyPair()
    private val roomId = "b".repeat(64)
    private val senderPubKey = "c".repeat(64)
    private val eventCreatedAt = Instant.fromEpochSeconds(1_796_492_418)

    @AfterTest
    fun tearDown() = database.close()

    private suspend fun seedRoomAndOutboundMessage(
        eventId: String,
        relays: List<Pair<String, String>>,
    ): Triple<NostrEvent, Long, List<BroadcastNostrEventRequest>> {
        val ownerEventId = "0e".repeat(32)
        if (database.nostrEventDao().getNostrEventById(ownerEventId) == null) {
            database.nostrEventDao().upsert(
                NostrEvent(
                    id = ownerEventId,
                    pubKey = senderPubKey,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                    createdAt = eventCreatedAt,
                )
            )
            database.profileDao().upsert(Profile(publicKey = senderPubKey, nostrEventId = ownerEventId))
            database.chatRoomDao().upsert(
                ChatRoom(
                    id = roomId,
                    userPublicKey = senderPubKey,
                    subject = "Civilist PR Review",
                    description = null,
                    mlsGroupState = "state",
                )
            )
        }

        val event = NostrEvent(
            id = eventId,
            pubKey = "4".repeat(64),
            kind = 445,
            tags = arrayOf(arrayOf("h", "5".repeat(64))),
            content = "ciphertext-payload",
            sig = "a".repeat(128),
            createdAt = eventCreatedAt,
            updatedAt = eventCreatedAt,
            savedAt = eventCreatedAt,
        )
        database.nostrEventDao().upsert(event)

        val chatMessageId = database.chatMessageDao().upsert(
            ChatMessage(
                chatRoomId = roomId,
                senderPublicKey = senderPubKey,
                content = "test",
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotInnerEventId = null,
                marmotGroupEventId = null,
                createdAt = eventCreatedAt,
            )
        )

        val requests = relays.map { (relayUrl, status) ->
            val reqId = database.broadcastNostrEventRequestDao().upsert(
                BroadcastNostrEventRequest(
                    nostrEventId = eventId,
                    status = status,
                    relayURL = relayUrl,
                    createdAt = eventCreatedAt,
                    updatedAt = eventCreatedAt,
                )
            )
            database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                ChatMessageBroadcastNostrEventRequestRelation(
                    chatMessageId = chatMessageId,
                    broadcastNostrEventRequestId = reqId,
                )
            )
            assertNotNull(database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqId))
        }

        return Triple(event, chatMessageId, requests)
    }

    @Test
    fun `live relay echo reconciles timed-out failed broadcast and clears clock icon`() = runBlocking {
        val eventId = "2888c719".padEnd(64, '0')
        val (event, chatMessageId, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf(
                "wss://relay.twentyone.ist/" to BroadcastStatus.FAILED,
                "wss://other.relay.example/" to BroadcastStatus.FAILED,
            ),
        )
        val primaryReq = requests[0]
        val otherReq = requests[1]

        // Before echo: no receipt, not rejected.
        val before = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        assertNull(before.chatMessageBroadcastNostrEventReceiptRelation)
        assertFalse(before.isBroadcastRejectedEverywhere)

        // Relay echoes back the event without a trailing slash on relayURL.
        repository.saveNostrEvent(
            nostrEvent = event,
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )

        // Primary relay's request is now published; other relay remains failed.
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(primaryReq.id)?.status,
        )
        assertEquals(
            BroadcastStatus.FAILED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(otherReq.id)?.status,
        )

        // Receipt relation is attached so UI flips clock -> check.
        val after = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        assertNotNull(after.chatMessageBroadcastNostrEventReceiptRelation)
        assertFalse(after.isBroadcastRejectedEverywhere)

        // Late 30s timeout firing after echo must not regress `published` or duplicate receipts.
        repository.broadcastProcessed(primaryReq, BroadcastStatus.FAILED)
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(primaryReq.id)?.status,
        )
        assertEquals(1, database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().size)
    }

    @Test
    fun `forged relay echo with mismatched signature does not spoof broadcast receipt`() = runBlocking {
        val eventId = "5ae6ffd9".padEnd(64, '0')
        val (event, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.FAILED),
        )
        val req = requests.single()

        val forged = event.copy(sig = "f".repeat(128))
        repository.saveNostrEvent(
            nostrEvent = forged,
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )

        assertEquals(
            BroadcastStatus.FAILED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertTrue(database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().isEmpty())
    }

    @Test
    fun `later-timestamp forged relay echo cannot overwrite stored outbound event or spoof receipt`() = runBlocking {
        val eventId = "6bf7ffe0".padEnd(64, '0')
        val (event, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.FAILED),
        )
        val req = requests.single()

        // Same ID, later createdAt (which NostrDao.storeNostrEvent would otherwise upsert), tampered content & sig.
        val laterForged = event.copy(
            createdAt = event.createdAt + 60.seconds,
            content = "forged-payload",
            sig = "f".repeat(128),
        )

        // Live subscription path.
        repository.saveNostrEvent(
            nostrEvent = laterForged,
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )

        // SynchronizeNostrEventRequest path as well.
        val syncReq = SynchronizeNostrEventRequest(
            id = "sync-req-forged-1",
            relayURL = "wss://relay.twentyone.ist",
            synchronizationFilters = emptyArray(),
            purpose = "test-forged",
            level = 0,
        )
        database.synchronizeNostrEventRequestDao().insert(listOf(syncReq))
        repository.saveNostrEvent(
            nostrEvent = laterForged,
            synchronizeNostrEventRequest = syncReq,
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            activeKeyPair = keyPair,
        )

        // Broadcast remains failed, no receipt created, and local outbound event row is intact.
        assertEquals(
            BroadcastStatus.FAILED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertTrue(database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().isEmpty())
        val storedAfter = assertNotNull(database.nostrEventDao().getNostrEventById(eventId))
        assertEquals(event.sig, storedAfter.sig)
        assertEquals(event.content, storedAfter.content)
        assertEquals(event.createdAt.epochSeconds, storedAfter.createdAt.epochSeconds)
    }

    @Test
    fun `partial failure during PUBLISHED finalization leaves request recoverable without duplicate receipts`(): Unit = runBlocking {
        val eventId = "8888cccc".padEnd(64, '0')
        val (_, chatMessageId, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.PROCESSING),
        )
        val req = requests.single()

        // Simulate a mid-finalization SQLite failure during receipt insert.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_receipt_insert " +
                    "BEFORE INSERT ON BroadcastNostrEventReceipt " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-receipt-write-failure'); END"
            ) { it.step() }
        }

        assertFailsWith<Throwable> {
            repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)
        }

        // Request was NOT prematurely flipped to PUBLISHED, so error recovery can mark it FAILED.
        assertEquals(
            BroadcastStatus.PROCESSING,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        repository.broadcastProcessed(req, BroadcastStatus.FAILED)
        assertEquals(
            BroadcastStatus.FAILED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )

        // Clear the simulated failure and retry finalization.
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_receipt_insert") { it.step() }
        }
        repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertEquals(1, database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().size)
        val local = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        assertNotNull(local.chatMessageBroadcastNostrEventReceiptRelation)
    }

    @Test
    fun `crash recovery with pre-existing receipt finalizes PUBLISHED without duplicating receipt or relation`() = runBlocking {
        val eventId = "7777dddd".padEnd(64, '0')
        val (_, chatMessageId, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.PROCESSING),
        )
        val req = requests.single()

        // Seed exact state left by a crash after receipt + relation write and before status flip.
        val existingReceiptId = database.broadcastNostrEventReceiptDao().upsert(
            BroadcastNostrEventReceipt(
                nostrEventId = eventId,
                isAccepted = true,
                relayURL = req.relayURL,
            )
        )
        database.chatMessageBroadcastNostrEventReceiptRelationDao().upsert(
            ChatMessageBroadcastNostrEventReceiptRelation(
                chatMessageId = chatMessageId,
                broadcastNostrEventReceiptId = existingReceiptId,
            )
        )

        repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertEquals(1, database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().size)
        val local = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        val receiptRelation = assertNotNull(local.chatMessageBroadcastNostrEventReceiptRelation)
        assertEquals(existingReceiptId, receiptRelation.broadcastNostrEventReceiptId)
    }

    @Test
    fun `failure after Welcome follow-through leaves retry idempotent without false failure or duplicate transcript lines`(): Unit = runBlocking {
        val eventId = "6666eeee".padEnd(64, '0')
        val peerKeyPackageId = "1".repeat(64)
        val (_, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.PROCESSING),
        )
        val req = requests.single()

        database.marmotCommitResultDao().upsert(
            MarmotCommitResult(
                id = eventId,
                userPublicKey = senderPubKey,
                peerKeyPackageEventId = peerKeyPackageId,
                chatRoomId = roomId,
                isOneMemberInitialGroupCreation = false,
                commitBytes = byteArrayOf(1, 2, 3),
                welcomeBytes = byteArrayOf(4, 5, 6),
                groupInfoBytes = null,
                createdAt = eventCreatedAt,
            )
        )

        // Abort the final BroadcastNostrEventRequest status flip AFTER Welcome follow-through succeeds.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_broadcast_status_publish " +
                    "BEFORE UPDATE ON BroadcastNostrEventRequest " +
                    "WHEN NEW.status = 'published' " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-status-flip-failure'); END"
            ) { it.step() }
        }

        assertFailsWith<Throwable> {
            repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)
        }

        // Welcome was queued and announced once, durable marker was written, request stays non-terminal.
        assertEquals(
            BroadcastStatus.PROCESSING,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(eventId)?.viewedAt)
        assertEquals(1, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)
        val linesAfterFirst = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        assertEquals(1, linesAfterFirst.count { it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_SENT })
        assertEquals(0, linesAfterFirst.count { it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED })

        // Clear simulated failure and retry finalization.
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_broadcast_status_publish") { it.step() }
        }
        repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertEquals(1, database.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts().size)
        assertEquals(1, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)
        val linesAfterRetry = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        assertEquals(1, linesAfterRetry.count { it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_SENT })
        assertEquals(0, linesAfterRetry.count { it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED })
    }

    @Test
    fun `mid-deliveryWelcome crash with pre-existing GiftWrapPayload recovers without duplicate-key error or false failure`(): Unit = runBlocking {
        val eventId = "5555ffff".padEnd(64, '0')
        val peerKeyPackageId = "2".repeat(64)
        val (_, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.PROCESSING),
        )
        val req = requests.single()

        val commitResult = MarmotCommitResult(
            id = eventId,
            userPublicKey = senderPubKey,
            peerKeyPackageEventId = peerKeyPackageId,
            chatRoomId = roomId,
            isOneMemberInitialGroupCreation = false,
            commitBytes = byteArrayOf(7, 8, 9),
            welcomeBytes = byteArrayOf(10, 11, 12),
            groupInfoBytes = null,
            createdAt = eventCreatedAt,
        )
        database.marmotCommitResultDao().upsert(commitResult)

        // Seed exact state left by a crash right after GiftWrapPayload insert inside deliveryWelcome
        // and BEFORE markPublishFollowThroughCompleted or BroadcastNostrEventRequest status flip.
        val firstDelivered = database.marmotOutboundDao().deliveryWelcome(
            chatRoomId = roomId,
            userPublicKey = senderPubKey,
            welcomeBytes = commitResult.welcomeBytes!!,
            peerKeyPackageEventId = peerKeyPackageId,
            createdAt = eventCreatedAt,
            relays = mobi.giza.compose.nostr.Relays.DefaultDMRelayList.map { it.url },
        )
        assertTrue(firstDelivered)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(eventId)?.viewedAt)

        // Retry finalization: deliveryWelcome must treat the existing payload as already queued,
        // NOT throw a duplicate-key exception or emit TYPE_MEMBER_INVITE_FAILED.
        repository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(eventId)?.viewedAt)
        assertEquals(1, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)
        val lines = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        assertEquals(0, lines.count { it.chatMessage.messageType == ChatMessage.TYPE_MEMBER_INVITE_FAILED })
    }

    @Test
    fun `rejected broadcasts stay terminal, surface rejected state, and are skipped by in-session requeue`() = runBlocking {
        val eventId = "9999aaaa".padEnd(64, '0')
        val (event, chatMessageId, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf("wss://relay.twentyone.ist/" to BroadcastStatus.PROCESSING),
        )
        val req = requests.single()

        repository.broadcastProcessed(req, BroadcastStatus.REJECTED, reason = "blocked: not allowed")

        // LocalChatMessage exposes rejected-everywhere state for UI.
        val local = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        assertNull(local.chatMessageBroadcastNostrEventReceiptRelation)
        assertTrue(local.isBroadcastRejectedEverywhere)

        // Echo and in-session requeue leave terminal REJECTED untouched.
        repository.saveNostrEvent(
            nostrEvent = event,
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )
        assertEquals(0, repository.requeueFailedBroadcastNostrEventRequests(listOf(req.id)))
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
    }

    @Test
    fun `in-session requeue only flips failed rows and leaves processing or published alone`() = runBlocking {
        val eventId = "7777bbbb".padEnd(64, '0')
        val (_, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf(
                "wss://one.example/" to BroadcastStatus.FAILED,
                "wss://two.example/" to BroadcastStatus.PROCESSING,
                "wss://three.example/" to BroadcastStatus.PUBLISHED,
            ),
        )

        val failedRows = repository.getFailedBroadcastNostrEventRequests()
        assertEquals(listOf(requests[0].id), failedRows.map { it.id })

        val updated = repository.requeueFailedBroadcastNostrEventRequests(requests.map { it.id })
        assertEquals(1, updated)
        assertEquals(
            BroadcastStatus.PENDING,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requests[0].id)?.status,
        )
        assertEquals(
            BroadcastStatus.PROCESSING,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requests[1].id)?.status,
        )
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(requests[2].id)?.status,
        )
    }
}
