package mobi.giza.compose.mesh

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.SecureDeleteDriver
import mobi.giza.compose.database.crypto.DatabaseSecretCipherHolder
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.database.model.MeshPreferences
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.mesh.engine.MeshConfig
import mobi.giza.compose.mesh.engine.MeshRadio
import mobi.giza.compose.mesh.engine.RadioCommand
import mobi.giza.compose.mesh.engine.RadioEvent
import mobi.giza.compose.mesh.identity.MeshKeyState
import mobi.giza.compose.mesh.identity.PresenceTags
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The runtime on virtual time, database included, with a radio that only counts: what the review of
 * #223 found it got wrong across a day, across profiles, and when one event throws.
 */
class MeshRuntimeJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val config = MeshConfig(tickMs = 10_000)

    /** Twenty seconds before a UTC midnight. */
    private val startSeconds = 20_000L * 86_400 - 20

    private class CountingRadio : MeshRadio {
        override val events = MutableSharedFlow<RadioEvent>(extraBufferCapacity = 64)
        var starts = 0
        var stops = 0
        val executed = ArrayList<RadioCommand>()
        var failNext = false
        var failStarts = 0

        override fun start() {
            starts++
            if (failStarts > 0) {
                failStarts--
                error("the radio would not start")
            }
        }

        override fun stop() {
            stops++
        }

        override fun execute(command: RadioCommand) {
            if (failNext) {
                failNext = false
                error("the radio broke on this one")
            }
            executed += command
        }
    }

    private class MemoryKeys : MeshKeyStateStore {
        val states = HashMap<String, MeshKeyState>()
        var unreadable = false
        var saves = 0

        override fun load(profile: String) = if (unreadable) error("locked") else states[profile]

        override fun save(profile: String, state: MeshKeyState) {
            saves++
            states[profile] = state
        }
    }

    private fun identity(keys: KeyPair): Identity {
        val priv = PrivateKey(ByteVector32(checkNotNull(keys.privKey)))
        fun store(name: String) = PreferenceDataStoreFactory.createWithPath {
            temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
        }
        return Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(store("user")),
            internalPrefs = InternalPrefs(store("internal")),
        )
    }

    /** The database on the test's own scheduler, so Room's queries keep virtual time too. */
    private fun TestScope.database(): GizaDatabase {
        val holder = DatabaseSecretCipherHolder(DatabaseSecretKeySource.EphemeralForTest)
        return Room.inMemoryDatabaseBuilder<GizaDatabase>()
            .setDriver(SecureDeleteDriver(BundledSQLiteDriver()))
            .addCallback(
                object : RoomDatabase.Callback() {
                    override suspend fun onOpen(connection: SQLiteConnection) = holder.onDatabaseOpen(connection)
                },
            )
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler))
            .build()
            .also { it.attachSecretCipherHolder(holder) }
    }

    private class Harness(
        val db: GizaDatabase,
        val runtime: MeshRuntime,
        val radio: CountingRadio,
        val keys: MemoryKeys,
        val active: MutableStateFlow<Identity?>,
    )

    private fun TestScope.harness(first: Identity): Harness {
        val db = database()
        val radio = CountingRadio()
        val keys = MemoryKeys()
        val active = MutableStateFlow<Identity?>(first)
        val runtime = MeshRuntime(
            database = db,
            repository = DatabaseNostrRepository(db, backgroundScope),
            activeIdentity = active,
            radioFactory = { radio },
            keyStore = keys,
            scope = backgroundScope,
            config = config,
            clock = { Instant.fromEpochMilliseconds(startSeconds * 1_000 + testScheduler.currentTime) },
            monotonicMs = { testScheduler.currentTime },
        )
        return Harness(db, runtime, radio, keys, active)
    }

    private fun running(h: Harness) = assertIs<MeshStatus.Running>(h.runtime.status.value, "the mesh is not running")

    private fun bindingDays(h: Harness, profile: String) = h.keys.states.getValue(profile.lowercase()).bindings.keys

    @Test
    fun `talking with bitchat users on, the mesh carries on past midnight with the same key and a new binding`() = runTest {
        val alice = KeyPair()
        val me = alice.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.db.meshPreferencesDao().upsert(MeshPreferences(me, enabled = true, bitchatChat = true))
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        val before = running(h).peerId
        val today = PresenceTags.utcDay(startSeconds)
        assertEquals(setOf(today), bindingDays(h, me))
        assertEquals(1, h.radio.starts)

        advanceTimeBy(3 * config.tickMs) // across midnight, and a tick into the new day
        runCurrent()
        assertEquals(before, running(h).peerId, "a stable identity keeps its key")
        assertEquals(2, h.radio.starts, "the next day's session started")
        assertEquals(setOf(today + 1), bindingDays(h, me), "the new day has its own binding, and the old one went")
        val binding = Event.fromJson(h.keys.states.getValue(me).bindings.getValue(today + 1))
        assertEquals(me, binding.pubKey)
    }

    @Test
    fun `with a rotating identity the next day brings a new key`() = runTest {
        val alice = KeyPair()
        val me = alice.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.db.meshPreferencesDao().upsert(MeshPreferences(me, enabled = true))
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        val before = running(h).peerId
        advanceTimeBy(3 * config.tickMs)
        runCurrent()
        assertNotEquals(before, running(h).peerId)
    }

    @Test
    fun `switching profiles switches mesh keys, and never carries the first profile's binding`() = runTest {
        val alice = KeyPair()
        val bob = KeyPair()
        val a = alice.pubKey.toHexKey()
        val b = bob.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.db.meshPreferencesDao().upsert(MeshPreferences(a, enabled = true, bitchatChat = true))
        h.db.meshPreferencesDao().upsert(MeshPreferences(b, enabled = true, bitchatChat = true))
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        val alicePeer = running(h).peerId

        h.active.value = identity(bob)
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        val bobPeer = running(h).peerId
        assertNotEquals(alicePeer, bobPeer, "two profiles on one radio with one key would be linked")
        val aliceState = h.keys.states.getValue(a)
        val bobState = h.keys.states.getValue(b)
        assertNotEquals(aliceState.keys.single().noisePrivate, bobState.keys.single().noisePrivate)
        assertNotEquals(aliceState.nearbySecret, bobState.nearbySecret)
        // Two ticks in, this side of midnight or the other: whichever day it is now.
        val today = PresenceTags.utcDay(startSeconds + testScheduler.currentTime / 1_000)
        assertEquals(b, Event.fromJson(bobState.bindings.getValue(today)).pubKey)
    }

    @Test
    fun `a binding filed for today is used only when it binds this profile to this key`() = runTest {
        val alice = KeyPair()
        val bob = KeyPair()
        val h = harness(identity(alice))
        val now = startSeconds
        val today = PresenceTags.utcDay(now)
        val noise = ByteArray(32) { 7 }
        val (signed, aliceBinding) = h.runtime.ensureBinding(identity(alice), MeshKeyState(nickname = "n"), noise, now)
        assertNotNull(aliceBinding)
        // The same day, the same profile and key: reused.
        assertEquals(aliceBinding.id, h.runtime.ensureBinding(identity(alice), signed, noise, now).second?.id)
        // Another key: signed afresh.
        val other = h.runtime.ensureBinding(identity(alice), signed, ByteArray(32) { 9 }, now).second
        assertNotEquals(aliceBinding.id, other?.id)
        // Another profile handed alice's state: never alice's binding.
        val asBob = h.runtime.ensureBinding(identity(bob), signed, noise, now).second
        assertEquals(bob.pubKey.toHexKey(), asBob?.pubKey)
        // Yesterday's is dropped.
        val tomorrow = h.runtime.ensureBinding(identity(alice), signed, noise, now + 86_400).first
        assertEquals(setOf(today + 1), tomorrow.bindings.keys)
    }

    @Test
    fun `an event that throws is passed over, and the radio collector keeps going`() = runTest {
        val alice = KeyPair()
        val me = alice.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.db.meshPreferencesDao().upsert(MeshPreferences(me, enabled = true))
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        running(h)
        h.radio.failNext = true
        h.radio.events.emit(RadioEvent.LinkUp("first", device = "first"))
        runCurrent()
        val after = h.radio.executed.size
        h.radio.events.emit(RadioEvent.LinkUp("second", device = "second"))
        runCurrent()
        assertTrue(h.radio.executed.size > after, "the collector died with the first event")
        running(h)
    }

    @Test
    fun `with a store it cannot read, the mesh runs on keys in memory and writes nothing over it`() = runTest {
        val alice = KeyPair()
        val me = alice.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.keys.unreadable = true
        h.db.meshPreferencesDao().upsert(MeshPreferences(me, enabled = true, bitchatChat = true))
        runCurrent()
        advanceTimeBy(config.tickMs + 1)
        val before = running(h).peerId
        advanceTimeBy(3 * config.tickMs) // across midnight
        runCurrent()
        assertEquals(before, running(h).peerId, "the stable key held in memory carried on")
        assertEquals(0, h.keys.saves)
    }

    @Test
    fun `an error that ends a session starts the mesh again after a backoff, not never`() = runTest {
        val alice = KeyPair()
        val me = alice.pubKey.toHexKey()
        val h = harness(identity(alice))
        h.radio.failStarts = 1
        h.db.meshPreferencesDao().upsert(MeshPreferences(me, enabled = true))
        runCurrent()
        assertIs<MeshStatus.Off>(h.runtime.status.value)
        advanceTimeBy(5_000 + config.tickMs + 1) // the backoff, then a tick
        runCurrent()
        running(h)
        assertEquals(2, h.radio.starts)
    }
}
