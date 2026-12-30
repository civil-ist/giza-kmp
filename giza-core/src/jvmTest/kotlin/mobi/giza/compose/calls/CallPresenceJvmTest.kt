package mobi.giza.compose.calls

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KindRegistry
import mobi.giza.compose.nostr.call.CallPresence

/** docs/p2p-group-calls.md, Phase 7: who is in a Marmot group's call, said to the group. */
class CallPresenceJvmTest {

    private val me: HexKey = "5".repeat(64)
    private val alice: HexKey = "a".repeat(64)
    private val bob: HexKey = "b".repeat(64)
    private val callId = "550e8400-e29b-41d4-a716-446655440000"

    // ---- the notice ---------------------------------------------------------------------------

    @Test
    fun `a notice round-trips, and one without a single call id and status is none`() {
        val joined = CallPresence.Notice(callId, joined = true)
        assertEquals(joined, CallPresence.parse(CallPresence.tagsFor(joined)))
        assertEquals(CallPresence.Notice(callId, joined = false), CallPresence.parse(CallPresence.tagsFor(CallPresence.Notice(callId, false))))
        assertNull(CallPresence.parse(arrayOf(arrayOf("call-id", callId))))
        assertNull(CallPresence.parse(arrayOf(arrayOf("call-id", callId), arrayOf("status", "maybe"))))
        assertNull(CallPresence.parse(arrayOf(arrayOf("call-id", "not a call id!"), arrayOf("status", "joined"))))
        assertNull(CallPresence.parse(CallPresence.tagsFor(joined) + arrayOf(arrayOf("call-id", "other"))))
    }

    @Test
    fun `the kind is the library's, and classified to expire`() {
        assertEquals(true, KindRegistry.isLibraryKind(CallPresence.KIND))
        assertEquals(
            DisappearingMessages.ExpiryClass.Protocol(CallPresence.MAX_AGE_SECONDS),
            DisappearingMessages.classOf(CallPresence.KIND),
        )
    }

    // ---- the store ----------------------------------------------------------------------------

    @Test
    fun `each member's latest word stands, and the call shown has the most people in it`() = runTest {
        var clock = 1_800_000_000L
        val store = CallPresenceStore(now = { clock })
        store.record("room", alice, CallPresence.Notice(callId, true), clock)
        store.record("room", bob, CallPresence.Notice(callId, true), clock + 1)
        store.record("room", alice, CallPresence.Notice("99999999-0000-0000-0000-000000000000", true), clock - 10)
        assertEquals(CallPresenceStore.Ongoing("room", callId, listOf(bob, alice)), store.ongoingNow("room", me))

        store.record("room", bob, CallPresence.Notice(callId, false), clock + 2)
        store.record("room", bob, CallPresence.Notice(callId, true), clock, )
        assertEquals(listOf(alice), store.ongoingNow("room", me)?.present, "a late copy of an older word changes nothing")

        clock += CallPresence.MAX_AGE_SECONDS + 1
        assertNull(store.ongoingNow("room", me), "a word hours old says nothing")
    }

    @Test
    fun `this person's own word is left out, so a call their other device is in still shows`() {
        val store = CallPresenceStore(now = { 1_800_000_000L })
        store.record("room", me, CallPresence.Notice(callId, true), 1_800_000_000L)
        assertNull(store.ongoingNow("room", me))
        store.record("room", alice, CallPresence.Notice(callId, true), 1_800_000_000L)
        assertEquals(listOf(alice), store.ongoingNow("room", me)?.present)
    }

    @Test
    fun `a word dated ahead of the clock is no word, so it cannot outrank a later left`() {
        val clock = 1_800_000_000L
        val store = CallPresenceStore(now = { clock })
        store.record("room", alice, CallPresence.Notice(callId, true), clock + CallPresence.MAX_AGE_SECONDS)
        assertNull(store.ongoingNow("room", me))
        store.record("room", alice, CallPresence.Notice(callId, true), clock)
        store.record("room", alice, CallPresence.Notice(callId, false), clock + 1)
        assertNull(store.ongoingNow("room", me))
    }

    @Test
    fun `what a room's members say is bounded -- old words go, and a room keeps a few calls`() {
        var clock = 1_800_000_000L
        val store = CallPresenceStore(now = { clock })
        store.record("room", alice, CallPresence.Notice(callId, true), clock)
        clock += CallPresence.MAX_AGE_SECONDS + 1
        // A flood of call ids from one member: only the newest few are kept, the expired one is gone.
        (0 until 100).forEach { i ->
            clock += 1
            store.record("room", bob, CallPresence.Notice("%08d-0000-0000-0000-000000000000".format(i), true), clock)
        }
        assertEquals(listOf(bob), store.ongoingNow("room", me)?.present)
        // Bob leaves the eight calls kept: had the 92 older ones or alice's been kept, one would show.
        (92..99).forEach { i -> store.record("room", bob, CallPresence.Notice("%08d-0000-0000-0000-000000000000".format(i), false), clock) }
        assertNull(store.ongoingNow("room", me), "nothing older than the kept calls came back")
    }

