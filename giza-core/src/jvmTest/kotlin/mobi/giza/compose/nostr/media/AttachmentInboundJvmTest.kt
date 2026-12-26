package mobi.giza.compose.nostr.media

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile

/**
 * docs/p2p-media-webtorrent.md, Phase 6: the inbound pipeline records what an arriving message
 * carries, never replaces the row the sender's own device wrote, and records nothing for a NIP-17
 * room it has not filed.
 */
class AttachmentInboundJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val me = "a".repeat(64)
    private val roomId = "c".repeat(64)
    private val photo = Random(21).nextBytes(5_000)

    private suspend fun room() {
        val profileEvent = NostrEvent(
            id = "d".repeat(64), pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128),
            createdAt = Instant.fromEpochSeconds(1),
        )
        db.nostrEventDao().insert(profileEvent)
        db.profileDao().insertPlaceholderProfile(Profile(publicKey = me, nostrEventId = profileEvent.id))
        db.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = me, subject = null, description = null, mlsGroupState = "state"))
    }

    private fun groupMessage(): Event {
        val sent = AttachmentCrypto.encryptForGroup(photo, ByteArray(32) { 1 }, "image/jpeg", "p.jpg")
        val tag = sent.imetaTag(MediaLocators.forSending(ByteArray(20) { 3 }, null))
        return Event("e".repeat(64), me, 1_800_000_000, 9, arrayOf(tag), "caption", "")
    }

    @Test
    fun `a Marmot message's attachments are recorded with its epoch, and the sender's own row survives the echo`() = runBlocking {
        room()
        val message = groupMessage()
        db.nostrDao().recordGroupAttachments(roomId, message, epoch = 4)
        val recorded = db.chatAttachmentDao().getByMessage(message.id).single()
        assertEquals(4, recorded.epoch)
        assertEquals(ChatAttachment.State.PENDING, recorded.state)

        // The sender's own row, as AttachmentSender writes it, is not replaced when its message comes back.
        db.chatAttachmentDao().upsert(recorded.copy(isOwn = true, state = ChatAttachment.State.AVAILABLE, torrentFile = byteArrayOf(1)))
        db.nostrDao().recordGroupAttachments(roomId, message, epoch = 4)
        val kept = db.chatAttachmentDao().getByMessage(message.id).single()
        assertTrue(kept.isOwn)
        assertEquals(ChatAttachment.State.AVAILABLE, kept.state)
    }

    @Test
    fun `a message with no imeta, or of another kind, records nothing`() = runBlocking {
        room()
        db.nostrDao().recordGroupAttachments(roomId, Event("1".repeat(64), me, 1, 9, emptyArray(), "hi", ""), epoch = 1)
        db.nostrDao().recordGroupAttachments(roomId, groupMessage().let { Event("2".repeat(64), me, 1, 7, it.tags, "+", "") }, epoch = 1)
        assertTrue(db.chatAttachmentDao().getByMessage("1".repeat(64)).isEmpty())
        assertTrue(db.chatAttachmentDao().getByMessage("2".repeat(64)).isEmpty())
    }

    @Test
    fun `a kind-15 attachment is recorded once its room is filed, and skipped before`() = runBlocking {
        val sent = AttachmentCrypto.encryptForNip17(photo, "image/jpeg", "p.jpg")
        val torrent = Torrents.build(sent.ciphertext, sent.ciphertextSha256)
        val template = ChatMessageEncryptedFileHeaderEvent.build(
            to = emptyList(), url = torrent.magnetUri, cipher = sent.nip17Cipher!!, mimeType = "image/jpeg",
            hash = sent.ciphertextSha256.toHexKey(), originalHash = sent.plaintextSha256.toHexKey(),
            magnetUri = torrent.magnetUri, torrentInfoHash = torrent.infoHashHex,
        )
        val payload = GiftWrapPayload(
            id = "f".repeat(64), kind = 15, tags = template.tags, createdAt = Instant.fromEpochSeconds(1_800_000_000),
            content = template.content, chatRoomId = roomId, publicKey = me,
        )

        db.nostrDao().recordFileMessageAttachment(payload)
        assertTrue(db.chatAttachmentDao().getByMessage(payload.id).isEmpty(), "no room, no row")

        room()
        db.nostrDao().recordFileMessageAttachment(payload)
        assertEquals(torrent.infoHashHex, db.chatAttachmentDao().getByMessage(payload.id).single().infoHash)
    }
}
