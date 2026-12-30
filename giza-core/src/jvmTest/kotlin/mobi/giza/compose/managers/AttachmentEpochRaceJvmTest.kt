package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.media.AttachmentCrypto
import mobi.giza.compose.nostr.media.AttachmentEpochMovedException
import mobi.giza.compose.nostr.media.AttachmentEpochs
import mobi.giza.compose.nostr.media.AttachmentMessageReplacedException
import mobi.giza.compose.nostr.media.AttachmentRekeyer
import mobi.giza.compose.nostr.media.AttachmentSender
import mobi.giza.compose.nostr.media.AttachmentSweeper
import mobi.giza.compose.nostr.media.MediaSecrets
import mobi.giza.compose.nostr.media.OutgoingFile
import mobi.giza.compose.nostr.media.TorrentSeeder

/**
 * The epoch race, fixed at the source (docs/p2p-media-webtorrent.md, Phase 5). A file is keyed
 * from the epoch of the message that carries it, so a commit between encrypting a file and
 * sending its message used to send a message whose file no receiver could open. Now the message
 * goes out in its files' epoch or not at all, and when the group has moved the files are
 * encrypted again under the new one and the message queued again in its place.
 *
 * The app sends; a stand-in is the other member, who reads what arrives and opens the file.
 */
class AttachmentEpochRaceJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val chatRepository = DatabaseChatRepository(db, scope)
    private val nostrRepository = DatabaseNostrRepository(db, scope)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private val keyPair = KeyPair()
    private val user = keyPair.pubKey.toHexKey()
    private val signer = NostrSignerInternal(keyPair)
    private val roomId = KeyPair().pubKey.toHexKey()
    private val member = MarmotStandIn()
    private lateinit var routingId: String
    private val file = Random(9).nextBytes(4_000)

    private val files = mutableMapOf<String, ByteArray>()
    private val stopped = mutableListOf<String>()

    private val seeder = object : TorrentSeeder {
        override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) = Unit
        override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>) = ""
    }

    private val sender = AttachmentSender(seeder, "/media", { path, bytes -> files[path] = bytes }, copies = null, chatRepository)

    private val rekeyer = AttachmentRekeyer(
        database = db,
        seeder = seeder,
        directory = "/media",
        readFile = { files[it] },
        writeFile = { path, bytes -> files[path] = bytes },
        copies = null,
        sweeper = AttachmentSweeper(db.chatAttachmentDao(), "/media", { files.remove(it) }, deleteBlossom = null, stopTorrent = { stopped += it }),
        groupFor = { db.marmotEngine.groupFor(it) },
    )

    private suspend fun room() = db.chatRoomDao().findChatRoomById(roomId)!!
    private suspend fun appGroup() = db.marmotEngine.groupFor(routingId)!!

    /** A room the app made, with peer-to-peer files allowed, and the stand-in in it. */
    private suspend fun roomWithMember() {
        MarmotStandIn.seedProfile(db, user, "us")
        MarmotStandIn.seedProfile(db, member.hex, "Dana")
        val created = MarmotGroupFactory.create(
            creator = keyPair, roomId = roomId, name = "room", description = null,
            adminPublicKeys = listOf(user), relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        routingId = created.routingId
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = roomId, activeUserPublicKey = user, relayHint = null, defaultSubject = "room",
                description = null, mlsGroupState = created.group.saveState().encodeTls().toHexKey(),
            )
        )
        chatRepository.recordMarmotRouting(chatRoomId = roomId, routingId = routingId)
        chatRepository.reconcileAdmins(roomId)

        val earlier = db.giftWrapPayloadDao().getAllGiftWrapUnsigned().map { it.id }.toSet()
        member.makeBundle()
        chatRepository.inviteMember(
            room(), member.hex,
            MarmotKeyPackage(
                id = member.hex + "0", publicKey = member.hex,
                tlsEncodedMarmotKeyPackage = member.bundle.keyPackage.toTlsBytes(), profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val welcome = db.giftWrapPayloadDao().getAllGiftWrapUnsigned().single { it.kind == WelcomeEvent.KIND && it.id !in earlier }
        val welcomeEvent = WelcomeEvent(id = welcome.id, pubKey = user, createdAt = welcome.createdAt.epochSeconds, tags = welcome.tags, content = welcome.content, sig = "")
        member.manager.processWelcome(Base64.decode(welcomeEvent.welcomeBase64()), member.bundle)
        member.inbound.trackGroup(routingId)
    }

    /** The relay's OK on the newest commit the app put on the wire, which the stand-in then applies: the epoch moves. */
    private suspend fun aCommitLands(commit: suspend () -> Unit = { chatRepository.promoteMember(room(), member.hex) }) {
        commit()
        val event = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 50)
            .filter { it.kind == GroupEvent.KIND }
            .filter { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
            .first { db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(it.id)?.status == "pending" }
        nostrRepository.broadcastProcessed(db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(event.id)!!, "published")
        member.inbound.processGroupEvent(event.toGroupEvent(user)!!)
    }

    private suspend fun sendFile(voice: mobi.giza.compose.nostr.media.voice.VoiceNoteMeta? = null): HexKey {
        val (epoch, secret) = MediaSecrets.current(appGroup())
        val outgoing = if (voice == null) {
            OutgoingFile(file, "notes.bin", "application/octet-stream")
        } else {
            OutgoingFile(file, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.FILENAME, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.MEDIA_TYPE, voice)
        }
        return sender.send(
            room(), outgoing, "look",
            mediaSecret = secret, policy = appGroup().currentGroupState().encryptedMedia, messageExpiresAt = null, epoch = epoch,
        )
    }

    private suspend fun sendQueued(id: HexKey) = marmotRepository.encryptAndSendMarmotInnerEvent(db.marmotInnerEventDao().getById(id)!!, signer)

    /** What the stand-in makes of the message once it arrives: the file it opens, with the key of the epoch it is in. */
    private suspend fun memberOpens(id: HexKey): ByteArray {
        val wire = db.nostrEventDao().getNostrEventById(db.marmotInnerEventDao().getById(id)!!.marmotGroupEventId!!)!!
        val arrived = assertIs<GroupEventResult.ApplicationMessage>(member.inbound.processGroupEvent(wire.toGroupEvent(user)!!))
        val reference = EncryptedMediaV2.parseImetaTag(Event.fromJson(arrived.innerEventJson).tags.single { it[0] == "imeta" })
        val ciphertext = assertNotNull(files["/media/${reference.ciphertextSha256.toHexKey()}"])
        return AttachmentCrypto.decryptForGroup(ciphertext, MediaSecrets.current(member.manager.getGroup(routingId)!!).second, reference)
    }

    @Test
    fun `with no commit in between, the message goes out in its file's epoch and the member opens it`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        assertEquals(appGroup().epoch, db.chatAttachmentDao().getByMessage(id).single().epoch, "the sent file's epoch was not recorded with it")

        sendQueued(id)

        assertContentEquals(file, memberOpens(id))
    }

    @Test
    fun `a commit between the file and its message holds the message, and the file goes again under the new epoch`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        val first = db.chatAttachmentDao().getByMessage(id).single()
        aCommitLands()
        assertEquals(first.epoch!! + 1, appGroup().epoch)

        val reported = CompletableDeferred<HexKey>()
        val listening = launch(start = CoroutineStart.UNDISPATCHED) { reported.complete(AttachmentEpochs.epochMoved.first()) }
        val stale = db.marmotInnerEventDao().getById(id)!!
        assertFailsWith<AttachmentEpochMovedException> { marmotRepository.encryptAndSendMarmotInnerEvent(stale, signer) }
        assertEquals(id, withTimeout(5_000) { reported.await() })
        listening.cancel()
        assertNull(db.marmotInnerEventDao().getById(id)!!.marmotGroupEventId, "the message went out in the wrong epoch")

        val replacement = assertNotNull(rekeyer.rekey(id))
        assertNull(db.marmotInnerEventDao().getById(id), "the first message is still queued")
        assertEquals(replacement, db.chatMessageDao().getChatMessagesByMarmotInnerEventId(replacement)?.marmotInnerEventId, "the chat line lost its message")
        val again = db.chatAttachmentDao().getByMessage(replacement).single()
        assertEquals(appGroup().epoch, again.epoch)
        assertTrue(again.ciphertextSha256 != first.ciphertextSha256)
        assertNull(files["/media/${first.ciphertextSha256}"], "the first ciphertext was left behind")
        assertEquals(listOf(first.infoHash), stopped)
        assertContentEquals(file, files[again.localPath], "the sender's own copy went with the old ciphertext")

        // The copy the queue read before the swap is never sent.
        assertFailsWith<AttachmentMessageReplacedException> { marmotRepository.encryptAndSendMarmotInnerEvent(stale, signer) }

        sendQueued(replacement)
        assertContentEquals(file, memberOpens(replacement))
    }

    @Test
    fun `a voice message encrypted again keeps its duration and waveform`() = runBlocking<Unit> {
        // docs/voice-messages.md, D7: the new imeta tag is built from the one it replaces.
        roomWithMember()
        val voice = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta(7, List(64) { it })
        val id = sendFile(voice)
        aCommitLands()
        val replacement = assertNotNull(rekeyer.rekey(id))

        val tag = db.marmotInnerEventDao().getById(replacement)!!.tags.single { it[0] == "imeta" }
        assertEquals(voice, mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.fromImeta(tag))
        val row = db.chatAttachmentDao().getByMessage(replacement).single()
        assertEquals(7, row.durationSeconds)
        assertEquals(voice.waveform.joinToString(" "), row.waveform)
        sendQueued(replacement)
        assertContentEquals(file, memberOpens(replacement))
    }

    @Test
    fun `a message whose files are already in the group's epoch is left alone`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()

        assertNull(rekeyer.rekey(id))
        assertNotNull(db.marmotInnerEventDao().getById(id))
    }

    // --- Found in review -------------------------------------------------------------------

    @Test
    fun `a message that goes out takes the expiry it went out with`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        sendQueued(id)

        val wire = db.nostrEventDao().getNostrEventById(db.marmotInnerEventDao().getById(id)!!.marmotGroupEventId!!)!!
        val attachment = db.chatAttachmentDao().getByMessage(id).single()
        assertEquals(
            mobi.giza.compose.nostr.media.MediaLifetimes.seedingEndsAt(wire.createdAt.epochSeconds, null),
            attachment.seedingEndsAt?.epochSeconds,
            "the seeding end is still the one made when the file was written",
        )
    }

    @Test
    fun `re-keying obeys the group's policy as it now stands`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        // The commit that moves the epoch is the one that turns peer-to-peer files off.
        aCommitLands { chatRepository.setPeerToPeerFiles(room(), allowed = false) }
        assertFailsWith<AttachmentEpochMovedException> { sendQueued(id) }

        // No server to copy to, and the torrent no longer allowed: nowhere to go, so nothing is
        // queued in place of the first, rather than a message carrying a locator the group refuses.
        assertFailsWith<IllegalStateException> { rekeyer.rekey(id) }
        assertNotNull(db.marmotInnerEventDao().getById(id))
        assertNull(db.marmotInnerEventDao().getById(id)!!.marmotGroupEventId)
    }

    @Test
    fun `a file in a message still queued is not swept on its provisional times`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        val dao = db.chatAttachmentDao()
        val row = dao.getByMessage(id).single()
        // Written with times from when it was queued, long past by the time it goes.
        val longAgo = kotlin.time.Instant.fromEpochSeconds(1)
        dao.setMessageExpiry(row.messageEventId, row.position, longAgo, longAgo)
        val sweeper = AttachmentSweeper(dao, "/media", { files.remove(it) }, deleteBlossom = null, stopTorrent = { stopped += it })

        sweeper.sweep(kotlin.time.Clock.System.now())
        assertNotNull(dao.getByMessage(id).singleOrNull(), "a queued message lost its file before it went")
        assertTrue(dao.getSeeding(kotlin.time.Clock.System.now()).any { it.messageEventId == id }, "not seeded again after a restart while queued")

        sendQueued(id)
        assertTrue(dao.getByMessage(id).single().messageExpiresAt != longAgo, "the send did not give it its real times")
    }

    @Test
    fun `a re-key cut short after its swap still holds the old Blossom copy's key`() = runBlocking<Unit> {
        roomWithMember()
        val id = sendFile()
        val dao = db.chatAttachmentDao()
        val first = dao.getByMessage(id).single()
        val server = "https://blossom.example"
        dao.upsert(first.copy(blossomUrl = "$server/${first.ciphertextSha256}", blossomServer = server, blossomUploadKeyHex = "ab".repeat(32)))
        aCommitLands()
        assertFailsWith<AttachmentEpochMovedException> { sendQueued(id) }

        val deleted = mutableListOf<String>()
        fun rekeyer(deleteBlossom: suspend (String, String, String) -> Boolean) = AttachmentRekeyer(
            database = db, seeder = seeder, directory = "/media",
            readFile = { files[it] }, writeFile = { path, bytes -> files[path] = bytes }, copies = null,
            sweeper = AttachmentSweeper(dao, "/media", { files.remove(it) }, deleteBlossom = deleteBlossom, stopTorrent = { stopped += it }, cleanups = db.mediaCleanupDao()),
            groupFor = { db.marmotEngine.groupFor(it) },
        )

        // The process goes away the moment the swap commits, before the old copy is deleted.
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            rekeyer { _, _, _ -> throw kotlinx.coroutines.CancellationException("killed") }.rekey(id)
        }
        assertTrue(dao.getByMessage(id).isEmpty(), "the swap did not commit")
        val kept = db.mediaCleanupDao().getAll().single()
        assertEquals(server, kept.server)
        assertEquals(first.ciphertextSha256, kept.ciphertextSha256)
        assertEquals("ab".repeat(32), kept.uploadKeyHex)
        assertTrue(kept.nextAttemptAt <= kotlin.time.Clock.System.now(), "the old copy waits on a delay meant for sends under way")

        // The next sweep deletes it with that key, and the record goes.
        AttachmentSweeper(dao, "/media", { files.remove(it) }, deleteBlossom = { s, sha, key -> deleted += "$s $sha $key"; true }, stopTorrent = null, cleanups = db.mediaCleanupDao())
            .sweep(kotlin.time.Clock.System.now())
        assertEquals(listOf("$server ${first.ciphertextSha256} ${"ab".repeat(32)}"), deleted)
        assertTrue(db.mediaCleanupDao().getAll().isEmpty())
    }
}
