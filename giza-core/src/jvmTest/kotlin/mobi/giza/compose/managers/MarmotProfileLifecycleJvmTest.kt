package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.IdentityTransitionCoordinator
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class MarmotProfileLifecycleJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    private fun signingIdentity(key: KeyPair): Identity {
        val priv = PrivateKey(ByteVector32(checkNotNull(key.privKey)))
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
    fun supportedIdentityWithoutOptInStaysInactiveUntilOptedIn() = runBlocking<Unit> {
        val key = KeyPair()
        val id = signingIdentity(key)
        val activeIdentity = MutableStateFlow<Identity?>(null)
        var engineFactoryCalls = 0
        val coordinator = IdentityTransitionCoordinator(
            activeIdentity = activeIdentity,
            databaseProvider = { db },
            engineFactory = { owner, _, database ->
                engineFactoryCalls++
                var isEngineActive: () -> Boolean = { true }
                val stores = DeviceGroupStores(database, owner) { isEngineActive() }
                MarmotEngine(
                    database = database,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = NostrSignerInternal(key),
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

        coordinator.transitionActiveIdentity(id)
        assertEquals(id, activeIdentity.value)
        assertNull(db.deviceGroupOwner)
        assertNull(coordinator.activeDeviceGroupRouter.value)
        assertEquals(0, engineFactoryCalls)

        coordinator.setDeviceGroupOptIn(id.nostrPublicKey, true)
        assertEquals(id.nostrPublicKey, db.deviceGroupOwner)
        assertNotNull(coordinator.activeDeviceGroupRouter.value)
        assertEquals(1, engineFactoryCalls)

        coordinator.setDeviceGroupOptIn(id.nostrPublicKey, false)
        assertNull(db.deviceGroupOwner)
        assertNull(coordinator.activeDeviceGroupRouter.value)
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

    @Test
    fun wipeDataFencesEngineCreationUntilScrubCompletes() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        enable(account, Any())
        val initial = db.marmotEngine
        initial.ensureRestored()

        val roomId = "e".repeat(64)
        val profileEventId = owner.take(32).padEnd(64, 'e')
        db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = owner, userName = "a", nostrEventId = profileEventId))
        db.chatRoomDao().upsert(
            ChatRoom(id = roomId, userPublicKey = owner, subject = "Wipe", description = null, mlsGroupState = "mls-state"),
        )

        val enteredFinalize = CompletableDeferred<Unit>()
        val releaseWipe = CompletableDeferred<Unit>()
        db.beforeWipeFinalizeForTest = {
            enteredFinalize.complete(Unit)
            releaseWipe.await()
        }
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val wipeJob = scope.async { db.wipeData() }
            withTimeout(5_000) { enteredFinalize.await() }

            // Engine creation MUST remain fenced until wipeData completes its final scrub/slot exit
            assertFailsWith<IllegalStateException> { db.marmotEngine }
            assertNull(db.chatRoomDao().getMlsGroupState(roomId))

            releaseWipe.complete(Unit)
            withTimeout(5_000) { wipeJob.await() }
        } finally {
            db.beforeWipeFinalizeForTest = null
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }

        assertNull(db.chatRoomDao().getMlsGroupState(roomId))
        val afterWipe = db.marmotEngine
        assertNotSame(initial, afterWipe)
        afterWipe.ensureRestored()
    }

    @Test
    fun concurrentIdentityTransitionsKeepActiveIdentityAndEngineAligned() = runBlocking<Unit> {
        val idA = signingIdentity(KeyPair())
        val idB = signingIdentity(KeyPair())
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val coordinator = IdentityTransitionCoordinator(
            activeIdentity = activeIdentity,
            databaseProvider = { db },
            engineFactory = { owner, _, database ->
                var isEngineActive: () -> Boolean = { true }
                val stores = DeviceGroupStores(database, owner) { isEngineActive() }
                MarmotEngine(database = database, deviceStores = stores).also { isEngineActive = { it.isActive } }
            },
        )
        coordinator.setDeviceGroupOptIn(idA.nostrPublicKey, true)
        coordinator.setDeviceGroupOptIn(idB.nostrPublicKey, true)

        val preparedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val pauseOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        coordinator.onSlotPreparedForTest = {
            if (pauseOnce.compareAndSet(true, false)) {
                preparedA.complete(Unit)
                runBlocking { releaseA.await() }
            }
        }

        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val taskA = scope.async { coordinator.transitionActiveIdentity(idA) }
            withTimeout(5_000) { preparedA.await() }

            val taskB = scope.async { coordinator.transitionActiveIdentity(idB) }
            kotlinx.coroutines.delay(50)
            assertFalse(taskB.isCompleted, "Concurrent transition must wait for serialized slot+identity lock")
            assertEquals(idA.nostrPublicKey, db.deviceGroupOwner)

            releaseA.complete(Unit)
            withTimeout(5_000) {
                taskA.await()
                taskB.await()
            }
            assertEquals(idB, activeIdentity.value)
            assertEquals(idB.nostrPublicKey, db.deviceGroupOwner)

            coordinator.onSlotPreparedForTest = null
            val racers = (0 until 50).map { i ->
                scope.async {
                    coordinator.transitionActiveIdentity(if (i % 2 == 0) idA else idB)
                }
            }
            withTimeout(5_000) { racers.awaitAll() }
            assertEquals(activeIdentity.value?.nostrPublicKey, db.deviceGroupOwner)
        } finally {
            coordinator.onSlotPreparedForTest = null
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun queuedStateTransitionFailsClosedAfterRetirementAndDrain() = runBlocking<Unit> {
        val account = KeyPair()
        enable(account, Any())
        val first = db.marmotEngine
        first.ensureRestored()

        val entered = CompletableDeferred<Unit>()
        val queuedEnteredLockPath = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var ranQueued = false
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val holder = scope.async {
                first.withStateTransition {
                    entered.complete(Unit)
                    release.await()
                }
            }
            withTimeout(5_000) { entered.await() }

            // Prove `queued` clears the entry `check(active)` before `enable()` retires `first`
            first.afterStateTransitionEntryCheckForTest = { queuedEnteredLockPath.complete(Unit) }
            val queued = scope.async {
                runCatching {
                    first.withStateTransition {
                        ranQueued = true
                    }
                }.exceptionOrNull()
            }
            withTimeout(5_000) { queuedEnteredLockPath.await() }
            kotlinx.coroutines.yield()

            enable(account, Any())
            val second = db.marmotEngine
            val restoreSecond = scope.async { second.ensureRestored() }
            kotlinx.coroutines.delay(50)
            assertFalse(restoreSecond.isCompleted)

            release.complete(Unit)
            holder.await()
            val thrown = withTimeout(5_000) { queued.await() }
            assertTrue(thrown is IllegalStateException, "Expected retired IllegalStateException, got $thrown")
            assertFalse(ranQueued)
            withTimeout(5_000) { restoreSecond.await() }
        } finally {
            first.afterStateTransitionEntryCheckForTest = null
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun awaitDrainedWaitsForSideEffectsAndFencesQueuedSideEffects() = runBlocking<Unit> {
        val account = KeyPair()
        enable(account, Any())
        val first = db.marmotEngine
        first.ensureRestored()

        val entered = CompletableDeferred<Unit>()
        val queuedEnteredLockPath = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var ranQueued = false
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
        )
        try {
            val holder = scope.async {
                first.withSideEffectsForTest {
                    entered.complete(Unit)
                    release.await()
                }
            }
            withTimeout(5_000) { entered.await() }

            // Prove `queued` clears the entry `check(active)` before `enable()` retires `first`
            first.afterSideEffectsEntryCheckForTest = { queuedEnteredLockPath.complete(Unit) }
            val queued = scope.async {
                runCatching {
                    first.withSideEffectsForTest {
                        ranQueued = true
                    }
                }.exceptionOrNull()
            }
            withTimeout(5_000) { queuedEnteredLockPath.await() }
            kotlinx.coroutines.yield()

            enable(account, Any())
            val second = db.marmotEngine
            val restoreSecond = scope.async { second.ensureRestored() }
            kotlinx.coroutines.delay(50)
            assertFalse(restoreSecond.isCompleted, "Replacement engine must drain active sideEffectsMutex")

            release.complete(Unit)
            holder.await()
            val thrown = withTimeout(5_000) { queued.await() }
            assertTrue(thrown is IllegalStateException, "Expected retired IllegalStateException, got $thrown")
            assertFalse(ranQueued)
            withTimeout(5_000) { restoreSecond.await() }
        } finally {
            first.afterSideEffectsEntryCheckForTest = null
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun compareAndTransitionActiveIdentityPreparesEngineAndRejectsStaleExpected() = runBlocking<Unit> {
        val idA = signingIdentity(KeyPair())
        val idB = signingIdentity(KeyPair())
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val coordinator = IdentityTransitionCoordinator(
            activeIdentity = activeIdentity,
            databaseProvider = { db },
            engineFactory = { owner, _, database ->
                var isEngineActive: () -> Boolean = { true }
                val stores = DeviceGroupStores(database, owner) { isEngineActive() }
                MarmotEngine(database = database, deviceStores = stores).also { isEngineActive = { it.isActive } }
            },
        )
        coordinator.setDeviceGroupOptIn(idA.nostrPublicKey, true)
        coordinator.setDeviceGroupOptIn(idB.nostrPublicKey, true)

        assertTrue(coordinator.compareAndTransitionActiveIdentity(null, idA))
        assertEquals(idA, activeIdentity.value)
        assertEquals(idA.nostrPublicKey, db.deviceGroupOwner)
        val engineA = db.marmotEngine

        // Stale expected `null` must not touch idA's active identity or engine
        assertFalse(coordinator.compareAndTransitionActiveIdentity(null, idB))
        assertEquals(idA, activeIdentity.value)
        assertEquals(idA.nostrPublicKey, db.deviceGroupOwner)
        assertSame(engineA, db.marmotEngine)

        // Matching expected `idA` atomically clears activeIdentity and retires engineA
        assertTrue(coordinator.compareAndTransitionActiveIdentity(idA, null))
        assertNull(activeIdentity.value)
        assertNull(db.deviceGroupOwner)
        assertFailsWith<IllegalStateException> { engineA.ensureRestored() }
    }

    private fun assertEqualsEmpty(items: List<*>) {
        kotlin.test.assertTrue(items.isEmpty())
    }
}
