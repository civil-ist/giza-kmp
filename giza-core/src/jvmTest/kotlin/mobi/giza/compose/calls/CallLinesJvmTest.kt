package mobi.giza.compose.calls

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.DisappearingMessageSweeper
import mobi.giza.compose.nostr.DisappearingMessages.DAY
import mobi.giza.compose.notifications.NotificationClassifier

/** docs/p2p-voice-calls.md, D7: a finished call's line in its conversation, on this device only. */
class CallLinesJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair().pubKey.toHexKey()
    private val alice = KeyPair().pubKey.toHexKey()
    private val startedAt = 1_800_000_000L

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    private suspend fun room(): LocalChatRoom {
        seedProfile(user)
        seedProfile(alice)
        return assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice)))
    }

    private fun record(outgoing: Boolean, reason: EndReason, duration: Long? = null) = CallRecord(
        callId = "550e8400-e29b-41d4-a716-446655440000",
        peer = alice,
        callType = CallType.VOICE,
        outgoing = outgoing,
        startedAt = startedAt,
        durationSeconds = duration,
        reason = reason,
    )

    private suspend fun lineIn(room: LocalChatRoom): ChatMessage =
        db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).map { it.chatMessage }.single { it.messageType == ChatMessage.TYPE_VOICE_CALL }

    @Test
    fun `a call made from the room leaves the user's line there, expiring as a message would`() = runBlocking {
        val room = room()
        assertFalse(db.chatMessageDao().hasAnyOfType(ChatMessage.TYPE_VOICE_CALL))

        // The room the runtime finds for the call's peer is the conversation it was made from.
        val found = CallLines.roomOf(db, user, alice)
        assertEquals(room.chatRoom.id, found)
        assertNull(CallLines.roomOf(db, alice, user), "another identity's view of the same pair is not this one's room")
        assertNotNull(CallLines.write(db, user, found, record(outgoing = true, reason = EndReason.HANGUP, duration = 125)))

        val line = lineIn(room)
        assertTrue(line.isUserMessage)
        assertEquals(user, line.senderPublicKey)
        assertNull(line.giftWrapPayloadId, "never sent")
        assertEquals(Instant.fromEpochSeconds(startedAt), line.createdAt)
        assertEquals(Instant.fromEpochSeconds(startedAt + DAY), line.expiresAt, "the room's default policy, a day")
        assertEquals(CallLines.Line("550e8400-e29b-41d4-a716-446655440000", true, EndReason.HANGUP, 125), CallLines.decode(line.content))
        assertEquals("Voice call, 2:05", CallLines.previewText(line.content))
        assertTrue(db.chatMessageDao().hasAnyOfType(ChatMessage.TYPE_VOICE_CALL), "the first-call notice is done")
    }

    @Test
    fun `a missed call is the other person's line, and notifies nothing`() = runBlocking {
        val room = room()
        CallLines.write(db, user, room.chatRoom.id, record(outgoing = false, reason = EndReason.TIMEOUT))
        val line = lineIn(room)
        assertFalse(line.isUserMessage)
        assertEquals(alice, line.senderPublicKey)
        assertTrue(assertNotNull(CallLines.decode(line.content)).missed)
        assertEquals("Missed voice call", CallLines.previewText(line.content))
        assertNull(NotificationClassifier.categoryOf(line), "the ringing was the notification")
    }

    @Test
    fun `a caller giving up while it rang is a missed call too, a declined one is not`() {
        assertTrue(CallLines.lineOf(record(outgoing = false, reason = EndReason.PEER_HANGUP)).missed)
        assertFalse(CallLines.lineOf(record(outgoing = false, reason = EndReason.REJECTED)).missed)
        assertFalse(CallLines.lineOf(record(outgoing = true, reason = EndReason.TIMEOUT)).missed)
    }

    @Test
    fun `a call's line disappears at its expiry, though no wrap carried it`() = runBlocking {
        val room = room()
        CallLines.write(db, user, room.chatRoom.id, record(outgoing = true, reason = EndReason.HANGUP, duration = 60))
        val line = lineIn(room)
        val expiry = assertNotNull(line.expiresAt)
        assertEquals(expiry, db.disappearingDao().observeNextPayloadExpiry().first(), "the sweeper wakes for it")

        val early = DisappearingMessageSweeper.sweep(db, { _, _ -> true }, now = Instant.fromEpochSeconds(expiry.epochSeconds - 1))
        assertFalse(line.id in early.messageIds)
        assertTrue(db.chatMessageDao().hasAnyOfType(ChatMessage.TYPE_VOICE_CALL))

        val swept = DisappearingMessageSweeper.sweep(db, { _, _ -> true }, now = expiry)
        assertTrue(line.id in swept.messageIds)
        assertFalse(db.chatMessageDao().hasAnyOfType(ChatMessage.TYPE_VOICE_CALL))
        assertNull(db.disappearingDao().observeNextPayloadExpiry().first())
    }

    @Test
    fun `the call button shows exactly where an offer may ring`() = runBlocking {
        val plain = room()
        assertEquals(alice.lowercase(), CallLines.peerOf(plain))
        assertEquals(plain.chatRoom.id, CallLines.roomOf(db, user, alice))
        // A named room of two is a group to its members: neither the button nor the ring.
        assertNull(CallLines.peerOf(plain.copy(chatRoom = plain.chatRoom.copy(subject = "Plans"))))
        assertNull(CallLines.peerOf(plain.copy(chatRoom = plain.chatRoom.copy(leftGroupAt = Instant.fromEpochSeconds(startedAt)))))
        assertNull(CallLines.peerOf(plain.copy(localParticipants = plain.localParticipants.filter { it.participant.participantPublicKey == user })))
    }

    @Test
    fun `no room, no line`() = runBlocking {
        assertNull(CallLines.write(db, user, null, record(outgoing = true, reason = EndReason.HANGUP)))
        assertFalse(db.chatMessageDao().hasAnyOfType(ChatMessage.TYPE_VOICE_CALL))
    }

    @Test
    fun `durations read as minutes and seconds, and hours past an hour`() {
        assertEquals("0:07", CallLines.formatDuration(7))
        assertEquals("12:00", CallLines.formatDuration(720))
        assertEquals("1:02:03", CallLines.formatDuration(3723))
    }

    // ---- docs/p2p-group-calls.md, G8: a group call's line ------------------------------------

    private val bob = KeyPair().pubKey.toHexKey()

    private fun groupRecord(outgoing: Boolean, reason: EndReason, duration: Long? = null, room: String) = CallRecord(
        callId = "660e8400-e29b-41d4-a716-446655440000",
        peer = alice,
        callType = CallType.VOICE,
        outgoing = outgoing,
        startedAt = startedAt,
        durationSeconds = duration,
        reason = reason,
        roomId = room,
        group = true,
        caller = if (outgoing) user else alice,
        joined = if (duration != null) setOf(bob, alice) else emptySet(),
    )

    @Test
    fun `a group call's line names its caller and who joined, and a line from before still reads`() {
        val line = CallLines.lineOf(groupRecord(outgoing = false, reason = EndReason.PEER_HANGUP, duration = 600, room = "r"))
        assertTrue(line.group)
        assertEquals(alice, line.caller)
        assertEquals(listOf(alice, bob).sorted(), line.joined)
        assertEquals("Group call, 10:00", CallLines.previewText(CallLines.encode(line)))
        assertEquals(
            CallLines.Line("550e8400-e29b-41d4-a716-446655440000", true, EndReason.HANGUP, 5),
            CallLines.decode("""{"callId":"550e8400-e29b-41d4-a716-446655440000","outgoing":true,"reason":"HANGUP","durationSeconds":5}"""),
        )
        val missed = CallLines.lineOf(groupRecord(outgoing = false, reason = EndReason.TIMEOUT, room = "r"))
        assertEquals("Missed group call", CallLines.previewText(CallLines.encode(missed)))
        assertEquals("Group call, not answered", CallLines.previewText(CallLines.encode(CallLines.lineOf(groupRecord(outgoing = true, reason = EndReason.TIMEOUT, room = "r")))))
    }

    @Test
    fun `a group call rung in a NIP-17 group is the caller's line there, expiring under the room's policy`() = runBlocking {
        seedProfile(user)
        seedProfile(alice)
        seedProfile(bob)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(alice, bob)))
        CallLines.write(db, user, room.chatRoom.id, groupRecord(outgoing = false, reason = EndReason.PEER_HANGUP, duration = 30, room = room.chatRoom.id))
        val line = lineIn(room)
        assertEquals(alice, line.senderPublicKey)
        assertFalse(line.isUserMessage)
        assertEquals(Instant.fromEpochSeconds(startedAt + DAY), line.expiresAt)
        assertNull(line.giftWrapPayloadId, "never sent")
    }

    @Test
    fun `in a Marmot group a call's line follows the group's retention, not the NIP-17 day (G8)`() = runBlocking {
        seedProfile(user)
        seedProfile(alice)
        suspend fun group(id: String): String {
            db.chatRoomDao().upsert(ChatRoom(id = id, userPublicKey = user, subject = "Team", description = null, mlsGroupState = "00"))
            db.participantDao().upsert(listOf(user, alice).map { Participant(participantPublicKey = it, chatRoomId = id, relayHint = null) })
            return id
        }
        suspend fun lineOf(id: String) = db.chatMessageDao().getChatMessagesByChatRoomId(id).map { it.chatMessage }.single { it.messageType == ChatMessage.TYPE_VOICE_CALL }

        val fiveMinutes = group("d".repeat(64))
        CallLines.write(db, user, fiveMinutes, groupRecord(outgoing = true, reason = EndReason.HANGUP, duration = 30, room = fiveMinutes)) { Result.success(300L) }
        val line = lineOf(fiveMinutes)
        assertEquals(Instant.fromEpochSeconds(startedAt + 300), line.expiresAt, "the group's five minutes")
        assertNull(line.marmotGroupEventId, "never sent to the group")
        assertNull(line.marmotInnerEventId, "so never a message anyone is asked to receipt")

        val keeps = group("e".repeat(64))
        CallLines.write(db, user, keeps, groupRecord(outgoing = true, reason = EndReason.HANGUP, duration = 30, room = keeps)) { Result.success(null) }
        assertNull(lineOf(keeps).expiresAt, "a group that sets no retention keeps its lines, as it keeps its messages")

        val unreadable = group("f".repeat(64))
        CallLines.write(db, user, unreadable, groupRecord(outgoing = true, reason = EndReason.HANGUP, duration = 30, room = unreadable))
        assertEquals(Instant.fromEpochSeconds(startedAt + DAY), lineOf(unreadable).expiresAt, "state that cannot be read: the NIP-17 day, the side that forgets")
    }
}
