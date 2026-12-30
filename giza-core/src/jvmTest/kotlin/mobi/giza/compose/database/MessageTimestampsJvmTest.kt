package mobi.giza.compose.database

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GiftWrapSeal
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MessageTime

/**
 * A line is dated when its author sent it, never when this device received it
 * (docs/message-timestamps.md, Phase 0). `createdAt` is the rumor's or inner event's
 * own `created_at`; `savedAt` is arrival. These pin the paths that were already right.
 */
class MessageTimestampsJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val me = KeyPair()
    private val meHex = me.pubKey.toHexKey()
    private val peerSigner = NostrSignerSync(KeyPair())
    private val peerHex = peerSigner.pubKey

    /** Three hours before this test ran: far enough that arrival time can never be mistaken for it. */
    private val sentAt: Long = Clock.System.now().minus(3.hours).epochSeconds

    private suspend fun seedProfile(publicKey: String) {
        val anchor = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(
            NostrEvent(id = anchor, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = anchor))
    }

    @Test
    fun `an inbound NIP-17 message is dated by its rumor, not its fuzzed seal`() = runBlocking {
        seedProfile(meHex)
        seedProfile(peerHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))

        val rumor = MarmotDirectMessage.rumor(peerHex, ChatMessageEvent.KIND, sentAt, arrayOf(arrayOf("p", meHex)), "hello")
        // NIP-59 fuzzes the seal by up to two days; two days exactly is the worst case.
        val fuzzedAt = sentAt - 2.days.inWholeSeconds
        val seal = peerSigner.signNormal<SealEvent>(
            createdAt = fuzzedAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = peerSigner.nip44Encrypt(rumor.toJson(), meHex),
        )

        val payload = assertNotNull(
            GiftWrapSeal(
                id = seal.id,
                publicKey = seal.pubKey,
                content = seal.content,
                tags = seal.tags,
                createdAt = Instant.fromEpochSeconds(seal.createdAt),
                signature = seal.sig,
            ).decryptGiftWrapPayload(me.privKey!!),
        )
        assertEquals(Instant.fromEpochSeconds(sentAt), payload.createdAt, "the payload carries the rumor's time")
        assertEquals(room.chatRoom.id, payload.chatRoomId)

        // The seal row is not under test; the payload stands alone, as Nip17SelfHistoryReconciliationJvmTest files it.
        val filed = payload.copy(giftWrapSealId = null)
        db.giftWrapPayloadDao().upsert(filed)
        db.nostrDao().persistInboundChatMessage(filed, me)

        val line = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single().chatMessage
        assertEquals(Instant.fromEpochSeconds(sentAt), line.createdAt, "the line shows when it was sent")
        assertTrue(line.savedAt - line.createdAt >= 2.hours, "savedAt is when this device stored it")
    }

    @Test
    fun `an inbound Marmot message is dated by its inner event, not the outer kind 445`() = runBlocking {
        val chatRoomId = "7a11".repeat(16)
        val groupEventId = "%064x".format(4045)
        // Published late: queued offline at sentAt, sent now.
        val publishedAt = Clock.System.now().epochSeconds

        db.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId, pubKey = peerHex, kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", chatRoomId)), content = "ciphertext", sig = "0".repeat(128),
            )
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId, userPublicKey = meHex, publicKey = peerHex, chatRoomId = chatRoomId,
                signature = "0".repeat(128), encryptedContent = "ciphertext", expiresAt = null,
                createdAt = Instant.fromEpochSeconds(publishedAt),
            )
        )
        val inner = MarmotDirectMessage.rumor(peerHex, ChatEvent.KIND, sentAt, emptyArray(), "written offline")

        val line = assertNotNull(
            ChatMessage.fromGroupEventResult(
                database = db,
                activeKeyPair = me,
                groupEvent = GroupEvent(
                    id = groupEventId, pubKey = peerHex, createdAt = publishedAt,
                    tags = arrayOf(arrayOf("h", chatRoomId)), content = "ciphertext", sig = "0".repeat(128),
                ),
                groupEventResult = GroupEventResult.ApplicationMessage(
                    groupId = chatRoomId, innerEventJson = inner.toJson(), senderLeafIndex = 1, epoch = 1,
                ),
                senderIdentity = peerHex,
            )
        )

        assertEquals(Instant.fromEpochSeconds(sentAt), line.createdAt)
    }

    /** Phase 3 (F5): a sender whose clock runs a day fast is held to arrival plus the skew. */
    @Test
    fun `an inbound NIP-17 message dated a day ahead is held back to the skew`() = runBlocking {
        seedProfile(meHex)
        seedProfile(peerHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
        val aDayAhead = Clock.System.now().epochSeconds + 1.days.inWholeSeconds
        val rumor = MarmotDirectMessage.rumor(peerHex, ChatMessageEvent.KIND, aDayAhead, arrayOf(arrayOf("p", meHex)), "from the future")
        val payload = GiftWrapPayload(
            id = rumor.id, publicKey = peerHex, chatRoomId = room.chatRoom.id, kind = rumor.kind,
            tags = rumor.tags, content = rumor.content, createdAt = Instant.fromEpochSeconds(aDayAhead),
        )
        db.giftWrapPayloadDao().upsert(payload)

        val before = Clock.System.now()
        db.nostrDao().persistInboundChatMessage(payload, me)

        val line = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single().chatMessage
        assertTrue(line.createdAt <= Clock.System.now() + MessageTime.MAX_FUTURE_SKEW_SECONDS.seconds, "believed: ${line.createdAt}")
        assertTrue(line.createdAt >= before, "held back too far: ${line.createdAt}")
        assertEquals(Instant.fromEpochSeconds(aDayAhead), db.giftWrapPayloadDao().getById(payload.id)?.createdAt, "the rumor keeps its claim")
    }

    /** Phase 3 (F4): a direct message for somebody else, its wrap fuzzed two days back, sits where it was published. */
    @Test
    fun `an unreadable direct message under a fuzzed wrap is dated when it was published`() = runBlocking {
        val chatRoomId = "d1ec".repeat(16)
        val groupEventId = "%064x".format(4046)
        val publishedAt = Clock.System.now().epochSeconds - 60
        db.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId, pubKey = peerHex, kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", chatRoomId)), content = "ciphertext", sig = "0".repeat(128),
            )
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId, userPublicKey = meHex, publicKey = peerHex, chatRoomId = chatRoomId,
                signature = "0".repeat(128), encryptedContent = "ciphertext", expiresAt = null,
                createdAt = Instant.fromEpochSeconds(publishedAt),
            )
        )
        // For a third member, not this device; dated as NIP-59's default would, two days back.
        val wrap = MarmotDirectMessage.wrap(
            signer = peerSigner,
            recipientPublicKey = KeyPair().pubKey.toHexKey(),
            kind = ChatMessageEvent.KIND,
            createdAt = publishedAt - 2.days.inWholeSeconds,
            tags = emptyArray(),
            content = "not for you",
        )

        val line = assertNotNull(
            ChatMessage.fromGroupEventResult(
                database = db,
                activeKeyPair = me,
                groupEvent = GroupEvent(
                    id = groupEventId, pubKey = peerHex, createdAt = publishedAt,
                    tags = arrayOf(arrayOf("h", chatRoomId)), content = "ciphertext", sig = "0".repeat(128),
                ),
                groupEventResult = GroupEventResult.ApplicationMessage(
                    groupId = chatRoomId, innerEventJson = wrap.toJson(), senderLeafIndex = 1, epoch = 1,
                ),
                senderIdentity = peerHex,
            )
        )

        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, line.messageType)
        assertEquals("", line.content)
        assertEquals(Instant.fromEpochSeconds(publishedAt), line.createdAt)
    }

    @Test
    fun `a placeholder that resolves takes the time of what it resolved to`() {
        val placeholder = ChatMessage(
            senderPublicKey = peerHex,
            isUserMessage = false,
            giftWrapPayloadId = null,
            marmotGroupEventId = "%064x".format(1),
            marmotInnerEventId = null,
            chatRoomId = "room",
            content = "",
            messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
            createdAt = Instant.fromEpochSeconds(sentAt + 3.hours.inWholeSeconds),
        ).copy(id = 7)
        val resolved = placeholder.copy(
            id = 0,
            messageType = ChatMessage.TYPE_MESSAGE,
            content = "now readable",
            createdAt = Instant.fromEpochSeconds(sentAt),
        )

        val row = assertNotNull(ChatMessage.reconcileMarmotLine(fresh = resolved, existing = placeholder))

        assertEquals(7, row.id)
        assertEquals(Instant.fromEpochSeconds(sentAt), row.createdAt)
    }
}
