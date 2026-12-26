package mobi.giza.compose.nostr.media

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseChatRepository

/** The picker's suggestions: asked for from the relays, and shown as the list arrives. docs/p2p-media-webtorrent.md, D8. */
class BlossomServerListJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined))

    @AfterTest
    fun closeDb() = db.close()

    private val keyPair = KeyPair()
    private val me = keyPair.pubKey.toHexKey()

    @Test
    fun `asking queues one request per relay for the list`() = runBlocking {
        repository.requestBlossomServerList(me)

        val queued = db.synchronizeNostrEventRequestDao().getAll().filter { it.purpose == BlossomServerListSync.PURPOSE }
        assertTrue(queued.isNotEmpty())
        assertTrue(queued.all { it.synchronizationFilters.single().kinds?.toList() == listOf(BlossomServerListSync.KIND) })
    }

    @Test
    fun `the suggestions follow the list as a relay hands it over`() = runBlocking {
        val suggestions = repository.observeBlossomServersOf(me)
        assertEquals(emptyList(), suggestions.first())

        val event = NostrSignerSync(keyPair).signNormal<Event>(
            createdAt = 1_800_000_000, kind = BlossomServerListSync.KIND,
            tags = arrayOf(arrayOf("server", "https://blossom.example")), content = "",
        )
        db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id, pubKey = event.pubKey, kind = event.kind, tags = event.tags,
                content = event.content, sig = event.sig, createdAt = Instant.fromEpochSeconds(event.createdAt),
            )
        )

        assertEquals(listOf("https://blossom.example"), withTimeout(5_000) { suggestions.first { it.isNotEmpty() } })
    }
}
