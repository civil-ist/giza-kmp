package mobi.giza.compose.nostr.media

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import io.ktor.client.HttpClient
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.network.relays.EventPublishTransport

/**
 * What the runtime refuses before it touches the engine, and how a file that found no source is
 * asked for again. docs/p2p-media-webtorrent.md, Phase 8. The engine's own transfers are
 * `WebTorrentOverNostrJvmTest`'s.
 */
class MediaRuntimeJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val http = HttpClient()

    @AfterTest
    fun close() {
        db.close()
        http.close()
    }

    private val user = KeyPair().pubKey.toHexKey()
    private val alice = KeyPair().pubKey.toHexKey()

    private val runtime = MediaRuntime(
        database = db,
        chatRepository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined)),
        publishTransport = { error("nothing is published here") },
        directory = "/nonexistent",
        scope = CoroutineScope(Dispatchers.Unconfined),
        http = http,
        describeImage = mobi.giza.compose.ui.platform.ComposePresentationServices::describeImage,
    )

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    private suspend fun room() = run {
        seedProfile(user)
        seedProfile(alice)
        assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice)))
    }

    @Test
    fun `a file Giza would not fetch automatically is not sent, and nor is an empty one`() = runBlocking<Unit> {
        val room = room()
        val tooLarge = ByteArray((MediaLifetimes.AUTO_FETCH_MAX_BYTES + 1).toInt())
        assertFailsWith<AttachmentSender.CannotSend> { runtime.send(room, OutgoingFile(tooLarge, "big.bin", "application/octet-stream"), "") }
        assertFailsWith<AttachmentSender.CannotSend> { runtime.send(room, OutgoingFile(ByteArray(0), "empty.bin", "application/octet-stream"), "") }
        assertTrue(db.giftWrapPayloadDao().getByKinds(listOf(15)).isEmpty(), "a refused file still queued a message")
    }

    @Test
    fun `nothing is sent while no engine runs for the room's identity`() = runBlocking<Unit> {
        val room = room()
        val refusal = assertFailsWith<AttachmentSender.CannotSend> {
            runtime.send(room, OutgoingFile(ByteArray(10), "note.txt", "text/plain"), "")
        }
        assertEquals("files are not running for this profile", refusal.message)
    }

    @Test
    fun `a file that found no source is asked for again`() = runBlocking {
        val room = room()
        val attachment = ChatAttachment(
            messageEventId = "e".repeat(64), position = 0, chatRoomId = room.chatRoom.id, isOwn = false,
            scheme = ChatAttachment.Scheme.NIP17_AES_GCM, mediaType = "image/jpeg", filename = "p.jpg",
            plaintextSha256 = "1".repeat(64), ciphertextSha256 = "2".repeat(64), nonceHex = "3".repeat(24),
            state = ChatAttachment.State.UNAVAILABLE, sentAt = Instant.fromEpochSeconds(1_800_000_000),
        )
        db.chatAttachmentDao().upsert(attachment)

        runtime.retry(attachment)
        assertEquals(ChatAttachment.State.PENDING, db.chatAttachmentDao().getByMessage(attachment.messageEventId).single().state)

        db.chatAttachmentDao().setState(attachment.messageEventId, 0, ChatAttachment.State.UNAVAILABLE, null)
        assertEquals(1, db.chatAttachmentDao().requeueUnavailable())
        assertEquals(ChatAttachment.State.PENDING, db.chatAttachmentDao().getByMessage(attachment.messageEventId).single().state)
    }

    @Test
    fun `a fetch cut off when the process stopped is fetched again when files start`() = runBlocking {
        val room = room()
        val attachment = ChatAttachment(
            messageEventId = "f".repeat(64), position = 0, chatRoomId = room.chatRoom.id, isOwn = false,
            scheme = ChatAttachment.Scheme.NIP17_AES_GCM, mediaType = "image/jpeg", filename = "p.jpg",
            plaintextSha256 = "1".repeat(64), ciphertextSha256 = "2".repeat(64), nonceHex = "3".repeat(24),
            state = ChatAttachment.State.FETCHING, sentAt = Instant.fromEpochSeconds(1_800_000_000),
        )
        db.chatAttachmentDao().upsert(attachment)
        db.chatAttachmentDao().upsert(attachment.copy(messageEventId = "9".repeat(64), removalStartedAt = Instant.fromEpochSeconds(1)))

        runtime.resumeInterrupted()

        assertEquals(ChatAttachment.State.PENDING, db.chatAttachmentDao().getByMessage(attachment.messageEventId).single().state)
        assertEquals(ChatAttachment.State.FETCHING, db.chatAttachmentDao().getByMessage("9".repeat(64)).single().state, "a row being removed was queued again")
    }
}
