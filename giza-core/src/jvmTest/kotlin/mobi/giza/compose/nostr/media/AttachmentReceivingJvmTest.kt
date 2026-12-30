package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.dao.ChatAttachmentDao
import mobi.giza.compose.database.model.ChatAttachment

/** docs/p2p-media-webtorrent.md, Phase 6: what a receiver records, fetches, checks and opens. */
class AttachmentReceivingJvmTest {

    private val sender = "a".repeat(64)
    private val me = "b".repeat(64)
    private val photo = Random(13).nextBytes(30_000)
    private val secret = ByteArray(32) { 5 }
    private val sentAt = Instant.fromEpochSeconds(1_800_000_000)

    private class Seeder : TorrentSeeder {
        val seeded = mutableListOf<ByteArray>()
        val registered = mutableListOf<String>()
        override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) { registered += infoHashHex }
        override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String { seeded += torrentFile; return "" }
        val unseeded = mutableListOf<String>()
        override suspend fun unseed(infoHashHex: String) { unseeded += infoHashHex }
    }

    /** Holds [recorded] as the database would, the rows a fetch then finishes. */
    private class Attachments(vararg recorded: ChatAttachment) : ChatAttachmentDao {
        val states = mutableListOf<ChatAttachment.State>()
        val rows = recorded.toMutableList()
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
        override suspend fun getByMessage(messageEventId: HexKey) = rows
        override suspend fun getByInfoHash(infoHash: String) = rows
        override suspend fun getSeeding(now: Instant) = rows
        override suspend fun getSeedingEnded(now: Instant) = rows
        override suspend fun getMessageExpired(now: Instant) = rows
        override suspend fun delete(messageEventId: HexKey, position: Int) = Unit
        override suspend fun upsert(attachment: ChatAttachment) { rows += attachment }
        override suspend fun insertIfAbsent(attachment: ChatAttachment) { if (rows.none { it.messageEventId == attachment.messageEventId && it.position == attachment.position }) rows += attachment }
        override suspend fun setState(messageEventId: HexKey, position: Int, state: ChatAttachment.State, localPath: String?) { states += state }

        /** Rows deleted, or begun to be, while a fetch ran: the database's update finds nothing. */
        val gone = mutableSetOf<Pair<HexKey, Int>>()
        override suspend fun markFetched(messageEventId: HexKey, position: Int, localPath: String, seedingEndsAt: Instant?, state: ChatAttachment.State): Int {
            if (messageEventId to position in gone) return 0
            val row = rows.firstOrNull { it.messageEventId == messageEventId && it.position == position } ?: return 0
            rows.removeAll { it.messageEventId == messageEventId && it.position == position }
            rows += row.copy(state = state, localPath = localPath, seedingEndsAt = seedingEndsAt)
            return 1
        }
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

    private val files = mutableMapOf<String, ByteArray>()

    private fun groupAttachment(): Pair<ChatAttachment, ByteArray> {
        val sent = AttachmentCrypto.encryptForGroup(photo, secret, "image/jpeg", "photo.jpg")
        val torrent = Torrents.build(sent.ciphertext, sent.ciphertextSha256)
        val tags = arrayOf(
            arrayOf("imeta", "v encrypted-media-v2", "not a field"),
            sent.imetaTag(MediaLocators.forSending(torrent.infoHash, "https://blossom.example/${sent.ciphertextSha256.toHexKey()}")),
        )
        val record = AttachmentRecords.fromGroupMessage("e".repeat(64), "c".repeat(64), tags, epoch = 7, sentAt = sentAt).single()
        return record to sent.ciphertext
    }

    private fun context(keys: AttachmentKeys, allowed: Set<String>? = null) =
        FetchContext(sender, listOf(sender, me), allowed, emptyList(), keys, messageExpiresAt = null)

    private fun fetcher(seeder: Seeder, attachments: Attachments, torrent: suspend (String) -> Unit, http: suspend (String) -> ByteArray?) =
        AttachmentFetcher(
            seeder = seeder,
            fetchTorrent = { infoHash, _, _ -> torrent(infoHash) },
            httpGet = http,
            readFile = { files[it] },
            writeFile = { path, bytes -> files[path] = bytes },
            directory = "/media",
            attachments = attachments,
            torrentTimeout = 200.milliseconds,
            now = { sentAt },
        )

    @Test
    fun `a Marmot message's imeta tags are recorded, and a malformed one is skipped`() {
        val (record, ciphertext) = groupAttachment()
        assertEquals(ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2, record.scheme)
        assertEquals(7, record.epoch)
        assertEquals(sha256(ciphertext).toHexKey(), record.ciphertextSha256)
        assertEquals(Torrents.build(ciphertext, sha256(ciphertext)).infoHashHex, record.infoHash)
        assertTrue(record.blossomUrl!!.startsWith("https://blossom.example/"))
        assertEquals(ChatAttachment.State.PENDING, record.state)
    }

    @Test
    fun `a kind-15 file message is recorded from its tags`() {
        val sent = AttachmentCrypto.encryptForNip17(photo, "image/jpeg", "photo.jpg")
        val torrent = Torrents.build(sent.ciphertext, sent.ciphertextSha256)
        val template = ChatMessageEncryptedFileHeaderEvent.build(
            to = emptyList(), url = torrent.magnetUri, cipher = sent.nip17Cipher!!, mimeType = "image/jpeg",
            hash = sent.ciphertextSha256.toHexKey(), originalHash = sent.plaintextSha256.toHexKey(),
            magnetUri = torrent.magnetUri, torrentInfoHash = torrent.infoHashHex,
        )
        val record = assertNotNull(AttachmentRecords.fromFileMessage("f".repeat(64), "c".repeat(64), template.content, template.tags, sentAt))
        assertEquals(ChatAttachment.Scheme.NIP17_AES_GCM, record.scheme)
        assertEquals(torrent.infoHashHex, record.infoHash)
        assertNull(record.blossomUrl)
        assertNull(AttachmentRecords.fromFileMessage("f".repeat(64), "c".repeat(64), "hello", arrayOf(arrayOf("x", "1")), sentAt))
    }

    @Test
    fun `fetched over the torrent, checked, and opened under the epoch before the message's`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val seeder = Seeder(); val attachments = Attachments(record)
        val state = fetcher(seeder, attachments, torrent = { files["/media/${record.ciphertextSha256}"] = ciphertext }, http = { null })
            .fetch(record, context(AttachmentKeys.Group(listOf(ByteArray(32), secret))))

        assertEquals(ChatAttachment.State.AVAILABLE, state)
        val row = attachments.rows.single()
        assertContentEquals(photo, files[row.localPath])
        assertEquals(sentAt.epochSeconds + MediaLifetimes.SEEDING_CAP_SECONDS, row.seedingEndsAt?.epochSeconds)
        assertEquals(listOf(record.infoHash), seeder.registered)
        assertTrue(seeder.seeded.isEmpty(), "libtorrent already seeds what it fetched")
    }

    @Test
    fun `no peer in time falls back to Blossom, and the file is then seeded as the same torrent`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val seeder = Seeder(); val attachments = Attachments(record)
        val state = fetcher(seeder, attachments, torrent = { awaitCancellation() }, http = { url -> ciphertext.takeIf { url == record.blossomUrl } })
            .fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.AVAILABLE, state)
        assertEquals(record.infoHash, Torrents.build(ciphertext, sha256(ciphertext)).infoHashHex)
        assertEquals(1, seeder.seeded.size)
    }

    @Test
    fun `bytes that do not hash right are unavailable, and bytes that do not open have failed`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val unavailable = fetcher(Seeder(), Attachments(record), torrent = { awaitCancellation() }, http = { ByteArray(10) })
            .fetch(record, context(AttachmentKeys.Group(listOf(secret))))
        assertEquals(ChatAttachment.State.UNAVAILABLE, unavailable)

        val failed = fetcher(Seeder(), Attachments(record), torrent = { awaitCancellation() }, http = { ciphertext })
            .fetch(record, context(AttachmentKeys.Group(listOf(ByteArray(32)))))
        assertEquals(ChatAttachment.State.FAILED, failed)
    }

    @Test
    fun `a locator kind the group does not allow is never tried`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        var torrentTried = false
        val state = fetcher(Seeder(), Attachments(record), torrent = { torrentTried = true }, http = { ciphertext })
            .fetch(record, context(AttachmentKeys.Group(listOf(secret)), allowed = setOf(MediaLocators.BLOSSOM_V1)))
        assertEquals(ChatAttachment.State.AVAILABLE, state)
        assertTrue(!torrentTried)
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `a peer-named URL to a private host - or not over https - is dropped as it is recorded`() {
        val sent = AttachmentCrypto.encryptForGroup(photo, secret, "image/jpeg", "photo.jpg")
        listOf(
            "http://blossom.example/x", "https://127.0.0.1/x", "https://localhost/x", "https://10.0.0.5/x",
            "https://192.168.1.1/x", "https://[::1]/x", "https://user:pass@blossom.example/x",
        ).forEach { url ->
            val tags = arrayOf(sent.imetaTag(MediaLocators.forSending(null, url)))
            val record = AttachmentRecords.fromGroupMessage("e".repeat(64), "c".repeat(64), tags, epoch = 7, sentAt = sentAt).single()
            assertNull(record.blossomUrl, "kept $url")
        }
    }

    @Test
    fun `a torrent that fails falls back to Blossom - gives libtorrent no web seeds - and is stopped`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val seeder = Seeder(); val attachments = Attachments(record)
        val seedsGiven = mutableListOf<List<String>>()
        val stopped = mutableListOf<String>()
        val state = AttachmentFetcher(
            seeder = seeder,
            fetchTorrent = { _, _, webSeeds -> seedsGiven += webSeeds; throw TorrentTooLargeException("x", 99, 1) },
            httpGet = { url -> if (url == record.blossomUrl) ciphertext else null },
            readFile = { files[it] },
            writeFile = { path, bytes -> files[path] = bytes },
            directory = "/media",
            attachments = attachments,
            torrentTimeout = 200.milliseconds,
            now = { sentAt },
            stopTorrent = { stopped += it },
        ).fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.AVAILABLE, state)
        assertEquals(listOf(emptyList()), seedsGiven, "a peer's URL went to libtorrent as a web seed")
        assertEquals(listOf(record.infoHash), stopped, "the torrent given up on was left in the session")
    }

    @Test
    fun `a torrent that times out is stopped too - so a retry starts clean`() = runBlocking {
        val (record, _) = groupAttachment()
        val stopped = mutableListOf<String>()
        val state = AttachmentFetcher(
            seeder = Seeder(),
            fetchTorrent = { _, _, _ -> kotlinx.coroutines.awaitCancellation() },
            httpGet = { null },
            readFile = { files[it] },
            writeFile = { path, bytes -> files[path] = bytes },
            directory = "/media",
            attachments = Attachments(record),
            torrentTimeout = 100.milliseconds,
            now = { sentAt },
            stopTorrent = { stopped += it },
        ).fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.UNAVAILABLE, state)
        assertEquals(listOf(record.infoHash), stopped)
    }

    @Test
    fun `a fetch that finishes after its attachment was deleted puts nothing back`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val seeder = Seeder(); val attachments = Attachments(record)
        attachments.gone += record.messageEventId to record.position
        attachments.rows.clear()

        val state = fetcher(seeder, attachments, torrent = { files["/media/${record.ciphertextSha256}"] = ciphertext }, http = { null })
            .fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.UNAVAILABLE, state)
        assertTrue(attachments.rows.isEmpty(), "the deleted attachment came back")
        assertEquals(listOf(record.infoHash), seeder.unseeded, "a torrent for a deleted attachment is still seeded")
    }

    @Test
    fun `a Blossom fallback stays available when optional reseeding throws`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val attachments = Attachments(record)
        val failingSeeder = object : TorrentSeeder {
            override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) = Unit
            override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String = error("seeder down")
        }
        val state = AttachmentFetcher(
            seeder = failingSeeder,
            fetchTorrent = { _, _, _ -> awaitCancellation() },
            httpGet = { ciphertext },
            readFile = { files[it] },
            writeFile = { path, bytes -> files[path] = bytes },
            directory = "/media",
            attachments = attachments,
            torrentTimeout = 100.milliseconds,
            now = { sentAt },
        ).fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.AVAILABLE, state)
        val row = attachments.rows.single()
        assertEquals(ChatAttachment.State.AVAILABLE, row.state)
        assertNotNull(row.localPath)
        assertNull(row.seedingEndsAt)
        assertContentEquals(photo, files[row.localPath])
    }

    @Test
    fun `a Blossom fallback stays available when writing the optional reseed ciphertext throws`() = runBlocking {
        val (record, ciphertext) = groupAttachment()
        val attachments = Attachments(record)
        val state = AttachmentFetcher(
            seeder = Seeder(),
            fetchTorrent = { _, _, _ -> awaitCancellation() },
            httpGet = { ciphertext },
            readFile = { files[it] },
            writeFile = { path, bytes ->
                if (path == "/media/${record.ciphertextSha256}") error("disk full on reseed copy")
                files[path] = bytes
            },
            directory = "/media",
            attachments = attachments,
            torrentTimeout = 100.milliseconds,
            now = { sentAt },
        ).fetch(record, context(AttachmentKeys.Group(listOf(secret))))

        assertEquals(ChatAttachment.State.AVAILABLE, state)
        val row = attachments.rows.single()
        assertEquals(ChatAttachment.State.AVAILABLE, row.state)
        assertNull(row.seedingEndsAt)
        assertContentEquals(photo, files[row.localPath])
    }
}
