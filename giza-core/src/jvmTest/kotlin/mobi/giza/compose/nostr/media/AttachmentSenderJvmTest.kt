package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.BlobStoreEndpointV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.dao.ChatAttachmentDao
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.voiceNote
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.repository.ChatRepository

/** docs/p2p-media-webtorrent.md, Phase 5: one file, from a person's choice to a queued message. */
class AttachmentSenderJvmTest {

    private val me = "a".repeat(64)
    private val them = "b".repeat(64)
    private val photo = Random(9).nextBytes(50_000)
    private val mediaSecret = ByteArray(32) { 7 }
    private val sentAt = Instant.fromEpochSeconds(1_800_000_000)

    private class Seeder : TorrentSeeder {
        val seeded = mutableListOf<Pair<ByteArray, List<String>>>()
        val registered = mutableListOf<Triple<String, HexKey, Collection<HexKey>>>()
        override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) {
            registered += Triple(infoHashHex, sender, members)
        }
        override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String {
            seeded += torrentFile to webSeeds
            return ""
        }
        val unseeded = mutableListOf<String>()
        override suspend fun unseed(infoHashHex: String) {
            unseeded += infoHashHex
        }
    }

    private class Queued(val text: String, val kind: Kind, val tags: Array<Array<String>>, val replyTo: AttachmentReply? = null)

    /** Queues the message, and records its attachments into [attachments] as the repository does, in one go. */
    private class Chat(val attachments: Attachments = Attachments(), val fails: Boolean = false) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        val queued = mutableListOf<Queued>()
        val captions = mutableListOf<Pair<String, AttachmentReply>>()
        override suspend fun sendChatMessage(
            text: String,
            localChatRoom: LocalChatRoom,
            messageType: Kind,
            directMessageRecipientPublicKey: HexKey?,
            threadRootEventId: HexKey?,
            replyToEventId: HexKey?,
            replyToMessageId: Long?,
        ) {
            captions += text to AttachmentReply(replyToEventId, replyToMessageId, threadRootEventId)
        }
        override suspend fun sendAttachmentMessage(
            text: String,
            localChatRoom: LocalChatRoom,
            messageType: Kind,
            extraTags: Array<Array<String>>,
            attachments: List<ChatAttachment>,
            replyToEventId: HexKey?,
            replyToMessageId: Long?,
            threadRootEventId: HexKey?,
        ): HexKey {
            if (fails) error("the queue is full")
            val id = "e".repeat(64)
            queued += Queued(text, messageType, extraTags, AttachmentReply(replyToEventId, replyToMessageId, threadRootEventId))
            attachments.forEach { this.attachments.upsert(it.copy(messageEventId = id)) }
            return id
        }
    }

    private class Attachments : ChatAttachmentDao {
        val rows = mutableListOf<ChatAttachment>()
        override fun observeByChatRoomId(chatRoomId: String): Flow<List<ChatAttachment>> = emptyFlow()
        override fun observeByState(state: ChatAttachment.State): Flow<List<ChatAttachment>> = emptyFlow()
        override suspend fun requeueUnavailable() = 0
        override suspend fun requeueInterrupted() = 0
        override suspend fun getByChatRoomId(chatRoomId: String) = rows.filter { it.chatRoomId == chatRoomId }
        override suspend fun getInDeletedRooms() = emptyList<ChatAttachment>()
        override suspend fun countByCiphertext(ciphertextSha256: String) = rows.count { it.ciphertextSha256 == ciphertextSha256 }
        override suspend fun countByLocalPath(localPath: String) = rows.count { it.localPath == localPath }
        override suspend fun countOthersByCiphertext(ciphertextSha256: String, messageEventId: HexKey, position: Int) =
            rows.count { it.ciphertextSha256 == ciphertextSha256 && !(it.messageEventId == messageEventId && it.position == position) }
        override suspend fun countOthersByLocalPath(localPath: String, messageEventId: HexKey, position: Int) =
            rows.count { it.localPath == localPath && !(it.messageEventId == messageEventId && it.position == position) }
        override suspend fun countOthersByInfoHash(infoHash: String, messageEventId: HexKey, position: Int) =
            rows.count { it.infoHash == infoHash && !(it.messageEventId == messageEventId && it.position == position) }
        override suspend fun markRemovalStarted(messageEventId: HexKey, position: Int, at: Instant) = 0
        override suspend fun getRemovalStarted() = emptyList<ChatAttachment>()
        override suspend fun setMessageExpiry(messageEventId: HexKey, position: Int, messageExpiresAt: Instant?, seedingEndsAt: Instant?) = Unit
        override suspend fun getByMessage(messageEventId: HexKey) = rows.filter { it.messageEventId == messageEventId }
        override suspend fun getByInfoHash(infoHash: String) = rows.filter { it.infoHash == infoHash }
        override suspend fun getSeeding(now: Instant) = rows
        override suspend fun getSeedingEnded(now: Instant) = rows
        override suspend fun getMessageExpired(now: Instant) = rows
        override suspend fun delete(messageEventId: HexKey, position: Int) = Unit
        override suspend fun upsert(attachment: ChatAttachment) { rows += attachment }
        override suspend fun insertIfAbsent(attachment: ChatAttachment) { if (rows.none { it.messageEventId == attachment.messageEventId && it.position == attachment.position }) rows += attachment }
        override suspend fun setState(messageEventId: HexKey, position: Int, state: ChatAttachment.State, localPath: String?) = Unit
        override suspend fun markFetched(messageEventId: HexKey, position: Int, localPath: String, seedingEndsAt: Instant?, state: ChatAttachment.State) = 0
        override suspend fun stopSeeding(messageEventId: HexKey, position: Int) = Unit
        override suspend fun deleteByMessage(messageEventId: HexKey) = 0
        override suspend fun markPlayed(messageEventId: HexKey, position: Int, at: Instant) {
            rows.replaceAll { if (it.messageEventId == messageEventId && it.position == position && it.playedAt == null) it.copy(playedAt = at) else it }
        }
        override suspend fun existsByMessageEventId(messageEventId: HexKey) =
            rows.any { it.messageEventId.equals(messageEventId, ignoreCase = true) }
        override suspend fun rekeyMessageEventId(oldId: HexKey, newId: HexKey): Int {
            var updated = 0
            for (i in rows.indices) {
                if (rows[i].messageEventId.equals(oldId, ignoreCase = true)) {
                    rows[i] = rows[i].copy(messageEventId = newId)
                    updated++
                }
            }
            return updated
        }
    }

    private fun room(blossom: String? = null) = LocalChatRoom(
        chatRoom = ChatRoom(id = "c".repeat(64), userPublicKey = me, subject = null, description = null, mlsGroupState = null, blossomServerUrl = blossom),
        localParticipants = listOf(me, them).map { LocalParticipant(Participant(participantPublicKey = it, chatRoomId = "c".repeat(64), relayHint = null), null) },
    )

    private fun policy(vararg kinds: String) = EncryptedMediaPolicyV2(
        allowedLocatorKinds = kinds.toList(),
        defaultBlobEndpoints = listOf(BlobStoreEndpointV2(MediaLocators.BLOSSOM_V1, "https://blossom.example/")),
    )

    private val written = mutableMapOf<String, ByteArray>()
    private fun sender(seeder: TorrentSeeder, chat: Chat, hints: ImageHints? = null) =
        AttachmentSender(
            seeder, "/media", { path, bytes -> written[path] = bytes }, copies = null, chat, now = { sentAt },
            describeImage = hints?.let { h -> { _, mediaType -> h.takeIf { mediaType.startsWith("image/") } } },
        )

    private val hints = ImageHints(dim = "400x240", thumbhash = "3wcKPJpwd4dweHh3d3eAgAj4dw==")

    @Test
    fun `a picture goes with its size and preview, in the imeta tag and on the row`() = runBlocking {
        val attachments = Attachments(); val chat = Chat(attachments)
        sender(Seeder(), chat, hints).send(
            room(), OutgoingFile(photo, "photo.png", "image/png"), "",
            mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
        )

        val reference = EncryptedMediaV2.parseImetaTag(chat.queued.single().tags.single())
        assertEquals(hints.dim, reference.dim)
        assertEquals(hints.thumbhash, reference.thumbhash)
        val row = attachments.rows.single()
        assertEquals(hints.dim, row.dim)
        assertEquals(hints.thumbhash, row.thumbhash)
    }

    @Test
    fun `a picture in a NIP-17 room goes with dim and thumbhash tags the receiver reads`() = runBlocking {
        val attachments = Attachments(); val chat = Chat(attachments)
        sender(Seeder(), chat, hints).send(room(), OutgoingFile(photo, "photo.png", "image/png"), "", null, null, null)

        val queued = chat.queued.single()
        val received = assertNotNull(AttachmentRecords.fromFileMessage("f".repeat(64), "c".repeat(64), queued.text, queued.tags, sentAt))
        assertEquals(hints.dim, received.dim)
        assertEquals(hints.thumbhash, received.thumbhash)
    }

    private val voice = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta(12, List(64) { (it * 3) % 101 })
    private val recording = OutgoingFile(ByteArray(3_000) { (it % 251).toByte() }, "voice-message.ogg", "audio/ogg", voice)

    @Test
    fun `a voice message goes with its duration and waveform - in the imeta tag and on the row`() = runBlocking {
        // docs/voice-messages.md, D2.
        val attachments = Attachments(); val chat = Chat(attachments)
        sender(Seeder(), chat).send(
            room(), recording, "", mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
        )

        val tag = chat.queued.single().tags.single()
        val reference = EncryptedMediaV2.parseImetaTag(tag)
        assertEquals("audio/ogg", reference.mediaType)
        assertEquals(voice, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.fromImeta(tag))
        val row = attachments.rows.single()
        assertEquals(12, row.durationSeconds)
        assertEquals(voice.waveform.joinToString(" "), row.waveform)
        assertEquals(sentAt, row.playedAt, "the sender heard it as they recorded it")

        val received = AttachmentRecords.fromGroupMessage("f".repeat(64), "c".repeat(64), arrayOf(tag), epoch = 3, sentAt = sentAt).single()
        assertEquals(voice, received.voiceNote)
        assertNull(received.playedAt)
    }

    @Test
    fun `a voice message in a NIP-17 room goes with duration and waveform tags the receiver reads`() = runBlocking {
        val attachments = Attachments(); val chat = Chat(attachments)
        sender(Seeder(), chat).send(room(), recording, "", null, null, null)

        val queued = chat.queued.single()
        assertEquals(15, queued.kind)
        assertEquals("12", queued.tags.single { it[0] == "duration" }[1])
        val received = assertNotNull(AttachmentRecords.fromFileMessage("f".repeat(64), "c".repeat(64), queued.text, queued.tags, sentAt))
        assertEquals("audio/ogg", received.mediaType)
        assertEquals(voice, received.voiceNote)
    }

    @Test
    fun `what is not a picture goes without hints`() = runBlocking {
        val attachments = Attachments(); val chat = Chat(attachments)
        sender(Seeder(), chat, hints).send(room(), OutgoingFile(photo, "notes.bin", "application/octet-stream"), "", null, null, null)

        assertEquals(null, attachments.rows.single().thumbhash)
        assertTrue(chat.queued.single().tags.none { it[0] == "thumbhash" || it[0] == "dim" })
    }

    @Test
    fun `in a Marmot group that allows it, the file goes as a torrent in an imeta tag, and opens again`() = runBlocking {
        val seeder = Seeder(); val attachments = Attachments(); val chat = Chat(attachments)
        val id = sender(seeder, chat).send(
            room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "look",
            mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
        )

        val queued = chat.queued.single()
        assertEquals(9, queued.kind)
        assertEquals("look", queued.text)
        val reference = EncryptedMediaV2.parseImetaTag(queued.tags.single())
        val infoHash = assertNotNull(MediaLocators.infoHashOf(reference))
        assertEquals(listOf(MediaLocators.WEBTORRENT_V1), reference.locators.map { it.kind })

        val ciphertext = assertNotNull(written["/media/${reference.ciphertextSha256.toHexKey()}"])
        assertContentEquals(photo, AttachmentCrypto.decryptForGroup(ciphertext, mediaSecret, reference))
        assertEquals(Torrents.build(ciphertext, sha256(ciphertext)).infoHashHex, infoHash.toHexKey())
        assertEquals(Triple(infoHash.toHexKey(), me, listOf(me, them)), seeder.registered.single())

        val row = attachments.rows.single()
        assertEquals(id, row.messageEventId)
        assertEquals(ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2, row.scheme)
        assertEquals(sentAt.epochSeconds + MediaLifetimes.SEEDING_CAP_SECONDS, row.seedingEndsAt?.epochSeconds)
        assertContentEquals(photo, written[row.localPath])
    }

    @Test
    fun `in a NIP-17 room the file goes as kind 15, with its own key and the magnet`() = runBlocking {
        val attachments = Attachments(); val chat = Chat(attachments)
        val expires = Instant.fromEpochSeconds(sentAt.epochSeconds + 3_600)
        sender(Seeder(), chat).send(room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "", null, null, expires)

        val queued = chat.queued.single()
        assertEquals(15, queued.kind)
        assertTrue(queued.text.startsWith("magnet:?xt=urn:btih:"))
        fun tag(name: String) = queued.tags.firstOrNull { it[0] == name }?.get(1)
        assertEquals(queued.text, tag("magnet"))
        val ciphertext = assertNotNull(written["/media/${tag("x")}"])
        val key = assertNotNull(Torrents.hexToBytes(assertNotNull(tag("decryption-key"))))
        val nonce = assertNotNull(Torrents.hexToBytes(assertNotNull(tag("decryption-nonce"))))
        assertContentEquals(photo, AttachmentCrypto.decryptForNip17(ciphertext, key, nonce, sha256(photo)))
        assertEquals(expires, attachments.rows.single().seedingEndsAt)
    }

    @Test
    fun `a group that allows only Blossom needs an upload, and a failed one sends nothing`() = runBlocking {
        val chat = Chat()
        assertFailsWith<AttachmentSender.CannotSend> {
            sender(Seeder(), chat).send(room(), OutgoingFile(photo, "p", "application/octet-stream"), "", mediaSecret, policy(MediaLocators.BLOSSOM_V1), null)
        }
        assertTrue(chat.queued.isEmpty())
    }

    @Test
    fun `the plan follows the group's policy and the chat's server`() {
        val both = policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1)
        assertEquals(AttachmentPlan(true, null), AttachmentPlans.forGroup(both, chatServer = null))
        assertEquals(AttachmentPlan(true, "https://mine.example"), AttachmentPlans.forGroup(both, "https://mine.example"))
        assertEquals(AttachmentPlan(false, "https://blossom.example/"), AttachmentPlans.forGroup(policy(MediaLocators.BLOSSOM_V1), null))
        assertNull(AttachmentPlans.forGroup(null, null))
        assertEquals(AttachmentPlan(true, "https://mine.example"), AttachmentPlans.forNip17("https://mine.example"))
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `a file keeps the place its message would have - its reply and its thread`() = runBlocking {
        val chat = Chat()
        val replyTo = AttachmentReply(eventId = "a".repeat(64), messageId = 7, threadRootEventId = "b".repeat(64))
        sender(Seeder(), chat).send(
            room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "",
            mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null, replyTo = replyTo,
        )
        assertEquals(replyTo, chat.queued.single().replyTo)
    }

    @Test
    fun `a message that could not be queued takes back its torrent`() = runBlocking<Unit> {
        val seeder = Seeder()
        kotlin.test.assertFailsWith<IllegalStateException> {
            sender(seeder, Chat(fails = true)).send(
                room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "",
                mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
            )
        }
        assertEquals(1, seeder.unseeded.size, "a torrent for a message never sent is still seeded")
    }

    /** Found in review: a kind-15 message's content is its URL, and the caption was dropped. */
    @Test
    fun `a private chat's file keeps its caption - as the message after it`() = runBlocking {
        val chat = Chat()
        val replyTo = AttachmentReply(eventId = "a".repeat(64), messageId = 7, threadRootEventId = null)
        sender(Seeder(), chat).send(
            room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "look at this",
            mediaSecret = null, policy = null, messageExpiresAt = null, replyTo = replyTo,
        )
        assertEquals(listOf("look at this" to replyTo), chat.captions)

        chat.captions.clear()
        sender(Seeder(), chat).send(room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "  ", null, null, null)
        assertTrue(chat.captions.isEmpty(), "an empty caption went as a message of its own")
    }

    @Test
    fun `a JPEG within the raw limit that grows past it during sanitization is rejected without writing or seeding`() = runBlocking {
        // Minimal Exif APP1 naming orientation=6 without the trailing 2 value padding bytes or
        // 4-byte next-IFD pointer (30 bytes total). MediaSanitizer replaces it with the canonical
        // 36-byte orientationOnlyExif segment (+6 bytes), pushing the file past AUTO_FETCH_MAX_BYTES.
        val header = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x1C, // APP1, length 28
            0x45, 0x78, 0x69, 0x66, 0x00, 0x00, // "Exif\0\0"
            0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08, // big-endian TIFF, IFD0 at 8
            0x00, 0x01, // 1 entry
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, // Orientation, SHORT, count 1
            0x00, 0x06, // value = 6 (omits 2-byte pad + 4-byte next-IFD)
            0xFF.toByte(), 0xDA.toByte(), // SOS
        )
        val rawSize = MediaLifetimes.AUTO_FETCH_MAX_BYTES.toInt() - 2
        val jpeg = ByteArray(rawSize)
        header.copyInto(jpeg)
        val sanitized = MediaSanitizer.stripMetadata(jpeg, "image/jpeg")
        assertTrue(sanitized.size.toLong() > MediaLifetimes.AUTO_FETCH_MAX_BYTES, "expected sanitization to grow JPEG past cap")

        val seeder = Seeder()
        val chat = Chat()
        assertFailsWith<AttachmentSender.CannotSend> {
            sender(seeder, chat).send(
                room(), OutgoingFile(jpeg, "big.jpg", "image/jpeg"), "",
                mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), null,
            )
        }
        assertTrue(written.isEmpty(), "oversized file was written to disk")
        assertTrue(seeder.seeded.isEmpty(), "oversized file was seeded")
        assertTrue(chat.queued.isEmpty(), "oversized file was queued")
    }

    @Test
    fun `register happens before seed, and a seed failure unseeds cleanly`() = runBlocking {
        val events = mutableListOf<String>()
        val trackingSeeder = object : TorrentSeeder {
            override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) {
                events += "register:$infoHashHex"
            }
            override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String {
                events += "seed"
                return ""
            }
            override suspend fun unseed(infoHashHex: String) {
                events += "unseed:$infoHashHex"
            }
        }
        sender(trackingSeeder, Chat()).send(
            room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "",
            mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
        )
        assertEquals(2, events.size)
        assertTrue(events[0].startsWith("register:"), "expected register before seed, got $events")
        assertEquals("seed", events[1])

        val unseededOnSeedFailure = mutableListOf<String>()
        val failingSeeder = object : TorrentSeeder {
            override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) = Unit
            override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String {
                error("disk full")
            }
            override suspend fun unseed(infoHashHex: String) {
                unseededOnSeedFailure += infoHashHex
            }
        }
        assertFailsWith<IllegalStateException> {
            sender(failingSeeder, Chat()).send(
                room(), OutgoingFile(photo, "photo.bin", "application/octet-stream"), "",
                mediaSecret, policy(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), messageExpiresAt = null,
            )
        }
        assertEquals(1, unseededOnSeedFailure.size, "failed seed after register must call unseed to forget registration")
    }
}
