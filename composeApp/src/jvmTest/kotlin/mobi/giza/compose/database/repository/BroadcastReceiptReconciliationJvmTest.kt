package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Verifies broadcast delivery receipt reconciliation and failure-state invariants:
 * - Relay echo (live / sync) matching our stored signed event turns a timed-out `failed`
 *   broadcast into `published` and attaches the chat message receipt so the UI clock clears.
 * - A late timeout cannot regress an already-`published` row or emit duplicate receipts.
 * - Forged echoes with mismatched signature/content cannot spoof delivery.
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
