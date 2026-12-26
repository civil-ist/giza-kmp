package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The relay lists a NIP-17 room is waiting on, as they arrive.
 *
 * The room's "no chat message relays were found" notice used to be set once, on
 * opening, and never cleared; it now waits on this and comes down when the lists it
 * asked for land (docs/frost-round-robin-fixes.md).
 */
class ChatMessageRelayListObserveJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Default))

    @AfterTest
    fun closeDb() = db.close()

    private val bob = "b".repeat(64)
    private val carol = "c".repeat(64)

    private suspend fun publishRelayList(author: String) = db.nostrEventDao().upsert(
        NostrEvent(
            id = author.reversed().take(63) + "1",
            pubKey = author,
            kind = DmRelayListEvent.KIND,
            tags = arrayOf(arrayOf("relay", "wss://relay.example")),
            content = "",
            sig = "0".repeat(128),
        )
    )

    @Test
    fun `a member's relay list is seen once it lands, and only theirs`() = runBlocking {
        val waitingOn = listOf(bob, carol)
        val lists = repository.observeChatMessageRelayListAuthors(waitingOn)

        assertEquals(emptySet(), lists.first())

        publishRelayList(bob)
        assertEquals(setOf(bob), withTimeout(5_000) { lists.first { it.isNotEmpty() } })

        publishRelayList("d".repeat(64))
        publishRelayList(carol)
        assertEquals(setOf(bob, carol), withTimeout(5_000) { lists.first { it.containsAll(waitingOn) } })
    }

    /**
     * A key spelled in capitals, as some come in, is the same member's: the store keeps keys in lower
     * case, and the answer comes back in the caller's spelling, which is what the room checks it by.
     */
    @Test
    fun `a member asked about in capitals is seen, in the spelling asked`() = runBlocking {
        val shouting = "ab".repeat(32).uppercase()
        publishRelayList(shouting.lowercase())

        assertEquals(setOf(shouting), withTimeout(5_000) { repository.observeChatMessageRelayListAuthors(listOf(shouting)).first() })
    }

    @Test
    fun `waiting on nobody is an empty set at once`() = runBlocking {
        assertEquals(emptySet(), withTimeout(5_000) { repository.observeChatMessageRelayListAuthors(emptyList()).first() })
    }
}
