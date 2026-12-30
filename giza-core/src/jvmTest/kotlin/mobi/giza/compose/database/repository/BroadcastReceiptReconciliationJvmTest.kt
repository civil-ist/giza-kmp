package mobi.giza.compose.database.repository

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.MarmotOutboundDao
import mobi.giza.compose.database.model.BroadcastNostrEventReceipt
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.MarmotProfile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
        assertEquals(MarmotOutboundDao.WelcomeDeliveryOutcome.QUEUED, firstDelivered)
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
    fun `M10 - failed deliveryWelcome leaves viewedAt unset and request retryable until Welcome is actually queued`(): Unit = runBlocking {
        val eventId = "4444eeee".padEnd(64, '0')
        val peerKeyPackageId = "3".repeat(64)
        val (_, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf(
                "wss://relay-1.example/" to BroadcastStatus.PROCESSING,
                "wss://relay-2.example/" to BroadcastStatus.PROCESSING,
            ),
        )
        val req1 = requests[0]
        val req2 = requests[1]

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

        // Simulate a transient SQLite error during GiftWrapPayload insert inside deliveryWelcome.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_welcome_insert " +
                    "BEFORE INSERT ON GiftWrapPayload " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-welcome-write-failure'); END"
            ) { it.step() }
        }

        // First relay OK fails during Welcome delivery: must throw, leave viewedAt == null,
        // and leave req1 non-terminal (NOT PUBLISHED) so retries or relay 2 can deliver Welcome.
        assertFailsWith<IllegalStateException> {
            repository.broadcastProcessed(req1, BroadcastStatus.PUBLISHED)
        }
        assertNull(
            database.marmotCommitResultDao().getMarmotCommitRequestById(eventId)?.viewedAt,
            "Failed deliveryWelcome must NEVER stamp viewedAt as completed",
        )
        assertEquals(
            BroadcastStatus.PROCESSING,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req1.id)?.status,
            "Request must remain non-terminal when Welcome delivery fails",
        )
        assertEquals(0, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)

        // Clear transient failure; second relay OK succeeds and delivers the Welcome once.
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_welcome_insert") { it.step() }
        }
        repository.broadcastProcessed(req2, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req2.id)?.status,
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(eventId)?.viewedAt)
        assertEquals(1, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)

        // Retrying req1 now sees viewedAt != null and completes cleanly without duplicating Welcome.
        repository.broadcastProcessed(req1, BroadcastStatus.PUBLISHED)
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req1.id)?.status,
        )
        assertEquals(1, database.giftWrapPayloadDao().getAllGiftWrapUnsigned().size)
    }

    @Test
    fun `rejected broadcasts stay terminal under requeue, late timeout, and forged echo, while verified exact echo recovers`() = runBlocking {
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

        // In-session requeue, late FAILED timeout, and forged echo leave REJECTED untouched.
        assertEquals(0, repository.requeueFailedBroadcastNostrEventRequests(listOf(req.id)))
        repository.broadcastProcessed(req, BroadcastStatus.FAILED)
        repository.saveNostrEvent(
            nostrEvent = event.copy(sig = "f".repeat(128)),
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )

        // A cryptographically exact echo from the relay proves it persisted the event and recovers REJECTED -> PUBLISHED.
        repository.saveNostrEvent(
            nostrEvent = event,
            relayURL = "wss://relay.twentyone.ist",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
            level = 0,
            activeKeyPair = keyPair,
        )
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        val recovered = database.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .single { it.chatMessage.id == chatMessageId }
        assertNotNull(recovered.chatMessageBroadcastNostrEventReceiptRelation)
        assertFalse(recovered.isBroadcastRejectedEverywhere)
    }

    @Test
    fun `M9 - exact relay echo recovers a rejected MLS commit across restart and delivers Welcome`() = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'e')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        val created = MarmotGroupCreation.create(
            database = database,
            chatRepository = chatRepository,
            groupId = mlsRoomId,
            name = "m9-room",
            purpose = "Test M9 recovery",
            adminPublicKeys = setOf(alicePub),
            minimumAdmins = null,
            userPublicKey = alicePub,
            keyPair = alice,
            profile = MarmotProfile.CURRENT,
        )
        assertIs<MarmotGroupCreation.Outcome.Created>(created)

        // Founding Add installs immediately (epoch 0 -> 1).
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        // Invite Charlie into the established room (epoch 1 -> 2 pending obligation).
        val charlie = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charlie.pubKey.toHexKey(), makePeerPackage(charlie))
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        val commitEvent = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charlie.pubKey.toHexKey()
            }
        val requests = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitEvent.id)
        assertTrue(requests.isNotEmpty())

        // Every relay in scope rejects the commit: active obligation is discarded and room stays at epoch 1,
        // while an encrypted recovery snapshot is retained on MarmotCommitResult.
        requests.forEach { req ->
            repository.broadcastProcessed(req, BroadcastStatus.REJECTED, reason = "blocked: transient policy")
        }
        assertEquals(0, database.marmotPublishObligationDao().getAll().size)
        assertTrue(database.marmotEngine.gate.canPrepareLocalCommit(routingId))
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)
        val retainedBeforeEcho = assertNotNull(
            database.marmotCommitResultDao().getMarmotCommitRequestById(commitEvent.id)?.rejectedObligationBytes,
            "Rejected commit must retain encrypted obligation snapshot for exact-echo recovery",
        )
        assertTrue(retainedBeforeEcho.isNotEmpty())

        // Forged echo must NOT recover the rejected commit.
        repository.saveNostrEvent(
            nostrEvent = commitEvent.copy(sig = "f".repeat(128)),
            relayURL = requests.first().relayURL,
            synchronizationRelayURLs = listOf(requests.first().relayURL),
            level = 0,
            activeKeyPair = alice,
        )
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        // Exact echo arrives (even from an out-of-scope relay after rejection, simulating propagation
        // or a lying relay): recovers epoch 1 -> 2, adds Charlie, queues Charlie's Welcome, and scrubs snapshot!
        repository.saveNostrEvent(
            nostrEvent = commitEvent,
            relayURL = "wss://propagated-relay.example.com",
            synchronizationRelayURLs = listOf("wss://propagated-relay.example.com"),
            level = 0,
            activeKeyPair = alice,
        )
        assertEquals(2L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)
        assertTrue(charlie.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())
        assertEquals(
            2,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
            "Recovered commit must deliver Charlie's Welcome (1 for Bob + 1 for Charlie)",
        )
        assertNull(
            database.marmotCommitResultDao().getMarmotCommitRequestById(commitEvent.id)?.rejectedObligationBytes,
            "Retained rejected obligation bytes must be scrubbed after recovery",
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitEvent.id)?.viewedAt)

        // Verify a fresh MarmotEngine rebuilt from disk (simulating restart) sees epoch 2 with Charlie.
        val rebuilt = MarmotEngine(database)
        rebuilt.ensureRestored()
        assertEquals(2L, rebuilt.groupManager.getGroup(routingId)!!.epoch)
        assertTrue(charlie.pubKey.toHexKey() in rebuilt.groupManager.getGroup(routingId)!!.currentMemberIdentities())
    }

    @Test
    fun `a mesh copy of a rejected commit is not a relay echo, and recovers nothing`() = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'e')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        val created = MarmotGroupCreation.create(
            database = database,
            chatRepository = chatRepository,
            groupId = mlsRoomId,
            name = "mesh-room",
            purpose = "Test M9 recovery",
            adminPublicKeys = setOf(alicePub),
            minimumAdmins = null,
            userPublicKey = alicePub,
            keyPair = alice,
            profile = MarmotProfile.CURRENT,
        )
        assertIs<MarmotGroupCreation.Outcome.Created>(created)

        // Founding Add installs immediately (epoch 0 -> 1).
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        // Invite Charlie into the established room (epoch 1 -> 2 pending obligation).
        val charlie = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charlie.pubKey.toHexKey(), makePeerPackage(charlie))
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        val commitEvent = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charlie.pubKey.toHexKey()
            }
        val requests = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitEvent.id)
        assertTrue(requests.isNotEmpty())

        // Every relay in scope rejects the commit: active obligation is discarded and room stays at epoch 1,
        // while an encrypted recovery snapshot is retained on MarmotCommitResult.
        requests.forEach { req ->
            repository.broadcastProcessed(req, BroadcastStatus.REJECTED, reason = "blocked: transient policy")
        }
        assertEquals(0, database.marmotPublishObligationDao().getAll().size)
        assertTrue(database.marmotEngine.gate.canPrepareLocalCommit(routingId))
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)
        val retainedBeforeEcho = assertNotNull(
            database.marmotCommitResultDao().getMarmotCommitRequestById(commitEvent.id)?.rejectedObligationBytes,
            "Rejected commit must retain encrypted obligation snapshot for exact-echo recovery",
        )
        assertTrue(retainedBeforeEcho.isNotEmpty())

        // The same signed commit, carried back over the Bluetooth mesh: a peer's copy, not a relay
        // accepting it, so the commit stays rejected and no receipt names the mesh.
        val meshSource = mobi.giza.compose.mesh.carrier.MeshSource.relayUrlFor(
            mobi.giza.compose.mesh.wire.MeshId.fit(byteArrayOf(0x42)),
        )
        repository.saveNostrEvent(
            nostrEvent = commitEvent,
            relayURL = meshSource,
            synchronizationRelayURLs = emptyList(),
            level = 1,
            activeKeyPair = alice,
        )
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)
        assertTrue(charlie.pubKey.toHexKey() !in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())
        assertNotNull(
            database.marmotCommitResultDao().getMarmotCommitRequestById(commitEvent.id)?.rejectedObligationBytes,
            "the snapshot stays for a real relay echo",
        )
        assertNull(database.broadcastNostrEventReceiptDao().getAcceptedReceiptByEventAndRelay(commitEvent.id, meshSource))
        assertEquals(
            1,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
            "no Welcome for Charlie from a mesh copy",
        )
    }

    @Test
    fun `M9 - crash during Welcome follow-through after recovery is resumable and superseded replacement commit B cannot be falsely marked published`(): Unit = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'd')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        assertIs<MarmotGroupCreation.Outcome.Created>(
            MarmotGroupCreation.create(
                database = database,
                chatRepository = chatRepository,
                groupId = mlsRoomId,
                name = "m9-superseded-room",
                purpose = "Test M9 crash resume + superseded B",
                adminPublicKeys = setOf(alicePub),
                minimumAdmins = null,
                userPublicKey = alicePub,
                keyPair = alice,
                profile = MarmotProfile.CURRENT,
            )
        )
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        // 1. Commit A invites Charlie (epoch 1 -> 2), then all in-scope relays reject it.
        val charlie = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charlie.pubKey.toHexKey(), makePeerPackage(charlie))
        val commitA = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charlie.pubKey.toHexKey()
            }
        val reqsA = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitA.id)
        reqsA.forEach { repository.broadcastProcessed(it, BroadcastStatus.REJECTED, reason = "blocked: temp") }
        assertTrue(database.marmotEngine.gate.canPrepareLocalCommit(routingId))

        // 2. Replacement commit B invites Dave (epoch 1 -> 2) while group is still at epoch 1.
        val dave = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, dave.pubKey.toHexKey(), makePeerPackage(dave))
        val commitB = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == dave.pubKey.toHexKey()
            }
        val reqB = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitB.id).first()

        // 3. Inject a transient failure during Welcome insert when commit A's echo arrives (P1 #6).
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_m9_welcome_once " +
                    "BEFORE INSERT ON GiftWrapPayload " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-crash-before-welcome'); END"
            ) { it.step() }
        }
        repository.saveNostrEvent(
            nostrEvent = commitA,
            relayURL = reqsA.first().relayURL,
            synchronizationRelayURLs = listOf(reqsA.first().relayURL),
            level = 0,
            activeKeyPair = alice,
        )
        // Epoch 2 (Charlie) is installed, but because Welcome failed, A's snapshot was NOT scrubbed
        // and A's viewedAt is still null so recovery can resume cleanly.
        assertEquals(2L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)
        assertTrue(charlie.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.rejectedObligationBytes)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.viewedAt)

        // Clear failure and replay commit A's echo: resumes idempotently, delivers Charlie's Welcome,
        // marks A PUBLISHED, and only now scrubs A's snapshot.
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_m9_welcome_once") { it.step() }
        }
        repository.saveNostrEvent(
            nostrEvent = commitA,
            relayURL = reqsA.first().relayURL,
            synchronizationRelayURLs = listOf(reqsA.first().relayURL),
            level = 0,
            activeKeyPair = alice,
        )
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqsA.first().id)?.status,
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.viewedAt)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.rejectedObligationBytes)
        val welcomesBeforeBOk = database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 }
        assertEquals(2, welcomesBeforeBOk, "Expected 2 Welcomes so far (Bob + Charlie)")

        // 4. Now a relay replies OK true for superseded replacement commit B (P1 #7):
        //    MUST NOT mark B PUBLISHED, MUST NOT record an accepted receipt for B, MUST NOT queue Dave's Welcome!
        repository.broadcastProcessed(reqB, BroadcastStatus.PUBLISHED)
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqB.id)?.status,
            "Superseded replacement commit B must become REJECTED, never PUBLISHED",
        )
        assertFalse(
            database.broadcastNostrEventReceiptDao().hasAcceptedReceiptForEvent(commitB.id),
            "Superseded replacement commit B must not record an accepted receipt",
        )
        assertEquals(
            welcomesBeforeBOk,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
            "Superseded replacement commit B must NOT deliver Dave's Welcome",
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitB.id)?.deletedAt)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitB.id)?.rejectedObligationBytes)
        assertFalse(dave.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())

        // Even an exact echo of superseded commit B must remain refused and not deliver Dave's Welcome.
        repository.saveNostrEvent(
            nostrEvent = commitB,
            relayURL = reqB.relayURL,
            synchronizationRelayURLs = listOf(reqB.relayURL),
            level = 0,
            activeKeyPair = alice,
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqB.id)?.status,
        )
        assertEquals(
            welcomesBeforeBOk,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
        )
    }

    @Test
    fun `Low-4 - terminalBroadcastRequestIds emits on echo reconciliation and getInFlightBroadcastNostrEventRequestIds tracks pending and processing`() = runBlocking {
        val eventId = "3333aaaa".padEnd(64, '0')
        val (event, _, requests) = seedRoomAndOutboundMessage(
            eventId = eventId,
            relays = listOf(
                "wss://relay.twentyone.ist/" to BroadcastStatus.FAILED,
                "wss://pending.example/" to BroadcastStatus.PENDING,
                "wss://processing.example/" to BroadcastStatus.PROCESSING,
            ),
        )
        val inFlight = repository.getInFlightBroadcastNostrEventRequestIds()
        assertEquals(setOf(requests[1].id, requests[2].id), inFlight)

        val terminalIds = mutableListOf<Long>()
        val collector = launch(Dispatchers.Default) {
            repository.terminalBroadcastRequestIds.collect { id ->
                synchronized(terminalIds) { terminalIds += id }
            }
        }
        try {
            kotlinx.coroutines.delay(25)
            repository.saveNostrEvent(
                nostrEvent = event,
                relayURL = "wss://relay.twentyone.ist",
                synchronizationRelayURLs = listOf("wss://relay.twentyone.ist"),
                level = 0,
                activeKeyPair = keyPair,
            )
            kotlinx.coroutines.delay(25)
            assertTrue(
                requests[0].id in synchronized(terminalIds) { terminalIds.toList() },
                "Echo reconciliation must emit terminalBroadcastRequestIds so FailedBroadcastRetryTracker clears immediately",
            )
        } finally {
            collector.cancel()
        }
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

    @Test
    fun `M9 - crash after ordinary confirmPublished before receipt resumes without false supersession and Welcome retries survive a later epoch advance`(): Unit = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'e')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        assertIs<MarmotGroupCreation.Outcome.Created>(
            MarmotGroupCreation.create(
                database = database,
                chatRepository = chatRepository,
                groupId = mlsRoomId,
                name = "m9-crash-resume-room",
                purpose = "Test P1 #8 and P1 #9",
                adminPublicKeys = setOf(alicePub),
                minimumAdmins = null,
                userPublicKey = alicePub,
                keyPair = alice,
                profile = MarmotProfile.CURRENT,
            )
        )
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)
        assertEquals(1L, database.chatRoomDao().findChatRoomById(mlsRoomId)!!.chatRoom.toMlsGroup()!!.epoch)

        // Invite Charlie (commit A, epoch 1 -> 2).
        val charlie = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charlie.pubKey.toHexKey(), makePeerPackage(charlie))
        val commitA = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charlie.pubKey.toHexKey()
            }
        val reqsA = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitA.id)

        // P1 #8: Inject a failure on BroadcastNostrEventReceipt insert so ordinary confirmPublished
        // installs state + deletes the gate obligation + stamps confirmedAt, then fails BEFORE
        // any receipt or Welcome is written.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_receipt_once " +
                    "BEFORE INSERT ON BroadcastNostrEventReceipt " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-crash-after-confirm-before-receipt'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            repository.broadcastProcessed(reqsA.first(), BroadcastStatus.PUBLISHED)
        }
        // State is at epoch 2, gate obligation is gone, no receipt exists, yet confirmedAt IS durably set!
        assertEquals(2L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)
        assertFalse(database.broadcastNostrEventReceiptDao().hasAcceptedReceiptForEvent(commitA.id))
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.confirmedAt)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.deletedAt)

        // Drop the receipt failure, but now inject a transient Welcome failure so receipt writes
        // while Welcome still fails (setting up P1 #9!).
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_receipt_once") { it.step() }
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_welcome_p9 " +
                    "BEFORE INSERT ON GiftWrapPayload " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-welcome-failure-p9'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            repository.broadcastProcessed(reqsA.first(), BroadcastStatus.PUBLISHED)
        }
        assertTrue(database.broadcastNostrEventReceiptDao().hasAcceptedReceiptForEvent(commitA.id))
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.deletedAt)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.viewedAt)

        // P1 #9: Now commit B validly invites Dave (advancing epoch 2 -> 3) BEFORE commit A's
        // Welcome retry runs!
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_welcome_p9") { it.step() }
        }
        val dave = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, dave.pubKey.toHexKey(), makePeerPackage(dave))
        val commitB = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == dave.pubKey.toHexKey()
            }
        val reqB = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitB.id).first()
        repository.broadcastProcessed(reqB, BroadcastStatus.PUBLISHED)
        assertEquals(3L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)

        // Now retry commit A's OK while live group is already at epoch 3 (commit A is B's accepted ancestor):
        // MUST NOT falsely mark A superseded; MUST deliver Charlie's Welcome and mark A PUBLISHED!
        repository.broadcastProcessed(reqsA.first(), BroadcastStatus.PUBLISHED)
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqsA.first().id)?.status,
            "Accepted commit A must complete Welcome delivery and become PUBLISHED even after commit B advanced epoch to 3",
        )
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.deletedAt)
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.viewedAt)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.rejectedObligationBytes)
        val totalWelcomes = database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 }
        assertEquals(3, totalWelcomes, "All 3 Welcomes (Bob, Dave, and resumed Charlie) must be queued")
    }

    @Test
    fun `M9 - late OK after live group advanced refuses stale confirmPublished and concurrent storeNostrEvent plus confirmPublished does not deadlock`(): Unit = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'f')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        assertIs<MarmotGroupCreation.Outcome.Created>(
            MarmotGroupCreation.create(
                database = database,
                chatRepository = chatRepository,
                groupId = mlsRoomId,
                name = "m9-stale-confirm-deadlock-room",
                purpose = "Test P1 #6 and P1 #7",
                adminPublicKeys = setOf(alicePub),
                minimumAdmins = null,
                userPublicKey = alicePub,
                keyPair = alice,
                profile = MarmotProfile.CURRENT,
            )
        )
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)

        // Stage commit A (invites Charlie, epoch 1 -> 2), leaving A pending in gate.
        val charlie = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charlie.pubKey.toHexKey(), makePeerPackage(charlie))
        val commitA = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charlie.pubKey.toHexKey()
            }
        val reqA = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitA.id).first()

        // Simulate another branch B advancing the live group (epoch 1 -> 2, inviting Dave) BEFORE A's OK arrives.
        val dave = KeyPair()
        val stagedB = database.marmotEngine.groupManager.stageAddMember(routingId, makePeerPackage(dave).tlsEncodedMarmotKeyPackage)
        database.marmotEngine.groupManager.installState(routingId, stagedB.pendingState)
        assertEquals(2L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)
        assertTrue(dave.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())

        // P1 #6 + P1 #7: Run a Room @Transaction storeNostrEvent concurrently with late OK for stale commit A.
        // Must complete without ABBA deadlock AND refuse to overwrite live Dave state with stale Charlie state!
        val syntheticEvent = NostrEvent(
            id = "9999dead".padEnd(64, '1'),
            pubKey = alicePub,
            kind = 1,
            tags = emptyArray(),
            content = "concurrent-tx-check",
            sig = "0".repeat(128),
        )
        kotlinx.coroutines.withTimeout(10.seconds) {
            val j1 = launch(Dispatchers.IO) {
                repeat(10) { i ->
                    repository.saveNostrEvent(
                        nostrEvent = syntheticEvent.copy(id = "9999de%02x".format(i).padEnd(64, '1')),
                        relayURL = reqA.relayURL,
                        synchronizationRelayURLs = listOf(reqA.relayURL),
                        level = 0,
                        activeKeyPair = alice,
                    )
                }
            }
            val j2 = launch(Dispatchers.IO) {
                repository.broadcastProcessed(reqA, BroadcastStatus.PUBLISHED)
            }
            j1.join()
            j2.join()
        }

        // Live group MUST still have Dave (not overwritten by stale commit A / Charlie)!
        assertTrue(dave.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())
        assertFalse(charlie.pubKey.toHexKey() in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqA.id)?.status,
            "Stale commit A whose live GroupContext diverged must become REJECTED, never PUBLISHED",
        )
        assertFalse(database.broadcastNostrEventReceiptDao().hasAcceptedReceiptForEvent(commitA.id))
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.deletedAt)
        assertTrue(database.marmotEngine.gate.canPrepareLocalCommit(routingId), "Stale obligation must be released from gate")
    }

    @Test
    fun `M9 - legacy schema-58 accepted receipt still resolves pending obligation and confirmed side effects replay after later epoch advance`(): Unit = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'a')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        assertIs<MarmotGroupCreation.Outcome.Created>(
            MarmotGroupCreation.create(
                database = database,
                chatRepository = chatRepository,
                groupId = mlsRoomId,
                name = "m9-legacy-upgrade-side-effects-room",
                purpose = "Test Round 3 P1 #2 and P1 #3",
                adminPublicKeys = setOf(alicePub),
                minimumAdmins = null,
                userPublicKey = alicePub,
                keyPair = alice,
                profile = MarmotProfile.CURRENT,
            )
        )
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)
        assertEquals(1L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)

        // 1. Round 3 P1 #2: Stage commit A (invites Charlie, epoch 1 -> 2), then simulate a legacy
        //    schema-58 crash where an accepted receipt ALREADY exists while the gate obligation is
        //    still pending and confirmedAt == null.
        val charlie = KeyPair()
        val charliePub = charlie.pubKey.toHexKey()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charliePub, makePeerPackage(charlie))
        val commitA = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charliePub
            }
        val reqA = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitA.id).first()

        // Seed pre-existing accepted receipt before confirmPublished ran (schema 58 crash state).
        database.broadcastNostrEventReceiptDao().upsert(
            BroadcastNostrEventReceipt(
                nostrEventId = commitA.id,
                unsignedNostrEventId = reqA.unsignedNostrEventId,
                isAccepted = true,
                relayURL = reqA.relayURL,
            )
        )
        assertEquals(1L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.confirmedAt)
        assertFalse(database.marmotEngine.gate.canPrepareLocalCommit(routingId))

        // Inject transient Welcome failure so commit A installs + stamps confirmedAt + retains
        // rejectedObligationBytes, leaving Welcome & side-effect replay pending for step 2.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_r3_welcome_once " +
                    "BEFORE INSERT ON GiftWrapPayload " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-r3-welcome-fail'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            repository.broadcastProcessed(reqA, BroadcastStatus.PUBLISHED)
        }
        // Pending obligation MUST have been resolved despite the pre-existing legacy receipt!
        assertEquals(2L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)
        assertTrue(database.marmotEngine.gate.canPrepareLocalCommit(routingId))
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.confirmedAt)
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.rejectedObligationBytes)

        // 2. Round 3 P1 #3: Simulate commit A having crashed before membership side effects ran
        //    (remove Charlie's Participant row), then let commit B validly advance epoch 2 -> 3
        //    (inviting Dave). When commit A retries, replayConfirmedSideEffects MUST still run
        //    applyConfirmedCommitSideEffects (reconciling Charlie's Participant row) before scrubbing!
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_r3_welcome_once") { it.step() }
        }
        val dave = KeyPair()
        val davePub = dave.pubKey.toHexKey()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, davePub, makePeerPackage(dave))
        val commitB = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == davePub
            }
        val reqB = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitB.id).first()
        repository.broadcastProcessed(reqB, BroadcastStatus.PUBLISHED)
        assertEquals(3L, database.marmotEngine.groupManager.getGroup(routingId)!!.epoch)

        // Remove Charlie's Participant row to prove commit A's confirmed side-effect replay runs
        // even when live epoch (3) has moved past commit A's pending epoch (2).
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "DELETE FROM Participant WHERE chatRoomId = ? AND participantPublicKey = ?"
            ) { stmt ->
                stmt.bindText(1, mlsRoomId)
                stmt.bindText(2, charliePub)
                stmt.step()
            }
        }
        assertFalse(
            database.participantDao().findParticipantsByChatRoomId(mlsRoomId).any { it.participantPublicKey == charliePub },
            "Precondition: Charlie participant row removed before replay",
        )

        // Retry commit A at epoch 3: must replay side effects (restoring Charlie's Participant row),
        // deliver Charlie's Welcome, scrub A's snapshot, and mark reqA PUBLISHED!
        repository.broadcastProcessed(reqA, BroadcastStatus.PUBLISHED)
        assertEquals(
            BroadcastStatus.PUBLISHED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqA.id)?.status,
        )
        assertTrue(
            database.participantDao().findParticipantsByChatRoomId(mlsRoomId).any { it.participantPublicKey == charliePub },
            "Confirmed side-effect replay must still reconcile membership even after a later commit advanced the epoch",
        )
        assertNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.rejectedObligationBytes)
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.viewedAt)
    }

    @Test
    fun `M9 - legacy schema-58 receipt never resurrects a superseded commit on later echo and stale replay preserves newer follow-up`(): Unit = runBlocking {
        val chatRepository = DatabaseChatRepository(database, CoroutineScope(Dispatchers.Default))
        val alice = KeyPair()
        val alicePub = alice.pubKey.toHexKey()
        val mlsRoomId = SharedKeyDerivation.marmotGroupId("02" + KeyPair().pubKey.toHexKey())

        suspend fun seedMemberProfile(pub: String) {
            val evId = pub.take(32).padEnd(64, 'c')
            database.nostrEventDao().upsert(
                NostrEvent(id = evId, pubKey = pub, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            database.profileDao().upsert(Profile(publicKey = pub, userName = pub.take(8), nostrEventId = evId))
        }
        suspend fun makePeerPackage(peer: KeyPair): MarmotKeyPackage {
            val pub = peer.pubKey.toHexKey()
            seedMemberProfile(pub)
            val kp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
            return MarmotKeyPackage(
                id = pub,
                publicKey = pub,
                tlsEncodedMarmotKeyPackage = kp.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
        }

        seedMemberProfile(alicePub)
        assertIs<MarmotGroupCreation.Outcome.Created>(
            MarmotGroupCreation.create(
                database = database,
                chatRepository = chatRepository,
                groupId = mlsRoomId,
                name = "m9-no-resurrect-room",
                purpose = "Test Round 4 P1 #2 and follow-up preservation",
                adminPublicKeys = setOf(alicePub),
                minimumAdmins = null,
                userPublicKey = alicePub,
                keyPair = alice,
                profile = MarmotProfile.CURRENT,
            )
        )
        val bob = KeyPair()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, bob.pubKey.toHexKey(), makePeerPackage(bob))
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(mlsRoomId)

        // 1. Stage commit A (invites Charlie, epoch 1 -> 2) and seed a legacy schema-58 accepted
        //    receipt without installation (confirmedAt == null, live group still at epoch 1).
        val charlie = KeyPair()
        val charliePub = charlie.pubKey.toHexKey()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, charliePub, makePeerPackage(charlie))
        val commitA = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == charliePub
            }
        val reqA = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitA.id).first()
        database.broadcastNostrEventReceiptDao().upsert(
            BroadcastNostrEventReceipt(
                nostrEventId = commitA.id,
                unsignedNostrEventId = reqA.unsignedNostrEventId,
                isAccepted = true,
                relayURL = reqA.relayURL,
            )
        )

        // Advance live state onto another branch B (invites Dave) BEFORE A's upgraded OK arrives.
        val dave = KeyPair()
        val davePub = dave.pubKey.toHexKey()
        val stagedB = database.marmotEngine.groupManager.stageAddMember(routingId, makePeerPackage(dave).tlsEncodedMarmotKeyPackage)
        database.marmotEngine.groupManager.installState(routingId, stagedB.pendingState)
        assertTrue(davePub in database.marmotEngine.groupManager.getGroup(routingId)!!.currentMemberIdentities())

        // First upgraded OK for A: resolves pending obligation -> NOT_APPLICABLE -> marks A superseded (deletedAt != null).
        val welcomesBefore = database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 }
        repository.broadcastProcessed(reqA, BroadcastStatus.PUBLISHED)
        assertEquals(BroadcastStatus.REJECTED, database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqA.id)?.status)
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitA.id)?.deletedAt)

        // Subsequent exact relay echo of A MUST hit deletedAt BEFORE the legacy accepted receipt
        // and stay REJECTED with no Welcome delivered!
        repository.saveNostrEvent(
            nostrEvent = commitA,
            relayURL = reqA.relayURL,
            synchronizationRelayURLs = listOf(reqA.relayURL),
            level = 0,
            activeKeyPair = alice,
        )
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqA.id)?.status,
            "Legacy accepted receipt must NEVER resurrect an already-superseded commit on exact echo",
        )
        assertEquals(
            welcomesBefore,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
            "Superseded commit A must NOT queue Charlie's Welcome on later echo",
        )

        // 2. Verify obligation-scoped follow-ups:
        //    (a) Stale replay never consumes another obligation's follow-up, even when liveState
        //        still matches pendingState.
        //    (b) Transient failure in applyConfirmedCommitSideEffects OR inside the follow-up step()
        //        itself propagates (never swallowed) and retains the obligation-bound follow-up so
        //        retry succeeds and consumes it only after successful execution.
        val staleObligation = database.marmotEngine.gate.prepare(
            groupId = routingId,
            staged = stagedB,
            outboundBytes = stagedB.result.framedCommitBytes,
            recipientScope = listOf(reqA.relayURL),
        )
        val staleObligationBytes = staleObligation.encodeTls()
        var otherFollowUpRan = false
        database.marmotEngine.registerFollowUp("other-obligation-id") { otherFollowUpRan = true }
        var ownFollowUpAttempts = 0
        var ownFollowUpSucceeded = 0
        var failFollowUpOnce = true
        database.marmotEngine.registerFollowUp(staleObligation.obligationId) {
            ownFollowUpAttempts += 1
            if (failFollowUpOnce) {
                failFollowUpOnce = false
                throw IllegalStateException("simulated-follow-up-step-failure")
            }
            ownFollowUpSucceeded += 1
        }

        // Inject a failure during Participant upsert inside applyConfirmedCommitSideEffects so
        // replayConfirmedSideEffects fails BEFORE invoking or consuming staleObligation's follow-up.
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "DELETE FROM Participant WHERE chatRoomId = ? AND participantPublicKey = ?"
            ) { stmt ->
                stmt.bindText(1, mlsRoomId)
                stmt.bindText(2, davePub)
                stmt.step()
            }
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_participant_once " +
                    "BEFORE INSERT ON Participant " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-side-effect-failure'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            database.marmotEngine.replayConfirmedSideEffects(staleObligationBytes)
        }
        assertEquals(0, ownFollowUpAttempts, "Failed side effects must NOT invoke or consume the follow-up yet")
        assertFalse(otherFollowUpRan, "Must never touch another obligation's follow-up")

        // Drop the trigger and retry replay: side effects succeed, then the follow-up step() itself
        // throws on its first attempt. Failure MUST propagate and MUST retain the callback for retry.
        database.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_participant_once") { it.step() }
        }
        assertFailsWith<IllegalStateException> {
            database.marmotEngine.replayConfirmedSideEffects(staleObligationBytes)
        }
        assertEquals(1, ownFollowUpAttempts, "Follow-up step() should have been attempted once")
        assertEquals(0, ownFollowUpSucceeded, "Follow-up step() threw on its first attempt")
        assertFalse(otherFollowUpRan, "Other obligation's follow-up must remain untouched")

        // Second retry executes the retained follow-up cleanly and consumes it only after success!
        database.marmotEngine.replayConfirmedSideEffects(staleObligationBytes)
        assertEquals(2, ownFollowUpAttempts, "Retained follow-up must be retried after transient callback failure")
        assertEquals(1, ownFollowUpSucceeded, "Retained follow-up must succeed on retry")
        assertFalse(otherFollowUpRan, "Other obligation's follow-up must remain untouched")

        // Repeating replay at the SAME epoch must NOT invoke the already-consumed follow-up again.
        database.marmotEngine.replayConfirmedSideEffects(staleObligationBytes)
        assertEquals(2, ownFollowUpAttempts)
        assertEquals(1, ownFollowUpSucceeded)

        // Advance group one more epoch and replay again: must remain idempotent and never touch otherFollowUp.
        val erin = KeyPair()
        val stagedC = database.marmotEngine.groupManager.stageAddMember(routingId, makePeerPackage(erin).tlsEncodedMarmotKeyPackage)
        database.marmotEngine.groupManager.installState(routingId, stagedC.pendingState)
        database.marmotEngine.replayConfirmedSideEffects(staleObligationBytes)
        assertEquals(2, ownFollowUpAttempts)
        assertEquals(1, ownFollowUpSucceeded)
        assertFalse(otherFollowUpRan)
        database.marmotEngine.cancelFollowUp("other-obligation-id")
        database.marmotEngine.discardRejected(staleObligation.obligationId)

        // 3. Round 5 P1 #5: Obligation-bearing row with ONLY a bare legacy schema-58 accepted
        //    receipt (no confirmedAt, no viewedAt, no pending obligation, no recovery snapshot)
        //    must fail closed as SUPERSEDED rather than delivering Welcome at prior MLS state.
        val frank = KeyPair()
        val frankPub = frank.pubKey.toHexKey()
        chatRepository.inviteMember(database.chatRoomDao().findChatRoomById(mlsRoomId)!!, frankPub, makePeerPackage(frank))
        val commitF = database.nostrEventDao()
            .getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 30)
            .filter { it.kind == GroupEvent.KIND }
            .single { ev ->
                database.marmotCommitResultDao().getMarmotCommitRequestById(ev.id)?.peerKeyPackageEventId == frankPub
            }
        val commitFRow = database.marmotCommitResultDao().getMarmotCommitRequestById(commitF.id)!!
        val reqF = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitF.id).first()
        // Seed bare legacy accepted receipt, then discard the gate obligation without retaining a snapshot
        // (reproducing schema-58 receipt -> crash -> terminal rejection before upgrade).
        database.broadcastNostrEventReceiptDao().upsert(
            BroadcastNostrEventReceipt(
                nostrEventId = commitF.id,
                unsignedNostrEventId = reqF.unsignedNostrEventId,
                isAccepted = true,
                relayURL = reqF.relayURL,
            )
        )
        database.marmotEngine.discardRejected(commitFRow.obligationId!!)
        val welcomesBeforeF = database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 }
        repository.broadcastProcessed(reqF, BroadcastStatus.PUBLISHED)
        assertEquals(
            BroadcastStatus.REJECTED,
            database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqF.id)?.status,
            "Bare legacy accepted receipt without installation/recovery evidence must fail closed as REJECTED",
        )
        assertNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(commitF.id)?.deletedAt)
        assertEquals(
            welcomesBeforeF,
            database.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.chatRoomId == mlsRoomId && it.kind == 444 },
            "Uninstalled obligation-bearing commit with bare legacy receipt must NOT queue Welcome",
        )

        // 4. Round 8 P1 #3: Established AddMember (both direct inviteMemberToChatRoom and batched
        //    addMembersToChatRoom) must roll back durable obligation + in-memory gate + partial
        //    rows when BroadcastNostrEventRequest insert fails.
        val grace = KeyPair()
        val gracePub = grace.pubKey.toHexKey()
        val heidi = KeyPair()
        val heidiPub = heidi.pubKey.toHexKey()
        val requestsBeforeAddFail = database.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size
        database.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_add_member_broadcast " +
                    "BEFORE INSERT ON BroadcastNostrEventRequest " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-add-member-broadcast-failure'); END"
            ) { it.step() }
        }
        try {
            val participantsBeforeAddFail = database.chatRoomDao().findChatRoomById(mlsRoomId)!!
                .localParticipants.map { it.participant.participantPublicKey }.toSet()
            assertFailsWith<Throwable> {
                database.marmotOutboundDao().inviteMemberToChatRoom(
                    localChatRoom = database.chatRoomDao().findChatRoomById(mlsRoomId)!!,
                    peerPublicKey = gracePub,
                    peerKeyPackage = makePeerPackage(grace),
                )
            }
            assertTrue(
                database.marmotPublishObligationDao().getAll().isEmpty(),
                "Direct established inviteMemberToChatRoom failure must roll back durable obligation",
            )
            assertTrue(
                database.marmotEngine.gate.canPrepareLocalCommit(routingId),
                "Direct established inviteMemberToChatRoom failure must roll back in-memory gate",
            )
            assertEquals(
                requestsBeforeAddFail,
                database.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size,
            )
            assertEquals(
                participantsBeforeAddFail,
                database.chatRoomDao().findChatRoomById(mlsRoomId)!!
                    .localParticipants.map { it.participant.participantPublicKey }.toSet(),
                "Direct established inviteMemberToChatRoom failure must roll back partial Participant row",
            )

            val notAdded = database.marmotOutboundDao().addMembersToChatRoom(
                localChatRoom = database.chatRoomDao().findChatRoomById(mlsRoomId)!!,
                peers = listOf(heidiPub to makePeerPackage(heidi)),
            )
            assertEquals(listOf(heidiPub), notAdded, "Batched addMembersToChatRoom must report failed invitee")
            assertTrue(
                database.marmotPublishObligationDao().getAll().isEmpty(),
                "Batched addMembersToChatRoom failure must leave zero orphaned durable obligations",
            )
            assertTrue(
                database.marmotEngine.gate.canPrepareLocalCommit(routingId),
                "Batched addMembersToChatRoom failure must leave in-memory gate un-wedged",
            )
            assertEquals(
                requestsBeforeAddFail,
                database.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size,
            )
            assertEquals(
                participantsBeforeAddFail,
                database.chatRoomDao().findChatRoomById(mlsRoomId)!!
                    .localParticipants.map { it.participant.participantPublicKey }.toSet(),
                "Batched addMembersToChatRoom failure must roll back partial Participant row",
            )
        } finally {
            database.useWriterConnection { conn ->
                conn.usePrepared("DROP TRIGGER temp.fail_add_member_broadcast") { it.step() }
            }
        }
        // Retry direct inviteMemberToChatRoom after fault clears: must succeed cleanly without gate wedge.
        database.marmotOutboundDao().inviteMemberToChatRoom(
            localChatRoom = database.chatRoomDao().findChatRoomById(mlsRoomId)!!,
            peerPublicKey = gracePub,
            peerKeyPackage = makePeerPackage(grace),
        )
        assertTrue(
            database.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size > requestsBeforeAddFail,
            "Retry after AddMember rollback must enqueue broadcast request cleanly",
        )
        assertEquals(1, database.marmotPublishObligationDao().getAll().size)
    }
}