    // ---- the announcer ------------------------------------------------------------------------

    @Test
    fun `a device says it joined once it is in a group call, and left when it ends, and nothing for a call it only rang for`() = runTest {
        val said = mutableListOf<Pair<String, CallPresence.Notice>>()
        val announcer = CallPresenceAnnouncer { room, notice -> said += room to notice }
        announcer.onState(CallState.Incoming(callId, alice, CallType.VOICE, roomId = "room", group = true))
        announcer.onState(CallState.Connecting(callId, alice, CallType.VOICE, outgoing = false, roomId = "room", group = true))
        announcer.onState(CallState.Connected(callId, alice, CallType.VOICE, outgoing = false, connectedAt = 1, roomId = "room", group = true))
        announcer.onState(CallState.Ended(callId, alice, EndReason.HANGUP, roomId = "room", group = true))
        assertEquals(listOf("room" to CallPresence.Notice(callId, true), "room" to CallPresence.Notice(callId, false)), said)

        said.clear()
        announcer.onState(CallState.Incoming("11111111-0000-0000-0000-000000000000", alice, CallType.VOICE, roomId = "room", group = true))
        announcer.onState(CallState.Ended("11111111-0000-0000-0000-000000000000", alice, EndReason.REJECTED, roomId = "room", group = true))
        announcer.onState(CallState.Connected("22222222-0000-0000-0000-000000000000", alice, CallType.VOICE, outgoing = true, connectedAt = 1, roomId = "dm"))
        assertEquals(emptyList(), said, "a call that only rang, and a one-to-one call, say nothing")
    }

    @Test
    fun `a call whose end was overtaken by the next call, or by idle, is still said left`() = runTest {
        val said = mutableListOf<Pair<String, CallPresence.Notice>>()
        val announcer = CallPresenceAnnouncer { room, notice -> said += room to notice }
        val next = "33333333-0000-0000-0000-000000000000"
        announcer.onState(CallState.Connected(callId, alice, CallType.VOICE, outgoing = false, connectedAt = 1, roomId = "room", group = true))
        announcer.onState(CallState.Offering(next, bob, CallType.VOICE, roomId = "other", group = true))
        announcer.onState(CallState.Idle)
        assertEquals(
            listOf(
                "room" to CallPresence.Notice(callId, true),
                "room" to CallPresence.Notice(callId, false),
                "other" to CallPresence.Notice(next, true),
                "other" to CallPresence.Notice(next, false),
            ),
            said,
        )
    }

    @Test
    fun `a notice that cannot be sent is logged, and the announcer goes on`() = runTest {
        val said = mutableListOf<CallPresence.Notice>()
        var failing = true
        val announcer = CallPresenceAnnouncer { _, notice -> if (failing) error("database closed") else said += notice }
        announcer.onState(CallState.Connected(callId, alice, CallType.VOICE, outgoing = false, connectedAt = 1, roomId = "room", group = true))
        failing = false
        announcer.onState(CallState.Idle)
        assertEquals(listOf(CallPresence.Notice(callId, false)), said, "the left is still said after the joined failed")
    }

    // ---- from the group -----------------------------------------------------------------------

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `a presence the group delivers is recorded and never a line, and one in someone else's name is dropped`() = runBlocking {
        val roomId = "presence-" + "c".repeat(55)
        val tags = CallPresence.tagsFor(CallPresence.Notice(callId, true))
        // The process's store reads the wall clock, and keeps no word dated ahead of it or hours old.
        val sent = Clock.System.now().epochSeconds
        fun event(from: HexKey) = Event("0".repeat(64), from, sent, CallPresence.KIND, tags, "", "")
        val line = ChatMessage.applyInnerEvent(
            database = db,
            groupId = roomId,
            event = event(alice),
            marmotGroupEventId = "1".repeat(64),
            marmotInnerEventId = "2".repeat(64),
            senderPublicKey = alice,
            isUserMessage = false,
            createdAt = Instant.fromEpochSeconds(sent),
        )
        assertNull(line)
        val ongoing = CallPresenceStore.shared.ongoingNow(roomId, me)
        assertEquals(listOf(alice), ongoing?.present)

        val forged = "forged-" + "d".repeat(57)
        ChatMessage.applyInnerEvent(
            database = db,
            groupId = forged,
            event = event(bob),
            marmotGroupEventId = "1".repeat(64),
            marmotInnerEventId = "3".repeat(64),
            senderPublicKey = bob,
            isUserMessage = false,
            createdAt = Instant.fromEpochSeconds(sent),
            authenticatedSender = alice,
        )
        assertNull(CallPresenceStore.shared.ongoingNow(forged, me), "the MLS sender must be the one it names")
    }
}
