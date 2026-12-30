package mobi.giza.compose.nostr.media

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.managers.MarmotStandIn

/**
 * A NIP-17 file message (kind 15) is filed as a written one is: it can open a conversation, it
 * shows as a line with no words of its own, and its file is recorded to fetch.
 * docs/p2p-media-webtorrent.md, Phase 8.
 */
class FileMessageFilingJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val userKeys = KeyPair()
    private val aliceKeys = KeyPair()
    private val user = userKeys.pubKey.toHexKey()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val relay = "wss://relay.example"
    private val photo = Random(4).nextBytes(2_000)

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    /** Alice's kind-15 message carrying [photo] by torrent, wrapped to the user. Returns the wrap and the torrent's infohash. */
    private fun fileFromAlice(createdAt: Long): Pair<NostrEvent, String> {
        val sent = AttachmentCrypto.encryptForNip17(photo, "image/jpeg", "photo.jpg")
        val torrent = Torrents.build(sent.ciphertext, sent.ciphertextSha256)
        val template = ChatMessageEncryptedFileHeaderEvent.build(
            to = emptyList(), url = torrent.magnetUri, cipher = sent.nip17Cipher!!, mimeType = "image/jpeg",
            hash = sent.ciphertextSha256.toHexKey(), originalHash = sent.plaintextSha256.toHexKey(),
            magnetUri = torrent.magnetUri, torrentInfoHash = torrent.infoHashHex,
        )
        val tags = arrayOf(arrayOf("p", user)) + template.tags
        val rumor = RumorAssembler.assembleRumor(alice, EventTemplate(createdAt, ChatMessageEncryptedFileHeaderEvent.KIND, tags, template.content))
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
        ) to torrent.infoHashHex
    }

    @Test
    fun `a file message opens its conversation, shows as a line with no words, and its file is recorded`() = runBlocking {
        seedProfile(user)
        seedProfile(alice)
        val (wrap, infoHash) = fileFromAlice(Clock.System.now().epochSeconds)

        db.nostrDao().storeNostrEvent(nostrEvent = wrap, relayURL = relay, synchronizationRelayURLs = listOf(relay), level = 0, activeKeyPair = userKeys)

        val payload = db.giftWrapPayloadDao().getByKinds(listOf(ChatMessageEncryptedFileHeaderEvent.KIND)).single()
        assertNotNull(db.chatRoomDao().findChatRoomById(payload.chatRoomId), "the conversation was not filed")
        val line = assertNotNull(db.chatMessageDao().getChatMessagesByGiftWrapPayloadId(payload.id), "the message was not filed")
        assertEquals("", line.content, "the line showed the file's URL")
        assertEquals(alice, line.senderPublicKey)
        val attachment = db.chatAttachmentDao().getByMessage(payload.id).single()
        assertEquals(ChatAttachment.State.PENDING, attachment.state)
        assertEquals(infoHash, attachment.infoHash)
    }

    @Test
    fun `a file message this device sends is a line with no words, keyed as its file is`() = runBlocking {
        seedProfile(user)
        seedProfile(alice)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice)))
        val repository = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))

        val id = repository.sendAttachmentMessage(
            text = "magnet:?xt=urn:btih:" + "a".repeat(40),
            localChatRoom = room,
            messageType = ChatMessageEncryptedFileHeaderEvent.KIND,
            extraTags = emptyArray(),
        )

        val line = assertNotNull(db.chatMessageDao().getChatMessagesByGiftWrapPayloadId(id))
        assertEquals("", line.content)
        assertEquals("magnet:?xt=urn:btih:" + "a".repeat(40), db.giftWrapPayloadDao().getById(id)!!.content, "the rumor lost its URL")
    }

    @Test
    fun `recordGroupAttachments propagates DAO write failures while skipping malformed imeta tags`() = runBlocking<Unit> {
        seedProfile(user)
        seedProfile(alice)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice)))
        val sent = AttachmentCrypto.encryptForGroup(
            byteArrayOf(1, 2, 3), ByteArray(32) { 7 }, "application/octet-stream", "test.bin",
        )
        val validImeta = sent.imetaTag(MediaLocators.forSending(ByteArray(20) { 0x0a }, null))
        val groupEvent = com.vitorpamplona.quartz.nip01Core.core.Event(
            id = "f".repeat(64),
            pubKey = alice,
            createdAt = 1_800_000_000L,
            kind = com.vitorpamplona.quartz.nipC7Chats.ChatEvent.KIND,
            tags = arrayOf(validImeta),
            content = "",
            sig = "",
        )

        // Malformed imeta tag in a real room is skipped without throwing.
        val malformedEvent = com.vitorpamplona.quartz.nip01Core.core.Event(
            id = "e".repeat(64),
            pubKey = alice,
            createdAt = 1_800_000_000L,
            kind = com.vitorpamplona.quartz.nipC7Chats.ChatEvent.KIND,
            tags = arrayOf(arrayOf("imeta", "url not-valid")),
            content = "",
            sig = "",
        )
        db.nostrDao().recordGroupAttachments(room.chatRoom.id, malformedEvent, epoch = 1)
        kotlin.test.assertTrue(db.chatAttachmentDao().getByMessage(malformedEvent.id).isEmpty())

        // A DAO insert failure (FK violation for nonexistent room) propagates instead of silently dropping attachment rows.
        kotlin.test.assertFailsWith<Throwable> {
            db.nostrDao().recordGroupAttachments("nonexistent-room-id", groupEvent, epoch = 1)
        }
    }

    @Test
    fun `inbound NIP-17 file message rolls back atomically when attachment persistence fails`() = runBlocking<Unit> {
        seedProfile(user)
        seedProfile(alice)
        val (wrap, _) = fileFromAlice(Clock.System.now().epochSeconds)

        db.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TRIGGER abort_chat_attachment_insert BEFORE INSERT ON ChatAttachment " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated attachment write failure'); END",
            ) { it.step() }
        }
        try {
            assertFailsWith<Throwable> {
                db.nostrDao().storeNostrEvent(
                    nostrEvent = wrap,
                    relayURL = relay,
                    synchronizationRelayURLs = listOf(relay),
                    level = 0,
                    activeKeyPair = userKeys,
                )
            }
        } finally {
            db.useWriterConnection { conn ->
                conn.usePrepared("DROP TRIGGER IF EXISTS abort_chat_attachment_insert") { it.step() }
            }
        }

        assertTrue(db.giftWrapPayloadDao().getByKinds(listOf(ChatMessageEncryptedFileHeaderEvent.KIND)).isEmpty())
        assertNull(db.nostrEventDao().getNostrEventById(wrap.id))
        val attachmentCount = db.useWriterConnection { conn ->
            conn.usePrepared("SELECT COUNT(*) FROM ChatAttachment") { stmt ->
                check(stmt.step())
                stmt.getLong(0)
            }
        }
        assertEquals(0L, attachmentCount)
        val messageCount = db.useWriterConnection { conn ->
            conn.usePrepared("SELECT COUNT(*) FROM ChatMessage") { stmt ->
                check(stmt.step())
                stmt.getLong(0)
            }
        }
        assertEquals(0L, messageCount)
    }

    @Test
    fun `inbound Marmot file message rolls back atomically when attachment persistence fails`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val marmotRepo = DatabaseMarmotRepository(database = db, scope = scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            val standIn = MarmotStandIn()
            MarmotStandIn.seedProfile(db, user, "user")
            MarmotStandIn.seedProfile(db, standIn.hex, "standin")

            val routingId = standIn.createGroup("rollback-group")
            val roomId = standIn.inviteApp(db, marmotRepo, userKeys, routingId)
            val baselineCount = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).size

            val sent = AttachmentCrypto.encryptForGroup(
                photo, ByteArray(32) { 5 }, "image/jpeg", "group-photo.jpg",
            )
            val imeta = sent.imetaTag(MediaLocators.forSending(ByteArray(20) { 0x0b }, null))
            val rumor = RumorAssembler.assembleRumor<ChatEvent>(
                pubKey = standIn.hex,
                ev = EventTemplate(1_800_000_010L, ChatEvent.KIND, arrayOf(imeta), "photo caption"),
            )
            val groupEvent = standIn.outbound.buildGroupEventFromBytes(
                routingId,
                MarmotAppEvent.fromEvent(rumor).encodeToPayload(),
            ).signedEvent

            db.useWriterConnection { conn ->
                conn.usePrepared(
                    "CREATE TRIGGER abort_chat_attachment_insert BEFORE INSERT ON ChatAttachment " +
                        "BEGIN SELECT RAISE(ABORT, 'simulated attachment write failure'); END",
                ) { it.step() }
            }
            try {
                assertFailsWith<Throwable> {
                    MarmotStandIn.storeInApp(db, userKeys, groupEvent)
                }
            } finally {
                db.useWriterConnection { conn ->
                    conn.usePrepared("DROP TRIGGER IF EXISTS abort_chat_attachment_insert") { it.step() }
                }
            }

            assertTrue(db.chatAttachmentDao().getByMessage(rumor.id.lowercase()).isEmpty())
            assertNull(db.marmotInnerEventDao().getById(rumor.id))
            val messagesAfter = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(baselineCount, messagesAfter.size)
            assertTrue(messagesAfter.none { it.chatMessage.marmotInnerEventId == rumor.id })
        } finally {
            scope.cancelAndJoin()
        }
    }
}
