package mobi.giza.compose.nostr.media

import androidx.room3.Room
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.repository.DatabaseChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile

/** docs/p2p-media-webtorrent.md, D9 and Phase 7: what goes when, against the real table. */
class AttachmentSweeperJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val me = "a".repeat(64)
    private val roomId = "c".repeat(64)
    private val now = Instant.fromEpochSeconds(1_800_100_000)

    private val deleted = mutableListOf<String>()
    private val blossomDeletes = mutableListOf<Triple<String, String, String>>()
    private val stopped = mutableListOf<String>()

    private fun sweeper(withEngine: Boolean = true) = AttachmentSweeper(
        attachments = db.chatAttachmentDao(),
        directory = "/media",
        deleteFile = { deleted += it },
        deleteBlossom = { server, hash, key -> blossomDeletes += Triple(server, hash, key); true },
        stopTorrent = if (withEngine) { infoHash -> stopped += infoHash } else null,
        cleanups = db.mediaCleanupDao(),
    )

    private suspend fun room() {
        val profileEvent = NostrEvent(id = "d".repeat(64), pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128), createdAt = Instant.fromEpochSeconds(1))
        db.nostrEventDao().insert(profileEvent)
        db.profileDao().insertPlaceholderProfile(Profile(publicKey = me, nostrEventId = profileEvent.id))
        db.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = me, subject = null, description = null, mlsGroupState = null))
    }

    private fun attachment(id: Char, own: Boolean, expires: Instant?, seedingEnds: Instant?, blossom: Boolean = true) = ChatAttachment(
        messageEventId = id.toString().repeat(64), position = 0, chatRoomId = roomId, isOwn = own,
        scheme = ChatAttachment.Scheme.NIP17_AES_GCM, mediaType = "image/jpeg", filename = "f",
        plaintextSha256 = "1".repeat(64), ciphertextSha256 = id.toString().repeat(64), nonceHex = "00",
        infoHash = id.toString().repeat(40),
        blossomUrl = if (blossom) "https://blossom.example/${id.toString().repeat(64)}.bin" else null,
        blossomUploadKeyHex = if (blossom && own) "9".repeat(64) else null,
        localPath = "/media/files/$id", state = ChatAttachment.State.AVAILABLE,
        seedingEndsAt = seedingEnds, messageExpiresAt = expires,
    )

    @Test
    fun `an expired message takes its torrent, files, own Blossom copy and row with it`() = runBlocking {
        room()
        val dao = db.chatAttachmentDao()
        dao.upsert(attachment('e', own = true, expires = now, seedingEnds = now))
        dao.upsert(attachment('f', own = false, expires = now - kotlin.time.Duration.parse("1h"), seedingEnds = null))

        val swept = sweeper().sweep(now)

        assertEquals(2, swept.expired)
        assertEquals(0, swept.stoppedSeeding)
        assertTrue(dao.getByMessage("e".repeat(64)).isEmpty() && dao.getByMessage("f".repeat(64)).isEmpty())
        assertTrue(deleted.containsAll(listOf("/media/${"e".repeat(64)}", "/media/files/e", "/media/files/f")))
        assertEquals(setOf("e".repeat(40), "f".repeat(40)), stopped.toSet())
        // Only the copy this device uploaded, on the server its URL names.
        assertEquals(listOf(Triple("https://blossom.example", "e".repeat(64), "9".repeat(64))), blossomDeletes)
    }

    @Test
    fun `past the seeding cap the torrent stops, and the file stays with its message`() = runBlocking {
        room()
        val dao = db.chatAttachmentDao()
        dao.upsert(attachment('g', own = true, expires = null, seedingEnds = now))
        dao.upsert(attachment('h', own = true, expires = now + kotlin.time.Duration.parse("1d"), seedingEnds = now + kotlin.time.Duration.parse("1h")))

        val swept = sweeper(withEngine = false).sweep(now)

        assertEquals(AttachmentSweeper.Swept(expired = 0, stoppedSeeding = 1), swept)
        val kept = dao.getByMessage("g".repeat(64)).single()
        assertNull(kept.seedingEndsAt)
        assertEquals("/media/files/g", kept.localPath)
        assertEquals(listOf("/media/${"g".repeat(64)}"), deleted)
        assertTrue(dao.getByMessage("h".repeat(64)).single().seedingEndsAt != null, "not due yet")
    }

    @Test
    fun `past the seeding cap, a torrent that will not stop or a file that will not go keeps its seeding end - for the next sweep`() = runBlocking {
        room()
        val dao = db.chatAttachmentDao()
        dao.upsert(attachment('g', own = true, expires = null, seedingEnds = now))
        val g = "g".repeat(64)

        // The torrent will not stop.
        var stopFails = true
        var deleteFails = false
        fun flaky() = AttachmentSweeper(
            attachments = dao, directory = "/media",
            deleteFile = { if (deleteFails) error("busy") else deleted += it },
            deleteBlossom = null,
            stopTorrent = { infoHash -> if (stopFails) error("libtorrent said no") else stopped += infoHash },
        )
        assertEquals(0, flaky().sweep(now).stoppedSeeding)
        assertEquals(now, dao.getByMessage(g).single().seedingEndsAt, "a stop that failed was taken as done")

        // A writer holds the ciphertext.
        stopFails = false
        MediaFileClaims.holding(listOf("/media/$g")) { flaky().sweep(now) }
        assertEquals(now, dao.getByMessage(g).single().seedingEndsAt, "a file a writer held was taken as deleted")

        // The file will not delete.
        deleteFails = true
        flaky().sweep(now)
        assertEquals(now, dao.getByMessage(g).single().seedingEndsAt, "a delete that failed was taken as done")

        // Then it all goes, and only then is the seeding end cleared.
        deleteFails = false
        assertEquals(1, flaky().sweep(now).stoppedSeeding)
        assertNull(dao.getByMessage(g).single().seedingEndsAt)
        assertEquals(listOf("/media/$g"), deleted)
    }

    @Test
    fun `a torrent whose stop failed is recorded - and the sweeper stops it once nothing wants it`() = runBlocking {
        room()
        val torrents = db.torrentCleanupDao()
        val ledger = TorrentLedger(torrents) { now }
        val sweeper = AttachmentSweeper(db.chatAttachmentDao(), "/media", { deleted += it }, null, { stopped += it }, torrents = torrents)

        // Started and stopped cleanly: nothing left.
        ledger.started("A".repeat(40))
        ledger.stopping("a".repeat(40)) { }
        assertTrue(torrents.getAll().isEmpty())

        // A send's undo whose stop fails, and a fetch's whose stop is cancelled under it.
        ledger.started("b".repeat(40))
        runCatching { ledger.stopping("b".repeat(40)) { error("libtorrent said no") } }
        ledger.started("c".repeat(40))
        runCatching { ledger.stopping("c".repeat(40)) { throw kotlinx.coroutines.CancellationException("cancelled") } }
        assertEquals(setOf("b".repeat(40), "c".repeat(40)), torrents.getDue(now).map { it.infoHash }.toSet(), "not due at once")

        assertEquals(2, sweeper.sweep(now).torrentsStopped)
        assertEquals(setOf("b".repeat(40), "c".repeat(40)), stopped.toSet())
        assertTrue(torrents.getAll().isEmpty())
    }

    @Test
    fun `a torrent just started, or one an attachment still wants, is left running`() = runBlocking {
        room()
        val torrents = db.torrentCleanupDao()
        val ledger = TorrentLedger(torrents) { now }
        val sweeper = AttachmentSweeper(db.chatAttachmentDao(), "/media", { deleted += it }, null, { stopped += it }, torrents = torrents)

        // A send under way: seeded, its row not yet written.
        ledger.started("d".repeat(40))
        sweeper.sweep(now)
        assertTrue(stopped.isEmpty(), "stopped a send's torrent before its row could be written")

        // Long after, a row seeding it and a row still to fetch another keep theirs; a third, nobody's, stops.
        db.chatAttachmentDao().upsert(attachment('d', own = true, expires = null, seedingEnds = now + kotlin.time.Duration.parse("1d")))
        db.chatAttachmentDao().upsert(attachment('e', own = false, expires = null, seedingEnds = null).copy(state = ChatAttachment.State.PENDING))
        ledger.started("e".repeat(40))
        ledger.started("f".repeat(40))
        val later = now + kotlin.time.Duration.parse("2h")
        sweeper.sweep(later)
        assertEquals(listOf("f".repeat(40)), stopped)
        assertEquals(setOf("d".repeat(40), "e".repeat(40)), torrents.getAll().map { it.infoHash }.toSet())
    }

    @Test
    fun `the server is the blob URL without its hash`() {
        val hash = "a".repeat(64)
        assertEquals("https://b.example", AttachmentSweeper.serverOf("https://b.example/$hash", hash))
        assertEquals("https://b.example/prefix", AttachmentSweeper.serverOf("https://b.example/prefix/$hash.jpg", hash))
        assertEquals("https://cdn.example", AttachmentSweeper.serverOf("https://cdn.example/x/y", hash))
    }

    // --- A room deleted by hand (docs/p2p-media-webtorrent.md, D9) -------------------------

    private suspend fun secondRoom(id: String) {
        db.chatRoomDao().upsert(ChatRoom(id = id, userPublicKey = me, subject = null, description = null, mlsGroupState = null))
    }

    private fun repository(onDeleted: suspend (List<ChatAttachment>) -> Int) =
        DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined), onAttachmentsDeleted = onDeleted)

    @Test
    fun `deleting a room hands its files to the sweeper - which takes everything they left`() = runBlocking {
        room()
        db.chatAttachmentDao().upsert(attachment('e', own = true, expires = null, seedingEnds = now + kotlin.time.Duration.parse("1d")))
        var handed: List<ChatAttachment> = emptyList()

        repository { handed = it; 0 }.softDeleteChatRoom(db.chatRoomDao().findChatRoomById(roomId)!!.chatRoom) {}
        assertEquals(listOf("e".repeat(64)), handed.map { it.messageEventId })

        assertEquals(AttachmentSweeper.Removal(blossomDeleted = 1, kept = 0), sweeper().remove(handed, now))
        assertTrue(db.chatAttachmentDao().getByChatRoomId(roomId).isEmpty())
        assertTrue(deleted.containsAll(listOf("/media/${"e".repeat(64)}", "/media/files/e")))
        assertEquals(listOf("e".repeat(40)), stopped)
        assertEquals(listOf(Triple("https://blossom.example", "e".repeat(64), "9".repeat(64))), blossomDeletes)
    }

    @Test
    fun `a room deleted outright goes only once its files have`() = runBlocking {
        room()
        db.chatAttachmentDao().upsert(attachment('e', own = false, expires = null, seedingEnds = null))

        // The files would not all go: the room stays, hidden, with its rows, for the sweeper.
        repository { 1 }.deleteChatRoom(ChatRoom(id = roomId, userPublicKey = me, subject = null, description = null, mlsGroupState = null)) {}
        assertEquals(1, db.chatAttachmentDao().getByChatRoomId(roomId).size, "the rows went before their files")
        assertEquals(1, db.chatAttachmentDao().getInDeletedRooms().size, "the room was not hidden first")

        repository { gone -> sweeper().remove(gone, now).kept }.deleteChatRoom(ChatRoom(id = roomId, userPublicKey = me, subject = null, description = null, mlsGroupState = null)) {}
        assertTrue(db.chatAttachmentDao().getByChatRoomId(roomId).isEmpty())
        assertTrue(deleted.contains("/media/files/e"))
    }

    @Test
    fun `a deleted room the app did not finish clearing is swept`() = runBlocking {
        room()
        db.chatAttachmentDao().upsert(attachment('e', own = false, expires = null, seedingEnds = now + kotlin.time.Duration.parse("1d")))
        db.chatRoomDao().upsert(db.chatRoomDao().findChatRoomById(roomId)!!.chatRoom.copy(deletedAt = now))

        val swept = sweeper().sweep(now)

        assertEquals(1, swept.deletedWithRoom)
        assertTrue(db.chatAttachmentDao().getByChatRoomId(roomId).isEmpty())
        assertTrue(deleted.contains("/media/files/e"))
    }

    @Test
    fun `a file another chat still keeps is left where it is`() = runBlocking {
        room()
        val other = "b".repeat(64)
        secondRoom(other)
        val here = attachment('e', own = true, expires = null, seedingEnds = now + kotlin.time.Duration.parse("1d"), blossom = false)
        // The same file, sent again in another chat: the same plaintext path and, here, the same torrent.
        val there = here.copy(messageEventId = "f".repeat(64), chatRoomId = other)
        db.chatAttachmentDao().upsert(here)
        db.chatAttachmentDao().upsert(there)

        sweeper().remove(listOf(here), now)

        assertTrue(db.chatAttachmentDao().getByMessage(here.messageEventId).isEmpty())
        assertEquals(1, db.chatAttachmentDao().getByChatRoomId(other).size)
        assertTrue(deleted.isEmpty(), "deleted what the other chat still shows: $deleted")
        assertTrue(stopped.isEmpty(), "stopped a torrent the other chat still seeds")
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `a file that will not delete keeps its row - for the next sweep`() = runBlocking {
        room()
        val gone = attachment('e', own = false, expires = now, seedingEnds = null)
        db.chatAttachmentDao().upsert(gone)
        val failing = AttachmentSweeper(db.chatAttachmentDao(), "/media", { error("disk full") }, null, null)

        assertEquals(1, failing.remove(listOf(gone), now).kept)
        assertEquals(1, db.chatAttachmentDao().getByMessage(gone.messageEventId).size, "the row went, and nothing says where its plaintext is")

        sweeper().sweep(now)
        assertTrue(db.chatAttachmentDao().getByMessage(gone.messageEventId).isEmpty())
        assertTrue(deleted.contains("/media/files/e"))
    }

    @Test
    fun `a server that refuses the delete keeps the key - and is asked again for as long as it takes`() = runBlocking {
        room()
        val gone = attachment('e', own = true, expires = now, seedingEnds = null)
        db.chatAttachmentDao().upsert(gone)
        var refuse = true
        var asked = 0
        val refusing = AttachmentSweeper(
            db.chatAttachmentDao(), "/media", { deleted += it }, { _, _, _ -> asked++; !refuse }, null,
            cleanups = db.mediaCleanupDao(),
        )

        refusing.sweep(now)
        assertTrue(db.chatAttachmentDao().getByMessage(gone.messageEventId).isEmpty(), "the row waited on the server")
        assertTrue(deleted.contains("/media/files/e"))
        val kept = db.mediaCleanupDao().getAll().single()
        assertEquals(gone.blossomUploadKeyHex, kept.uploadKeyHex, "the key that can delete the copy went with the row")

        // Further apart each time, and never given up.
        refusing.sweep(now + kotlin.time.Duration.parse("30m"))
        assertEquals(1, asked, "asked again before its time")
        refusing.sweep(now + kotlin.time.Duration.parse("1h"))
        assertEquals(2, asked)
        refusing.sweep(now + kotlin.time.Duration.parse("60d"))
        assertEquals(3, asked)
        assertEquals(3, db.mediaCleanupDao().getAll().single().attempts)

        refuse = false
        refusing.sweep(now + kotlin.time.Duration.parse("90d"))
        assertTrue(db.mediaCleanupDao().getAll().isEmpty())
    }

    @Test
    fun `with nowhere to keep the key - the row stays and is asked again`() = runBlocking {
        room()
        val gone = attachment('e', own = true, expires = now, seedingEnds = null)
        db.chatAttachmentDao().upsert(gone)
        val refusing = AttachmentSweeper(db.chatAttachmentDao(), "/media", { deleted += it }, { _, _, _ -> false }, null)

        refusing.sweep(now)
        refusing.sweep(now + kotlin.time.Duration.parse("365d"))
        assertEquals(1, db.chatAttachmentDao().getByMessage(gone.messageEventId).size, "the key was let go")
    }

    @Test
    fun `an upload no row names is deleted - and one a row names is left to the row`() = runBlocking {
        room()
        val owned = attachment('e', own = true, expires = null, seedingEnds = null).copy(blossomServer = "https://blossom.example")
        db.chatAttachmentDao().upsert(owned)
        fun record(hash: String) = mobi.giza.compose.database.model.MediaCleanup(
            server = "https://blossom.example", ciphertextSha256 = hash, uploadKeyHex = "1".repeat(64),
            createdAt = now, nextAttemptAt = now,
        )
        db.mediaCleanupDao().upsert(record(owned.ciphertextSha256))
        db.mediaCleanupDao().upsert(record("f".repeat(64)))
        db.mediaCleanupDao().upsert(record("d".repeat(64)).copy(nextAttemptAt = now + kotlin.time.Duration.parse("1h")))

        sweeper().sweep(now)

        assertEquals(listOf("f".repeat(64)), blossomDeletes.map { it.second }, "a send's copy was deleted under it, or the orphan was not")
        assertEquals(listOf("d".repeat(64)), db.mediaCleanupDao().getAll().map { it.ciphertextSha256 }, "a send still under way lost its record")
    }

    @Test
    fun `a copy is deleted from the server it was uploaded to - not the host its URL names`() = runBlocking {
        room()
        val gone = attachment('e', own = true, expires = now, seedingEnds = null)
            .copy(blossomUrl = "https://cdn.example/${"e".repeat(64)}", blossomServer = "https://blossom.example")
        db.chatAttachmentDao().upsert(gone)

        sweeper().sweep(now)

        assertEquals(listOf("https://blossom.example"), blossomDeletes.map { it.first })
    }

    @Test
    fun `a file a send or fetch is still writing is left alone`() = runBlocking {
        room()
        val gone = attachment('e', own = false, expires = now, seedingEnds = null)
        db.chatAttachmentDao().upsert(gone)

        MediaFileClaims.holding(listOf("/media/files/e")) { sweeper().sweep(now) }

        assertTrue("/media/files/e" !in deleted, "deleted a file a writer had claimed")
        assertEquals(1, db.chatAttachmentDao().getByMessage(gone.messageEventId).size, "dropped attachment row while file remained claimed")
        assertEquals(1, MediaFileClaims.holding(listOf("/media/files/e")) { sweeper().remove(listOf(gone), now).kept })

        // Once the claim is released, the next sweep removes both the files and the row.
        sweeper().sweep(now)
        assertTrue("/media/files/e" in deleted)
        assertTrue(db.chatAttachmentDao().getByMessage(gone.messageEventId).isEmpty())
    }

    @Test
    fun `files no row names are swept once they are old enough`() = runBlocking {
        room()
        val named = attachment('e', own = false, expires = null, seedingEnds = null)
        db.chatAttachmentDao().upsert(named)
        val old = now.toEpochMilliseconds() - 2 * 3_600_000
        val fresh = now.toEpochMilliseconds() - 60_000
        val listing = mapOf(
            "/media" to listOf("/media/${"e".repeat(64)}" to old, "/media/${"9".repeat(64)}" to old, "/media/${"8".repeat(64)}" to fresh, "/media/notes.txt" to old),
            "/media/files" to listOf("/media/files/e" to old, "/media/files/${"7".repeat(64)}" to old),
        )
        val sweeping = AttachmentSweeper(db.chatAttachmentDao(), "/media", { deleted += it }, null, null, listFiles = { listing[it].orEmpty() })

        val swept = sweeping.sweep(now)

        assertEquals(2, swept.orphansDeleted)
        assertEquals(setOf("/media/${"9".repeat(64)}", "/media/files/${"7".repeat(64)}"), deleted.toSet())
    }
}
