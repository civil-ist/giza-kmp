package mobi.giza.compose.calls

import androidx.room3.Room
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.CallPreferences

/** docs/p2p-voice-calls.md, D1 and D4: who can call, and which servers a call uses. */
class CallSettingsJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val user = "f".repeat(64)
    private val store = CallSettingsStore(db)

    private fun servers(stun: String? = null, turn: String? = null, user: String? = null, pass: String? = null) =
        CallSettings.Servers(stun, turn, user, pass)

    @Test
    fun `no row reads as every default - chats ring, the default STUN, no TURN`() = runBlocking {
        val defaults = store.observe(user).first()
        assertEquals(CallPreferences.WHO_CHATS, defaults.whoCanCall)
        assertTrue(CallSettings.ringsAtAll(defaults))
        assertEquals(IceServer.DEFAULT_STUN, CallSettings.iceServersOf(defaults))
    }

    @Test
    fun `nobody means no call rings`() = runBlocking {
        store.setWhoCanCall(user, CallPreferences.WHO_NOBODY)
        assertFalse(CallSettings.ringsAtAll(store.get(user)))
    }

    @Test
    fun `servers saved are the servers a call uses, and blank STUN is the default again`() = runBlocking {
        assertNull(store.setServers(user, "stun:stun.example.org:3478", "turns:turn.example.org:5349?transport=tcp", "alice", "s3cret"))
        assertEquals(
            listOf(
                IceServer("stun:stun.example.org:3478"),
                IceServer("turns:turn.example.org:5349?transport=tcp", "alice", "s3cret"),
            ),
            CallSettings.iceServersOf(store.get(user)),
        )

        assertNull(store.setServers(user, " ", "", "alice", "s3cret"))
        val cleared = store.get(user)
        assertEquals(IceServer.DEFAULT_STUN, CallSettings.iceServersOf(cleared))
        assertNull(cleared.turnUsername, "no TURN server, so no credentials kept for it")
    }

    @Test
    fun `saves in flight together keep each other's settings`() = runBlocking {
        // Review of #177: a whole-row read-copy-write let a slow server save put back the
        // "chats" it had read after the person chose nobody. Each setting now has its own column write.
        repeat(20) { round ->
            val who = if (round % 2 == 0) CallPreferences.WHO_NOBODY else CallPreferences.WHO_CHATS
            val stun = "stun:stun$round.example.org"
            listOf(
                async(Dispatchers.Default) { store.setServers(user, stun, "", "", "") },
                async(Dispatchers.Default) { store.setWhoCanCall(user, who) },
            ).awaitAll()
            val saved = store.get(user)
            assertEquals(who, saved.whoCanCall, "round $round")
            assertEquals(stun, saved.stunServer, "round $round")
        }
    }

    @Test
    fun `a malformed server is refused and nothing is saved`() = runBlocking {
        assertEquals(CallSettings.Problem.STUN_URL, store.setServers(user, "https://stun.example.org", "", "", ""))
        assertEquals(CallSettings.Problem.TURN_CREDENTIALS, store.setServers(user, "", "turn:turn.example.org", "", ""))
        assertNull(db.callPreferencesDao().get(user))
    }

    @Test
    fun `ICE server URLs are checked as WebRTC reads them`() {
        listOf(
            "stun:stun.l.google.com:19302",
            "stun:192.0.2.1",
            "stun:[2001:db8::1]:3478",
        ).forEach { assertNull(CallSettings.check(servers(stun = it)), it) }
        listOf(
            "stun:",
            "stun://host",
            "stun:host:0",
            "stun:host:99999",
            "stun:2001:db8::1",
            "stun:host name",
            "turn:host",
            "stun:host?transport=quic",
        ).forEach { assertEquals(CallSettings.Problem.STUN_URL, CallSettings.check(servers(stun = it)), it) }
        assertNull(CallSettings.check(servers(turn = "turn:turn.example.org:3478?transport=udp", user = "u", pass = "p")))
        assertEquals(CallSettings.Problem.TURN_URL, CallSettings.check(servers(turn = "stun:turn.example.org", user = "u", pass = "p")))
    }
}
