package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import mobi.giza.compose.managers.DisappearingMessageSweeper
import mobi.giza.compose.nostr.DeliveryStatus
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.Relays
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.NotesToSelf

/**
 * docs/notes-to-self.md: a note written on one device, and what a second device holding the same
 * key makes of it.
 *
 * Two in-memory databases stand in for two installs of one profile. The note travels as the real
 * wrap the first device sealed to itself, handed to the second through the same funnel a relay's
 * event takes.
 */
class NotesToSelfJvmTest {

    private val keys = KeyPair()
    private val user = keys.pubKey.toHexKey()
    private val relay = "wss://relay.example"

    private val deviceA: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val deviceB: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() {
        deviceA.close()
        deviceB.close()
        runCatching { deviceC.close() }
    }

    private fun repository(db: GizaDatabase) = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))

    private suspend fun seedProfile(db: GizaDatabase) {
        val nostrEventId = user.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = user, userName = "me", nostrEventId = nostrEventId))
    }

    private suspend fun notesRoom(db: GizaDatabase): LocalChatRoom {
        seedProfile(db)
        return assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, emptyList()))
    }

    private suspend fun onlyNote(db: GizaDatabase, room: LocalChatRoom): GiftWrapPayload =
        db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single()

    /**
     * Writes [text] as [db]'s first note and returns the wraps it sealed, as a relay would hold
     * them. A seal does not name its payload, so this only works for a device's first note.
     */
    private suspend fun writeNote(db: GizaDatabase, text: String): List<NostrEvent> {
        val room = notesRoom(db)
        val repository = repository(db)
        repository.sendChatMessage(text = text, localChatRoom = room)
        val payload = onlyNote(db, room)
        repository.sealGiftWrapPayload(payload, NostrSignerSync(keys))
        return db.giftWrapSealDao().getAllGiftWrapSeals()
            .map { seal -> assertNotNull(db.nostrEventDao().getNostrEventById(assertNotNull(seal.giftWrapMessageId))) }
    }

    private suspend fun receive(db: GizaDatabase, wrap: NostrEvent) = db.nostrDao().storeNostrEvent(
        nostrEvent = wrap,
        relayURL = relay,
        synchronizationRelayURLs = listOf(relay),
        level = 0,
        activeKeyPair = keys,
    )

    @Test
    fun `the room of one is the notes room`() = runBlocking {
        val room = notesRoom(deviceA)
        assertEquals(NotesToSelf.roomIdFor(user), room.chatRoom.id)
        assertTrue(room.isNotesToSelf)
    }

    @Test
    fun `a note is sealed once, to its author`() = runBlocking {
        val wraps = writeNote(deviceA, "milk")
        assertEquals(1, wraps.size)
        assertEquals(listOf(user), wraps.single().tags.filter { it[0] == "p" }.map { it[1] })
    }

    @Test
    fun `a note's rumor names its author`() = runBlocking {
        writeNote(deviceA, "milk")
        val payload = onlyNote(deviceA, notesRoom(deviceA))
        assertEquals(listOf(user), payload.tags.filter { it[0] == "p" }.map { it[1] })
        // The room id is derived from author and p tags together, so naming the author moves nothing.
        assertEquals(NotesToSelf.roomIdFor(user), payload.aggregatedParticipantsPublicKey())
    }

    @Test
    fun `a second device files what the first wrote, as the user's own and saved`() = runBlocking {
        val wrap = writeNote(deviceA, "milk").single()
        seedProfile(deviceB)
        receive(deviceB, wrap)

        val room = assertNotNull(deviceB.chatRoomDao().findChatRoomById(NotesToSelf.roomIdFor(user)))
        assertTrue(room.isNotesToSelf)
        assertEquals(listOf(user), room.localParticipants.map { it.participant.participantPublicKey })
        val line = deviceB.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single()
        assertEquals("milk", line.chatMessage.content)
        assertTrue(line.chatMessage.isUserMessage)
        assertEquals(DeliveryStatus.Sent(0, 0), line.deliveryStatus)
    }

    @Test
    fun `notes travel both ways`() = runBlocking {
        val fromA = writeNote(deviceA, "from a").single()
        val fromB = writeNote(deviceB, "from b").single()
        receive(deviceA, fromB)
        receive(deviceB, fromA)

        for (db in listOf(deviceA, deviceB)) {
            val lines = db.chatMessageDao().getChatMessagesByChatRoomId(NotesToSelf.roomIdFor(user))
            assertEquals(setOf("from a", "from b"), lines.map { it.chatMessage.content }.toSet())
            assertTrue(lines.all { it.chatMessage.isUserMessage })
        }
    }

    @Test
    fun `a note coming back to the device that wrote it, or arriving twice, files nothing more`() = runBlocking {
        val wrap = writeNote(deviceA, "milk").single()
        receive(deviceA, wrap)
        assertEquals(1, deviceA.chatMessageDao().getChatMessagesByChatRoomId(NotesToSelf.roomIdFor(user)).size)

        seedProfile(deviceB)
        receive(deviceB, wrap)
        receive(deviceB, wrap)
        assertEquals(1, deviceB.chatMessageDao().getChatMessagesByChatRoomId(NotesToSelf.roomIdFor(user)).size)
    }

    @Test
    fun `in a conversation too, a second device files the user's own half`() = runBlocking {
        val alice = KeyPair().pubKey.toHexKey()
        seedProfile(deviceA)
        deviceA.nostrEventDao().upsert(NostrEvent(id = alice.take(63) + "f", pubKey = alice, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        deviceA.profileDao().upsert(Profile(publicKey = alice, userName = "alice", nostrEventId = alice.take(63) + "f"))
        val room = assertNotNull(deviceA.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice)))
        val repository = repository(deviceA)
        repository.sendChatMessage(text = "hi alice", localChatRoom = room)
        repository.sealGiftWrapPayload(onlyNote(deviceA, room), NostrSignerSync(keys))
        val ownCopy = deviceA.giftWrapSealDao().getAllGiftWrapSeals()
            .map { assertNotNull(deviceA.nostrEventDao().getNostrEventById(assertNotNull(it.giftWrapMessageId))) }
            .single { wrap -> wrap.tags.any { it[0] == "p" && it[1] == user } }

        seedProfile(deviceB)
        receive(deviceB, ownCopy)

        val line = deviceB.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single()
        assertEquals("hi alice", line.chatMessage.content)
        assertTrue(line.chatMessage.isUserMessage)
    }

    @Test
    fun `notes are kept by default on every device, and a chosen expiry still applies`() = runBlocking {
        val store = DisappearingSettingsStore(deviceA)
        store.saveDefault(user, DisappearingMessages.HOUR)
        val room = notesRoom(deviceA)
        assertEquals(DisappearingMessages.OFF, store.policyFor(room.chatRoom.id, user))

        repository(deviceA).sendChatMessage(text = "kept", localChatRoom = room)
        assertNull(onlyNote(deviceA, room).expiresAt)

        store.saveOverride(room.chatRoom.id, DisappearingMessages.HOUR)
        assertEquals(DisappearingMessages.HOUR, store.policyFor(room.chatRoom.id, user))
    }

    @Test
    fun `a note goes to the defaults and to the user's own DM relays`() = runBlocking {
        seedProfile(deviceA)
        val relayList = NostrSignerSync(keys).signNormal<Event>(
            createdAt = 1_000L,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://mine.example")),
            content = "",
        )
        deviceA.nostrEventDao().upsert(
            NostrEvent(
                id = relayList.id, pubKey = relayList.pubKey, kind = relayList.kind, tags = relayList.tags,
                content = relayList.content, sig = relayList.sig, createdAt = Instant.fromEpochSeconds(relayList.createdAt),
            )
        )

        val wrap = writeNote(deviceA, "milk").single()

        val targets = deviceA.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(wrap.id).map { it.relayURL }.toSet()
        assertEquals((Relays.DefaultDMRelayList.map { it.url } + "wss://mine.example/").toSet(), targets)
    }

    // -- Phase 4: deleting a note (D8) --

    private val deviceC: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    /** Seals [payload] on [db] and returns the wraps that sealing made. */
    private suspend fun seal(db: GizaDatabase, payload: GiftWrapPayload): List<NostrEvent> {
        fun wrapIds(seals: List<mobi.giza.compose.database.model.GiftWrapSeal>) = seals.mapNotNull { it.giftWrapMessageId }.toSet()
        val before = wrapIds(db.giftWrapSealDao().getAllGiftWrapSeals())
        repository(db).sealGiftWrapPayload(payload, NostrSignerSync(keys))
        return (wrapIds(db.giftWrapSealDao().getAllGiftWrapSeals()) - before)
            .map { assertNotNull(db.nostrEventDao().getNostrEventById(it)) }
    }

    /** Deletes [db]'s only note and returns the deletion's wrap, as a relay would hold it. */
    private suspend fun deleteOnlyNote(db: GizaDatabase): NostrEvent {
        val room = notesRoom(db)
        val line = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single()
        assertTrue(repository(db).deleteNoteToSelf(room, line.chatMessage))
        val deletion = db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(DeletionRequestEvent.KIND)).single()
        return seal(db, deletion).single()
    }

    /** Whether any table [db] has still holds [words]: the line, the payload, or a wrap's plaintext. */
    private suspend fun holdsWords(db: GizaDatabase, words: String): Boolean {
        val roomId = NotesToSelf.roomIdFor(user)
        val lines = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).any { it.chatMessage.content.contains(words) }
        val payloads = db.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(14)).any { it.content.contains(words) }
        return lines || payloads
    }

    @Test
    fun `deleting a note removes it here and, by its kind 5, on another device`() = runBlocking {
        val note = writeNote(deviceA, "milk").single()
        seedProfile(deviceB)
        receive(deviceB, note)
        assertTrue(holdsWords(deviceB, "milk"))

        val deletion = deleteOnlyNote(deviceA)
        assertFalse(holdsWords(deviceA, "milk"))
        assertTrue(deviceA.disappearingDao().isTombstoned(note.id), "the note's wrap would be opened again on a sync")
        // The deletion names the note's rumor, and is addressed to the author like every note.
        val deletionPayload = deviceA.giftWrapPayloadDao().getByChatRoomAndKinds(NotesToSelf.roomIdFor(user), listOf(DeletionRequestEvent.KIND)).single()
        assertEquals(listOf(user), deletionPayload.tags.filter { it[0] == "p" }.map { it[1] })
        assertNull(deletionPayload.expiresAt, "the record of a deletion must last as long as the notes do")

        receive(deviceB, deletion)
        assertFalse(holdsWords(deviceB, "milk"))
        assertTrue(deviceB.disappearingDao().isTombstoned(note.id))

        // The note's own wrap, served again, files nothing.
        receive(deviceB, note)
        assertFalse(holdsWords(deviceB, "milk"))
    }

    @Test
    fun `a deletion that arrives before its note means the note is never filed`() = runBlocking {
        val note = writeNote(deviceA, "milk").single()
        val deletion = deleteOnlyNote(deviceA)

        seedProfile(deviceB)
        receive(deviceB, deletion)
        receive(deviceB, note)

        assertFalse(holdsWords(deviceB, "milk"))
        assertTrue(deviceB.chatMessageDao().getChatMessagesByChatRoomId(NotesToSelf.roomIdFor(user)).isEmpty())
        assertTrue(deviceB.disappearingDao().isTombstoned(note.id))
    }

    @Test
    fun `a restore that syncs a deleted note and its deletion shows nothing, in either order`() = runBlocking {
        val note = writeNote(deviceA, "milk").single()
        val deletion = deleteOnlyNote(deviceA)

        seedProfile(deviceC)
        receive(deviceC, note)
        receive(deviceC, deletion)
        receive(deviceC, note)
        assertFalse(holdsWords(deviceC, "milk"))
        assertTrue(deviceC.chatMessageDao().getChatMessagesByChatRoomId(NotesToSelf.roomIdFor(user)).isEmpty())
        deviceC.close()
    }

    @Test
    fun `only a note to self is deleted this way, and only the owner's kind 5 deletes one`() = runBlocking {
        val alice = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()
        seedProfile(deviceA)
        deviceA.nostrEventDao().upsert(NostrEvent(id = aliceHex.take(63) + "f", pubKey = aliceHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        deviceA.profileDao().upsert(Profile(publicKey = aliceHex, userName = "alice", nostrEventId = aliceHex.take(63) + "f"))
        val conversation = assertNotNull(deviceA.nostrNip17Dao().createNip17ChatRoom(user, listOf(aliceHex)))
        repository(deviceA).sendChatMessage(text = "hi alice", localChatRoom = conversation)
        val line = deviceA.chatMessageDao().getChatMessagesByChatRoomId(conversation.chatRoom.id).single()

        assertFailsWith<IllegalArgumentException> { repository(deviceA).deleteNoteToSelf(conversation, line.chatMessage) }
        assertEquals(1, deviceA.chatMessageDao().getChatMessagesByChatRoomId(conversation.chatRoom.id).size)
    }

    @Test
    fun `deleting a permanent note under a finite notes-room override keeps a non-expiring deletion across sweep and delayed delivery`() = runBlocking {
        val roomId = NotesToSelf.roomIdFor(user)
        val note = writeNote(deviceA, "keep-forever-then-delete").single()
        seedProfile(deviceB)
        receive(deviceB, note)
        assertTrue(holdsWords(deviceB, "keep-forever-then-delete"))

        // Enable a finite disappearing override AFTER the permanent note was already written.
        DisappearingSettingsStore(deviceA).saveOverride(roomId, DisappearingMessages.HOUR)
        DisappearingSettingsStore(deviceB).saveOverride(roomId, DisappearingMessages.HOUR)

        val deletion = deleteOnlyNote(deviceA)
        val deletionPayloadA = deviceA.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND))
            .single()
        assertNull(deletionPayloadA.expiresAt, "notes-room kind 5 must not expire under a finite override")
        assertNull(DisappearingMessages.expirationOf(deletionPayloadA.tags, deletionPayloadA.createdAt.epochSeconds))
        assertTrue(deletion.tags.none { it.isNotEmpty() && it[0] == "expiration" })

        val later = Instant.fromEpochSeconds(deletionPayloadA.createdAt.epochSeconds + DisappearingMessages.HOUR * 2)
        DisappearingMessageSweeper.sweep(deviceA, { _, _ -> true }, now = later)
        assertEquals(
            1,
            deviceA.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND)).size,
            "notes-room deletion record must survive retention sweep",
        )

        // Delayed delivery to offline deviceB deletes the permanent note and stays non-expiring across sweep.
        receive(deviceB, deletion)
        assertFalse(holdsWords(deviceB, "keep-forever-then-delete"))
        assertTrue(deviceB.disappearingDao().isTombstoned(note.id))
        val deletionPayloadB = deviceB.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND))
            .single()
        assertNull(deletionPayloadB.expiresAt)
        DisappearingMessageSweeper.sweep(deviceB, { _, _ -> true }, now = later)
        assertEquals(
            1,
            deviceB.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND)).size,
        )
    }

    @Test
    fun `a fresh restore after a finite notes-room override window still honors the kind-5 deletion and drops the permanent note`() = runBlocking {
        val roomId = NotesToSelf.roomIdFor(user)
        val note = writeNote(deviceA, "restore-must-not-show").single()
        DisappearingSettingsStore(deviceA).saveOverride(roomId, DisappearingMessages.HOUR)
        val deletion = deleteOnlyNote(deviceA)
        val deletionPayloadA = deviceA.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND))
            .single()
        assertNull(deletionPayloadA.expiresAt)

        seedProfile(deviceC)
        DisappearingSettingsStore(deviceC).saveOverride(roomId, DisappearingMessages.HOUR)
        receive(deviceC, deletion)
        val later = Instant.fromEpochSeconds(deletionPayloadA.createdAt.epochSeconds + DisappearingMessages.HOUR * 2)
        DisappearingMessageSweeper.sweep(deviceC, { _, _ -> true }, now = later)
        assertEquals(
            1,
            deviceC.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DeletionRequestEvent.KIND)).size,
        )

        receive(deviceC, note)
        assertFalse(holdsWords(deviceC, "restore-must-not-show"))
        assertTrue(deviceC.chatMessageDao().getChatMessagesByChatRoomId(roomId).isEmpty())
        assertTrue(deviceC.disappearingDao().isTombstoned(note.id))
        deviceC.close()
    }
}
