package mobi.giza.compose.mesh

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MeshPreferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The nearby settings: each change writes its own column, so none undoes another (review of #223). */
class MeshSettingsStoreJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val store = MeshSettingsStore(db)
    private val me = KeyPair().pubKey.toHexKey()

    @AfterTest
    fun close() = db.close()

    @Test
    fun `no row reads as off, and the first change makes one with the other defaults`() = runBlocking<Unit> {
        assertEquals(MeshPreferences(me), store.get(me))
        store.setGateway(me, true)
        assertEquals(MeshPreferences(me, gateway = true), store.get(me))
    }

    @Test
    fun `a change leaves a column another writer committed alone`() = runBlocking<Unit> {
        store.setEnabled(me, true)
        // Something else turns the mesh off: a second screen, or the teardown.
        db.meshPreferencesDao().setEnabled(me, false)
        // A setting saved from a row read before that must not bring the mesh back.
        store.setVisibility(me, MeshPreferences.VISIBLE_TO_ANYONE)
        store.setBitchatChat(me, true)
        store.setNearbyName(me, "  river  ")
        val prefs = store.get(me)
        assertFalse(prefs.enabled)
        assertEquals(MeshPreferences.VISIBLE_TO_ANYONE, prefs.visibility)
        assertTrue(prefs.bitchatChat)
        assertEquals("river", prefs.nearbyName)
    }

    @Test
    fun `turning the mesh off while other settings save keeps it off`() = runBlocking<Unit> {
        store.setEnabled(me, true)
        val writes = (1..50).map { i ->
            async(Dispatchers.IO) {
                when (i % 4) {
                    0 -> store.setGateway(me, i % 8 == 0)
                    1 -> store.setVisibility(me, MeshPreferences.VISIBLE_TO_CONTACTS)
                    2 -> store.setBitchatChat(me, i % 3 == 0)
                    else -> store.setNearbyName(me, "n$i")
                }
            }
        }
        store.setEnabled(me, false)
        writes.awaitAll()
        assertFalse(store.get(me).enabled, "a setting written back a stale row and turned the mesh on again")
    }
}
