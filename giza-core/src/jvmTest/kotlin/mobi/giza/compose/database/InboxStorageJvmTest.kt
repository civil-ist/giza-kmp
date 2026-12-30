package mobi.giza.compose.database

import androidx.room3.Room
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.GroupInboxWrapLimits
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxWrap
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.InboxKeyCeremonyMessage
import mobi.giza.compose.database.model.InboxKeyCeremonyStage
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents

/**
 * Where a group's inbox is kept (docs/group-inbox.md, Phase 3): redelivery changes nothing,
 * a wipe keeps the key's name and loses its secret, and nothing a signing path reads can find a
 * threshold-1 key.
 */
class InboxStorageJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val room = "f".repeat(64)
    private val admin = "a".repeat(64)

    @AfterTest
    fun close() = db.close()

    private fun seedRoom(roomId: String = room) = runBlocking {
        // A room belongs to a profile, which belongs to the event that made it.
        val profileEvent = "9".repeat(64)
        db.nostrEventDao().upsert(NostrEvent(id = profileEvent, pubKey = admin, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = admin, nostrEventId = profileEvent))
        db.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = admin, subject = "Ekklesia", description = "", mlsGroupState = null))
    }

    private fun completedCeremonyAndKey() = runBlocking {
        seedRoom()
        db.inboxKeyDao().upsertCeremony(
            InboxKeyCeremony(
                id = "c".repeat(64),
                chatRoomId = room,
                generation = 0,
                coordinatorPublicKey = admin,
                userPublicKey = admin,
                participantPublicKeys = InboxKeyCeremony.formatParticipants(listOf(admin, "b".repeat(64))),
                stage = InboxKeyCeremonyStage.COMPLETE,
                hostPublicKey = "02" + "1".repeat(64),
                round1Random = "2".repeat(64),
                round2AuxRandom = "3".repeat(64),
                inboxPublicKey = "e".repeat(64),
            )
        )
        db.inboxKeyDao().upsertKey(
            InboxKey(
                chatRoomId = room,
                userPublicKey = admin,
                generation = 0,
                publicKey = "e".repeat(64),
                secretKey = "5".repeat(64),
                recoveryData = "66",
                ceremonyId = "c".repeat(64),
            )
        )
    }

    @Test
    fun `a ceremony message delivered twice is kept once, as first received`() = runBlocking {
        completedCeremonyAndKey()
        val first = InboxKeyCeremonyMessage("c".repeat(64), admin, admin, InboxKeyRitualEvents.HOST_KEY, "first")
        assertTrue(db.inboxKeyDao().insertMessage(first) > 0)
        assertEquals(-1L, db.inboxKeyDao().insertMessage(first.copy(payload = "second")))
        assertEquals("first", db.inboxKeyDao().getMessage("c".repeat(64), admin, admin, InboxKeyRitualEvents.HOST_KEY)?.payload)
    }

    @Test
    fun `a wrap or a rumor delivered twice is one row`() = runBlocking {
        seedRoom()
        val now = Instant.fromEpochSeconds(10)
        val wrap = GroupInboxWrap(id = "1".repeat(64), chatRoomId = room, wrapJson = "{}", wrapCreatedAt = 10, receivedAt = now)
        db.groupInboxDao().insertWrap(wrap, now = now)
        db.groupInboxDao().insertWrap(wrap.copy(wrapJson = "{\"again\":true}"), now = now)
        assertEquals(listOf(wrap.id to wrap.wrapJson), db.groupInboxDao().getUnopenedWraps(room).map { it.id to it.wrapJson })

        val message = GroupInboxMessage(
            chatRoomId = room, rumorId = "2".repeat(64), wrapId = wrap.id, conversationId = "x",
            participants = "b".repeat(64), senderPublicKey = "b".repeat(64), kind = 14,
            rumorJson = "{}", createdAt = 5, generation = 0, outgoing = false,
        )
        db.groupInboxDao().insertMessage(message)
        db.groupInboxDao().insertMessage(message.copy(wrapId = "3".repeat(64)))
        assertEquals(listOf(message.wrapId), db.groupInboxDao().getMessages(room).map { it.wrapId })
        assertEquals(1, db.groupInboxDao().observeUnreadCount(room).first())

        db.groupInboxDao().markOpened(wrap.id, 0)
        assertEquals(0, db.groupInboxDao().observeUnopenedCount(room).first())
    }

    @Test
    fun `wrap budgets cover rows UTF-8 bytes duplicates and expired pending mail`() = runBlocking<Unit> {
        seedRoom()
        val otherRoom = "e".repeat(64)
        seedRoom(otherRoom)
        val dao = db.groupInboxDao()
        val now = Instant.fromEpochSeconds(2_000_000_000)
        val limits = GroupInboxWrapLimits(
            roomRows = 2,
            roomBytes = 8,
            globalRows = 3,
            globalBytes = 12,
            recoveryWindow = 10.seconds,
        )

        fun id(value: Int) = value.toString(16).padStart(64, '0')
        fun row(value: Int, roomId: String = room, json: String = "{}", at: Instant = now) = GroupInboxWrap(
            id = id(value), chatRoomId = roomId, wrapJson = json, wrapCreatedAt = at.epochSeconds, receivedAt = at,
        )

        assertTrue(dao.insertWrap(row(1), limits, now) > 0)
        assertTrue(dao.insertWrap(row(2), limits, now) > 0)
        assertEquals(-1L, dao.insertWrap(row(1, json = "é".repeat(20), at = now - 20.seconds), limits, now + 20.seconds))
        assertEquals(setOf(id(1), id(2)), dao.getUnopenedWraps(room).map { it.id }.toSet(), "a duplicate prunes nothing")
        assertTrue(dao.insertWrap(row(3), limits, now) > 0)
        assertEquals(setOf(id(2), id(3)), dao.getUnopenedWraps(room).map { it.id }.toSet())
        assertEquals(2, dao.roomWrapCount(room))

        assertTrue(dao.insertWrap(row(4, otherRoom), limits, now) > 0)
        assertTrue(dao.insertWrap(row(5, otherRoom), limits, now) > 0)
        assertEquals(3, dao.globalWrapCount())

        dao.deleteWraps(room)
        dao.deleteWraps(otherRoom)
        val byteLimits = limits.copy(roomRows = 10, roomBytes = 5, globalRows = 10, globalBytes = 7)
        assertEquals(-1L, dao.insertWrap(row(10, json = "ééé"), byteLimits, now), "six UTF-8 bytes exceed five")
        assertTrue(dao.insertWrap(row(11, json = "éé"), byteLimits, now) > 0)
        assertTrue(dao.insertWrap(row(12, json = "éé"), byteLimits, now) > 0)
        assertEquals(4L, dao.roomWrapBytes(room))
        assertEquals(setOf(id(12)), dao.getUnopenedWraps(room).map { it.id }.toSet())
        assertTrue(dao.insertWrap(row(13, otherRoom, json = "éé"), byteLimits, now) > 0)
        assertEquals(4L, dao.globalWrapBytes())
        assertEquals(setOf(id(13)), dao.getUnopenedWraps(otherRoom).map { it.id }.toSet())

        dao.deleteWraps(room)
        dao.deleteWraps(otherRoom)
        val oldPending = row(20)
        val oldOpened = row(21).copy(openedGeneration = 0)
        assertTrue(dao.insertWrap(oldPending, limits, now) > 0)
        assertTrue(dao.insertWrapRow(oldOpened) > 0)
        val later = now + 11.seconds
        assertTrue(dao.insertWrap(row(22, at = later), limits, later) > 0)
        assertNull(dao.getWrap(oldPending.id))
        assertNotNull(dao.getWrap(oldOpened.id), "expiry removes pending ciphertext, not the opened ledger")
    }

    @Test
    fun `wrap and message row budgets evict deterministically across rooms`() = runBlocking<Unit> {
        seedRoom()
        val otherRoom = "e".repeat(64)
        seedRoom(otherRoom)
        val dao = db.groupInboxDao()
        val now = Instant.fromEpochSeconds(2_000_000_000)
        val limits = GroupInboxWrapLimits(
            roomRows = 2,
            roomBytes = 1024 * 1024L,
            globalRows = 3,
            globalBytes = 4 * 1024 * 1024L,
        )

        fun id(value: Int) = value.toString(16).padStart(64, '0')
        fun roomOf(value: Int) = if (value <= 3) room else otherRoom
        fun wrap(value: Int) = GroupInboxWrap(
            id = id(value),
            chatRoomId = roomOf(value),
            wrapJson = "{}",
            wrapCreatedAt = now.epochSeconds,
            receivedAt = now + value.seconds,
        )
        fun message(value: Int) = GroupInboxMessage(
            chatRoomId = roomOf(value),
            rumorId = id(100 + value),
            wrapId = id(value),
            conversationId = "conversation-$value",
            participants = "b".repeat(64),
            senderPublicKey = "b".repeat(64),
            kind = 14,
            rumorJson = "{\"value\":$value}",
            createdAt = value.toLong(),
            generation = 0,
            outgoing = false,
            receivedAt = now + value.seconds,
        )

        (1..5).forEach { value ->
            assertTrue(dao.insertWrap(wrap(value), limits, now) > 0)
            assertTrue(dao.insertMessage(message(value), limits) > 0)
            assertTrue(dao.roomWrapCount(roomOf(value)) <= 2)
            assertTrue(dao.globalWrapCount() <= 3)
            assertTrue(dao.roomMessageCount(roomOf(value)) <= 2)
            assertTrue(dao.globalMessageCount() <= 3)
        }

        assertNull(dao.getWrap(id(1)))
        assertNull(dao.getWrap(id(2)))
        assertNotNull(dao.getWrap(id(3)))
        assertNotNull(dao.getWrap(id(4)))
        assertNotNull(dao.getWrap(id(5)))
        assertEquals(setOf(id(103)), dao.getMessages(room).map { it.rumorId }.toSet())
        assertEquals(setOf(id(104), id(105)), dao.getMessages(otherRoom).map { it.rumorId }.toSet())
    }

    @Test
    fun `message UTF8 budgets cover complete rows and reject an oversized field`() = runBlocking<Unit> {
        seedRoom()
        val otherRoom = "e".repeat(64)
        seedRoom(otherRoom)
        val dao = db.groupInboxDao()
        val now = Instant.fromEpochSeconds(2_000_000_000)

        fun id(value: Int) = value.toString(16).padStart(64, '0')
        fun message(value: Int, roomId: String = room) = GroupInboxMessage(
            chatRoomId = roomId,
            rumorId = id(100 + value),
            wrapId = id(value),
            conversationId = "conversation",
            participants = "é",
            senderPublicKey = "b".repeat(64),
            kind = 14,
            rumorJson = "éé",
            createdAt = value.toLong(),
            generation = 0,
            outgoing = false,
            signingSessionId = "signing",
            receivedAt = now + value.seconds,
        )
        fun bytes(message: GroupInboxMessage) = listOfNotNull(
            message.chatRoomId,
            message.rumorId,
            message.wrapId,
            message.conversationId,
            message.participants,
            message.senderPublicKey,
            message.rumorJson,
            message.signingSessionId,
        ).sumOf { it.encodeToByteArray().size.toLong() }

        val unit = bytes(message(10))
        val limits = GroupInboxWrapLimits(
            roomRows = 10,
            roomBytes = unit * 2,
            globalRows = 10,
            globalBytes = unit * 3,
        )
        val oversized = message(200).copy(participants = "é".repeat(unit.toInt()))
        assertEquals(-1L, dao.insertMessage(oversized, limits))
        assertNull(dao.getMessage(room, oversized.rumorId))

        (10..12).forEach { value ->
            dao.insertWrapRow(
                GroupInboxWrap(
                    id = id(value), chatRoomId = room, wrapJson = "ciphertext-$value",
                    wrapCreatedAt = now.epochSeconds, openedGeneration = 0, receivedAt = now + value.seconds,
                )
            )
        }
        assertTrue(dao.insertMessage(message(10), limits) > 0)
        assertEquals(unit, dao.roomMessageBytes(room))
        assertTrue(dao.insertMessage(message(11), limits) > 0)
        assertTrue(dao.insertMessage(message(12), limits) > 0)
        assertTrue(dao.insertMessage(message(13, otherRoom), limits) > 0)
        assertTrue(dao.insertMessage(message(14, otherRoom), limits) > 0)

        assertEquals(setOf(id(112)), dao.getMessages(room).map { it.rumorId }.toSet())
        assertEquals(setOf(id(113), id(114)), dao.getMessages(otherRoom).map { it.rumorId }.toSet())
        assertEquals(unit, dao.roomMessageBytes(room))
        assertEquals(unit * 2, dao.roomMessageBytes(otherRoom))
        assertEquals(unit * 3, dao.globalMessageBytes())
        assertEquals("", dao.getWrap(id(10))?.wrapJson, "an evicted message leaves no readable wrap")
        assertEquals("", dao.getWrap(id(11))?.wrapJson, "an evicted message leaves no readable wrap")
        assertEquals("ciphertext-12", dao.getWrap(id(12))?.wrapJson, "the live message's wrap remains")
    }

    @Test
    fun `a wipe loses the secret and keeps the key's name`() = runBlocking {
        completedCeremonyAndKey()
        db.inboxKeyDao().wipeKeys(room, admin, Clock.System.now())

        val key = assertNotNull(db.inboxKeyDao().getKey(room, admin, 0))
        assertNull(key.secretKey)
        assertNull(key.recoveryData)
        assertEquals(InboxKeyState.WIPED, key.state)
        assertEquals("e".repeat(64), key.publicKey)
        assertEquals(emptyList(), db.inboxKeyDao().getHeldKeys(admin))
    }

    @Test
    fun `no signing path can find an inbox key`() = runBlocking {
        // D3: a threshold-1 key any one admin holds, found by the signing path, would let one
        // admin sign as the group. It lives where nothing that signs looks.
        completedCeremonyAndKey()
        assertEquals(emptyList(), db.dkgSessionDao().getKeyHoldingSessions(admin))
        assertNull(FrostSigningManager.completedKey(db, room, admin))
        assertEquals(false, FrostSigningManager.canSign(db, room, admin))
    }
}
