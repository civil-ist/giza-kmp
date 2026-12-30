package mobi.giza.compose.calls

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.CallPreferences
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.nostr.call.CallSignal

/**
 * docs/p2p-group-calls.md, Phase 3: which conversations take a call and who it reaches, and which
 * conversation an arriving offer rings in (G3-G6) -- every room type in the plan's table.
 */
class CallTargetsJvmTest {

    private val me: HexKey = "5".repeat(64)
    private val alice: HexKey = "a".repeat(64)
    private val bob: HexKey = "b".repeat(64)
    private val carol: HexKey = "c".repeat(64)
    private val stranger: HexKey = "e".repeat(64)

    private fun room(
        id: String,
        members: List<HexKey>,
        mls: Boolean = false,
        subject: String? = null,
        owner: HexKey = me,
        left: Boolean = false,
        muted: Boolean = false,
        removed: Set<HexKey> = emptySet(),
    ) = LocalChatRoom(
        chatRoom = ChatRoom(
            id = id,
            userPublicKey = owner,
            subject = subject,
            description = null,
            mlsGroupState = if (mls) ChatRoom.MLS_STATE_ELIDED else null,
            leftGroupAt = if (left) Instant.fromEpochSeconds(1) else null,
            notifications = if (muted) ChatRoom.NOTIFICATIONS_MUTED else ChatRoom.NOTIFICATIONS_ALL,
        ),
        localParticipants = (members + owner).distinct().map { key ->
            LocalParticipant(
                Participant(participantPublicKey = key, chatRoomId = id, relayHint = null, deletedAt = if (key in removed) Instant.fromEpochSeconds(2) else null),
                profile = null,
            )
        },
    )

    private fun offer(from: HexKey, to: Set<HexKey>, hint: String? = null) =
        CallSignal("0".repeat(64), CallSignal.Type.OFFER, from, to, "550e8400-e29b-41d4-a716-446655440000", CallType.VOICE, "sdp", 0, hint)

    // ---- the call button --------------------------------------------------------------------

    @Test
    fun `each room type in the plan's table gets the button it should`() {
        assertEquals(CallOption.Direct(alice), CallTargets.optionFor(room("dm", listOf(alice))))
        assertEquals(CallOption.Group("named", setOf(alice)), CallTargets.optionFor(room("named", listOf(alice), subject = "Us")), "a named room of two rings as a group (open question 3)")
        assertEquals(CallOption.Group("three", setOf(alice, bob)), CallTargets.optionFor(room("three", listOf(alice, bob))))
        assertEquals(CallOption.Group("mls", setOf(alice, bob)), CallTargets.optionFor(room("mls", listOf(alice, bob), mls = true)))
        assertEquals(CallOption.Group("mls2", setOf(alice)), CallTargets.optionFor(room("mls2", listOf(alice), mls = true)), "a Marmot group of two is a group")
        assertEquals(CallOption.None, CallTargets.optionFor(room("self", emptyList())), "notes to self")
        assertEquals(CallOption.None, CallTargets.optionFor(room("left", listOf(alice, bob), mls = true, left = true)))
    }

    @Test
    fun `past the cap a Marmot group opens the picker, and a NIP-17 room has no call (G3)`() {
        val crowd = (1..CallRooms.MAX_MESH).map { "%064x".format(0x100 + it) }
        assertIs<CallOption.Picker>(CallTargets.optionFor(room("big", crowd, mls = true)))
        assertEquals(CallOption.None, CallTargets.optionFor(room("big17", crowd)))
        val atCap = crowd.take(CallRooms.MAX_MESH - 1)
        assertIs<CallOption.Group>(CallTargets.optionFor(room("full", atCap, mls = true)))
    }

    @Test
    fun `a removed member is not someone the call reaches`() {
        assertEquals(setOf(alice), CallTargets.membersOf(room("mls", listOf(alice, bob), mls = true, removed = setOf(bob))))
    }

