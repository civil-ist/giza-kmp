package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.ExperimentalFeatures
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile

class MarmotProfileLifecycleJvmTest {
    private val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() = db.close()

    private fun enable(owner: KeyPair, token: Any) {
        db.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner.pubKey.toHexKey(),
            identityToken = token,
            factory = { database ->
                var isEngineActive: () -> Boolean = { true }
                val stores = DeviceGroupStores(database, owner.pubKey.toHexKey()) { isEngineActive() }
                MarmotEngine(
                    database = database,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = NostrSignerInternal(owner),
                            store = store,
                            messageStore = null,
                            keyPackageStore = stores.keyPackageRotation,
                            publisher = MarmotPublisher { _, _ -> true },
                            publishObligationStore = obligations,
                            deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                        )
                    },
                ).also { created -> isEngineActive = { created.isActive } }
            },
        )
    }

    @Test
    fun deviceGroupsAreOffUnlessExplicitlyEnabled() {
        val previous = ExperimentalFeatures.deviceGroupsOverride
        try {
            ExperimentalFeatures.deviceGroupsOverride = null
            assertFalse(ExperimentalFeatures.deviceGroups)
            ExperimentalFeatures.deviceGroupsOverride = false
            assertFalse(ExperimentalFeatures.deviceGroups)
        } finally {
            ExperimentalFeatures.deviceGroupsOverride = previous
        }
    }

    @Test
    fun profileTransitionsRetireOnlyOwnerScopedEngines() = runBlocking<Unit> {
        val default = db.marmotEngine
        db.prepareMarmotEngineForIdentity()
        assertSame(default, db.marmotEngine)

        val a = KeyPair()
        val tokenA = Any()
        enable(a, tokenA)
        val enabledA = db.marmotEngine
        assertNotSame(default, enabledA)
        enabledA.ensureRestored()
        enable(a, tokenA)
        assertSame(enabledA, db.marmotEngine)

        enable(a, Any())
        val replacementA = db.marmotEngine
        assertNotSame(enabledA, replacementA)
        assertFailsWith<IllegalStateException> { enabledA.ensureRestored() }
        assertFailsWith<IllegalStateException> { enabledA.store.listGroups() }
        assertFailsWith<IllegalStateException> { enabledA.gate.restore() }

        val b = KeyPair()
        enable(b, Any())
        val enabledB = db.marmotEngine
        assertNotSame(replacementA, enabledB)
        assertFailsWith<IllegalStateException> { replacementA.store.listGroups() }

        db.prepareMarmotEngineForIdentity()
        val restoredDefault = db.marmotEngine
        assertNotSame(default, restoredDefault)
        assertNull(restoredDefault.manager)
        assertFailsWith<IllegalStateException> { enabledB.ensureRestored() }
        assertFailsWith<IllegalStateException> { default.store.save("a".repeat(64), byteArrayOf(1)) }
    }

    @Test
    fun replacementEngineWaitsForInFlightTransitionAndFencesRetiredStores() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        enable(account, Any())
        val first = db.marmotEngine
        first.ensureRestored()
        val roomId = "c".repeat(64)
        val profileEventId = owner.take(32).padEnd(64, 'c')
        db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = owner, userName = "a", nostrEventId = profileEventId))
        db.chatRoomDao().upsert(
            ChatRoom(id = roomId, userPublicKey = owner, subject = "Hikers", description = null, mlsGroupState = null),
        )

        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failure = CompletableDeferred<Throwable?>()
        val inFlightScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val inFlight = inFlightScope.async {
                first.withStateTransition {
                    inside.complete(Unit)
                    release.await()
                    val caught = runCatching { first.store.save(roomId, byteArrayOf(1)) }.exceptionOrNull()
                    failure.complete(caught)
                }
            }
            inside.await()

            enable(account, Any())
            val second = db.marmotEngine
            val restoreTask = inFlightScope.async { second.ensureRestored() }
            kotlinx.coroutines.delay(50)
            assertFalse(restoreTask.isCompleted, "Replacement engine restored before retired engine drained")

            release.complete(Unit)
            inFlight.await()
            val thrown = failure.await()
            assertTrue(thrown is IllegalStateException, "Expected retired IllegalStateException, got $thrown")
            restoreTask.await()
        } finally {
            inFlightScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
        assertNull(db.chatRoomDao().getMlsGroupState(roomId))
        assertTrue(first.deviceStores != null)
        assertFailsWith<IllegalStateException> { first.deviceStores!!.mls.save("d".repeat(64), byteArrayOf(1)) }
        assertEqualsEmpty(db.marmotDeviceGroupStateDao().listGroups(owner))
    }

    @Test
    fun concurrentReplacementDrainsAtomicallyAndExcludesRetiredCaller() = runBlocking<Unit> {
        val account = KeyPair()
        enable(account, Any())
        val first = db.marmotEngine
        first.ensureRestored()

        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val inFlight = scope.async {
                first.withStateTransition {
                    inside.complete(Unit)
                    release.await()
                }
            }
            inside.await()

            // Atomic CAS slot swap immediately retires `first` and enqueues it in the same slot transition
            enable(account, Any())
            val second = db.marmotEngine
            assertNotSame(first, second)

            // Excluding the retired caller itself does not self-deadlock and keeps `first` queued for `second`
            withTimeout(2_000) { db.drainRetiredEngines(excluding = first) }
            assertFailsWith<IllegalStateException> { withTimeout(2_000) { first.ensureRestored() } }

            val restoreTask = scope.async { second.ensureRestored() }
            kotlinx.coroutines.delay(50)
            assertFalse(restoreTask.isCompleted, "Replacement engine must still drain retired `first`")

            release.complete(Unit)
            inFlight.await()
            withTimeout(5_000) { restoreTask.await() }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private fun assertEqualsEmpty(items: List<*>) {
        kotlin.test.assertTrue(items.isEmpty())
    }
}