    @Test
    fun `the button's target is everyone, and a picker asks first`() {
        assertEquals(CallTarget.Group("three", setOf(alice, bob), setOf(alice, bob)), CallTargets.targetOf(CallOption.Group("three", setOf(alice, bob))))
        assertNull(CallTargets.targetOf(CallOption.Picker("big", setOf(alice))))
    }

    // ---- which room an offer rings in (G4, G5) ----------------------------------------------

    private val rooms = listOf(
        room("dm-alice", listOf(alice)),
        room("three", listOf(alice, bob)),
        room("mls", listOf(alice, bob, carol), mls = true),
        room("mls-old", listOf(alice, bob, carol), mls = true),
        room("muted", listOf(bob, carol), mls = true, muted = true),
        room("theirs", listOf(alice, bob), owner = alice),
    )

    @Test
    fun `a call between two people rings in the one-to-one room with the caller`() {
        val found = assertNotNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me))))
        assertEquals("dm-alice", found.roomId)
        assertFalse(found.group)
        assertNull(CallTargets.roomFor(rooms, me, offer(stranger, setOf(me))))
    }

    @Test
    fun `a group offer rings in the room its hint names, if everyone named is of it (G4, G5)`() {
        val found = assertNotNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me, bob), CallRooms.hintOf("mls-old"))))
        assertEquals("mls-old", found.roomId)
        assertTrue(found.group)
        assertEquals(setOf(me, alice, bob, carol), found.members)
        assertNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me, stranger), CallRooms.hintOf("mls"))), "a stranger named")
        assertNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me, bob), CallRooms.hintOf("theirs"))), "another identity's room")
    }

    @Test
    fun `without a hint, the NIP-17 room of exactly those people, else the newest Marmot group holding them (G4)`() {
        assertEquals("three", CallTargets.roomFor(rooms, me, offer(alice, setOf(me, bob)))?.roomId)
        assertEquals("mls", CallTargets.roomFor(rooms, me, offer(alice, setOf(me, carol)))?.roomId, "newest activity first")
        assertNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me, stranger))))
    }

    @Test
    fun `a group call in a muted room is shown quietly, and the preference can make every group call quiet (G6)`() {
        val muted = assertNotNull(CallTargets.roomFor(rooms, me, offer(bob, setOf(me, carol), CallRooms.hintOf("muted"))))
        assertTrue(muted.quiet)
        val loud = assertNotNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me, bob))))
        assertFalse(loud.quiet)
        assertTrue(assertNotNull(CallSettings.ringing(CallPreferences(me, ringForGroupCalls = false), loud)).quiet)
        val direct = assertNotNull(CallTargets.roomFor(rooms, me, offer(alice, setOf(me))))
        assertFalse(assertNotNull(CallSettings.ringing(CallPreferences(me, ringForGroupCalls = false), direct)).quiet, "a one-to-one call always rings")
        assertNull(CallSettings.ringing(CallPreferences(me, whoCanCall = CallPreferences.WHO_NOBODY), loud))
    }

    // ---- from the database --------------------------------------------------------------------

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(NostrEvent(id = nostrEventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    @Test
    fun `a NIP-17 group room in the database is found for its people's call`() = runBlocking {
        val user = KeyPair().pubKey.toHexKey()
        val one = KeyPair().pubKey.toHexKey()
        val two = KeyPair().pubKey.toHexKey()
        listOf(user, one, two).forEach { seedProfile(it) }
        val created = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(one, two)))
        val found = assertNotNull(CallTargets.roomFor(db, user, offer(one, setOf(user, two))))
        assertEquals(created.chatRoom.id, found.roomId)
        assertTrue(found.group)
        assertEquals(CallOption.Group(created.chatRoom.id, setOf(one, two)), CallTargets.optionFor(assertNotNull(db.chatRoomDao().findChatRoomById(created.chatRoom.id))))
    }
}
