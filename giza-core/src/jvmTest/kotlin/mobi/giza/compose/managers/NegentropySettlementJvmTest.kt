package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.RelayRepository
import okio.Path.Companion.toPath
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.managers.NegentropySettlement.Outcome
import mobi.giza.compose.nostr.GroupBackfill
import mobi.giza.compose.repository.NostrRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A crowded second's reconciliation is the only record of the events past a relay's cap in that
 * second: the page that queued it is done. So it is settled by how its exchange ended. One that
 * finished, and whose fetches are queued, is complete; one the relay would not reconcile is left as
 * unresolved, which says so; one cut off part-way stays `sent` until the sweep puts it back.
 */
class NegentropySettlementJvmTest {

    private class Recording(
        private val delegate: NostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
    ) : NostrRepository by delegate {
        val settled = mutableListOf<Pair<String, String>>()

        override suspend fun negentropySynchronizeRequestSettled(
            negentropySynchronizeRequest: NegentropySynchronizeRequest,
            status: String,
        ) {
            settled += negentropySynchronizeRequest.id to status
        }
    }

    private fun second(purpose: String = GroupBackfill.SAME_SECOND_PURPOSE, id: String = "second-1", status: String = "sent") =
        NegentropySynchronizeRequest(
            id = id,
            purpose = purpose,
            status = status,
            relayURL = "wss://relay.example",
            level = 0,
            synchronizationFilter = SynchronizationFilter(
                kinds = arrayOf(GroupEvent.KIND),
                tags = mapOf("h" to listOf("a".repeat(64))),
                since = Instant.fromEpochSeconds(1_700_000_000),
                until = Instant.fromEpochSeconds(1_700_000_000),
            ),
        )

    @Test
    fun `a crowded second that reconciled and queued its fetches is complete`() = runBlocking {
        val repository = Recording()
        assertFalse(NegentropySettlement.settle(repository, second(), Outcome.SETTLED, followUpsQueued = true))
        assertEquals(listOf("second-1" to NegentropySettlement.COMPLETE), repository.settled)
    }

    @Test
    fun `a crowded second the relay will not reconcile is kept as unresolved`() = runBlocking {
        val repository = Recording()
        assertFalse(NegentropySettlement.settle(repository, second(), Outcome.REFUSED, followUpsQueued = true))
        assertEquals(listOf("second-1" to NegentropySettlement.UNRESOLVED), repository.settled)
    }

    @Test
    fun `a crowded second cut off part-way, or whose fetches were not queued, is to be run again`() = runBlocking {
        val repository = Recording()
        assertTrue(NegentropySettlement.settle(repository, second(), Outcome.INTERRUPTED, followUpsQueued = true))
        assertTrue(NegentropySettlement.settle(repository, second(), Outcome.SETTLED, followUpsQueued = false))
        assertEquals(emptyList(), repository.settled)
    }

    @Test
    fun `another purpose's exchange is not settled here`() = runBlocking {
        val repository = Recording()
        assertFalse(NegentropySettlement.settle(repository, second(purpose = GroupBackfill.RECONCILE_PURPOSE), Outcome.INTERRUPTED, followUpsQueued = true))
        assertEquals(emptyList(), repository.settled)
    }

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    /**
     * The fetches a reconciliation queues are its owner's. Without an owner they were stamped with
     * whichever identity was active when they were queued: after a switch, the new one's, which
     * the old one's pump never drains.
     */
    @Test
    fun `a reconciliation's fetches are its owner's, five hundred ids apiece`() {
        val owner = "f".repeat(64)
        val needIds = (0 until 1_001).map { it.toString().padStart(64, '0') }

        val fetches = SynchronizationEngine.fetchesFor(second().copy(ownerPublicKey = owner), needIds)

        assertEquals(listOf(500, 500, 1), fetches.map { it.synchronizationFilters.single().ids!!.size })
        assertEquals(setOf(owner), fetches.map { it.ownerPublicKey }.toSet())
        assertEquals(setOf(GroupBackfill.SAME_SECOND_PURPOSE), fetches.map { it.purpose }.toSet())
    }

    /**
     * Recovery reads the row, not memory: a crowded second that has sat neither pending nor settled
     * for longer than any exchange lasts is pending again, however it got there -- a timeout, a
     * cancellation, a settling write that failed, a crash -- and one that is still moving, or that an
     * exchange still holds, is left be.
     */
    @Test
    fun `a crowded second neither pending nor settled for too long is pending again`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        val now = kotlin.time.Clock.System.now()
        val long = now - kotlin.time.Duration.parse("1h")
        fun row(id: String, status: String, at: Instant, purpose: String = GroupBackfill.SAME_SECOND_PURPOSE) =
            second(id = id, status = status, purpose = purpose).copy(createdAt = at, updatedAt = at)
        dao.insert(
            listOf(
                row("cut-off", "sent", long),
                row("overwritten", "processed", long),
                row("in-flight", "sent", now),
                row("reconciled", NegentropySettlement.COMPLETE, long),
                row("refused", NegentropySettlement.UNRESOLVED, long),
                row("queued", "pending", long),
                row("other", "sent", long, purpose = GroupBackfill.RECONCILE_PURPOSE),
                row("held", "sent", long),
            )
        )

        assertEquals(
            2,
            repository.requeueStaleNegentropySynchronizeRequests(
                GroupBackfill.SAME_SECOND_PURPOSE,
                olderThan = now - kotlin.time.Duration.parse("10m"),
                excluding = setOf("held"),
            ),
        )

        assertEquals(
            mapOf(
                "cut-off" to "pending",
                "overwritten" to "pending",
                "in-flight" to "sent",
                "reconciled" to NegentropySettlement.COMPLETE,
                "refused" to NegentropySettlement.UNRESOLVED,
                "queued" to "pending",
                "other" to "sent",
                "held" to "sent",
            ),
            dao.getAll().associate { it.id to it.status },
        )

        // Once nothing holds it, it goes back like the rest: the usual sweep, with nothing live.
        assertEquals(1, repository.requeueStaleNegentropySynchronizeRequests(GroupBackfill.SAME_SECOND_PURPOSE, olderThan = now - kotlin.time.Duration.parse("10m")))
        assertEquals("pending", dao.getAll().single { it.id == "held" }.status)
    }

    /**
     * A crowded second's row is settled by how its exchange ended and by nothing else. An event saved
     * through it used to write the whole row back as processed -- with the timestamps it had before
     * it was claimed -- which neither the settling nor the recovery that looks for `sent` could see.
     */
    @Test
    fun `an event saved through a crowded second leaves its row as it was`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        val claimedAt = kotlin.time.Clock.System.now()
        val claimed = second(id = "claimed", status = "sent").copy(updatedAt = claimedAt)
        dao.insert(listOf(claimed))
        val author = com.vitorpamplona.quartz.nip01Core.crypto.KeyPair()
        val signed = com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync(author)
            .sign<com.vitorpamplona.quartz.nip01Core.core.Event>(1_700_000_000, 1, emptyArray(), "hello")
        val event = mobi.giza.compose.database.model.NostrEvent(
            id = signed.id, pubKey = signed.pubKey, kind = signed.kind, tags = signed.tags,
            content = signed.content, sig = signed.sig, createdAt = Instant.fromEpochSeconds(signed.createdAt),
        )

        repository.saveNostrEvent(event, second(id = "claimed", status = "pending"), listOf("wss://relay.example"), author)

        val row = dao.getAll().single { it.id == "claimed" }
        assertEquals("sent", row.status)
        assertEquals(claimedAt.epochSeconds, row.updatedAt.epochSeconds, "its timestamps are the claim's, as stored")
    }

    /**
     * A crowded second sits claimed from the moment its row is taken until its exchange has a
     * subscription slot, and a backlog can keep it waiting past the sweep's window. The sweep used to
     * put such a row back to pending under the exchange still waiting for it, and the pump opened a
     * second one beside it on the same subscription id: whichever closed first closed both.
     */
    @Test
    fun `the sweep leaves a crowded second whose exchange is still waiting for a slot`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        dao.insert(listOf(second(id = "waiting", status = "pending")))
        val waiting = CompletableDeferred<String>()
        val never = CompletableDeferred<Unit>()
        withEngine(repository, beforeSlot = { request -> waiting.complete(request.id); never.await() }) { engine ->
            assertEquals("waiting", withTimeout(20.seconds) { waiting.await() })
            assertEquals("sent", dao.getAll().single().status, "claimed")

            // However long it has waited, a sweep now finds it held by an exchange of this process.
            assertEquals(0, engine.requeueStaleSameSecond(olderThan = kotlin.time.Clock.System.now() + 1.hours))

            assertEquals("sent", dao.getAll().single().status)
        }
    }

    /**
     * A page retried while its crowded second's exchange is still waiting asks for that second again:
     * the same row, pending under a fresh uuid, and a second exchange beside the first. The two used to
     * share one mark, so the first to end unmarked the other, and the sweep could put its row back
     * under it.
     */
    @Test
    fun `a crowded second asked again while its first exchange waits stays held until both have ended`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        val first = second(id = "again", status = "pending")
        dao.insert(listOf(first))
        val arrived = Channel<String>(Channel.UNLIMITED)
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        fun gate(uuid: String) = gates.computeIfAbsent(uuid) { CompletableDeferred() }
        val ended = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        fun end(uuid: String) = ended.computeIfAbsent(uuid) { CompletableDeferred() }
        withEngine(
            repository,
            beforeSlot = { request -> arrived.send(request.uuid); gate(request.uuid).await() },
            afterExchange = { uuid -> end(uuid).complete(Unit) },
        ) { engine ->
            assertEquals(first.uuid, withTimeout(20.seconds) { arrived.receive() })

            val again = second(id = "again", status = "pending")
            repository.queueNegentropySynchronizeRequest(listOf(again))
            assertEquals(again.uuid, withTimeout(20.seconds) { arrived.receive() })

            gate(first.uuid).completeExceptionally(CancellationException("the first exchange ends"))
            withTimeout(20.seconds) { end(first.uuid).await() }

            assertEquals(0, engine.requeueStaleSameSecond(olderThan = kotlin.time.Clock.System.now() + 1.hours))
            assertEquals("sent" to again.uuid, dao.getAll().single().let { it.status to it.uuid })
        }
    }

    /**
     * Settling is the attempt's own: an exchange whose row was asked for again since its claim records
     * nothing over the new attempt, which has its own exchange to settle it.
     */
    @Test
    fun `an exchange settles only the attempt it was claimed for`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        val first = second(id = "again", status = "sent")
        dao.insert(listOf(first))
        val again = second(id = "again", status = "pending")
        dao.insert(listOf(again))

        NegentropySettlement.settle(repository, first, Outcome.SETTLED, followUpsQueued = true)
        assertEquals("pending" to again.uuid, dao.getAll().single().let { it.status to it.uuid })

        NegentropySettlement.settle(repository, again.copy(status = "sent"), Outcome.REFUSED, followUpsQueued = true)
        assertEquals(NegentropySettlement.UNRESOLVED, dao.getAll().single().status)
    }

    private suspend fun withEngine(
        repository: DatabaseNostrRepository,
        beforeSlot: suspend (NegentropySynchronizeRequest) -> Unit,
        afterExchange: (String) -> Unit = {},
        block: suspend (SynchronizationEngine) -> Unit,
    ) {
        val key = PrivateKey(ByteVector32("04".repeat(32)))
        val dir = kotlin.io.path.createTempDirectory("negentropy-sweep").toFile()
        val identity = Identity.readOnly(
            id = key.publicKey().xOnly().toWalletId(),
            nostrPublicKey = key.nostrPublicKeyHex(),
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("u.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("i.preferences_pb").path.toPath() }),
        )
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activeIdentity = MutableStateFlow<Identity?>(null)
        val engine = SynchronizationEngine(
            activeIdentityStateFlow = activeIdentity,
            nostrRepository = repository,
            chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
            relayRepository = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<mobi.giza.compose.database.model.Relay>> = flowOf(emptyList())
            },
            scope = engineScope,
        )
        engine.beforeSubscriptionSlotForTest = beforeSlot
        engine.afterSameSecondExchangeForTest = afterExchange
        // Only now, so no exchange starts before the hooks are in place.
        activeIdentity.value = identity
        try {
            block(engine)
        } finally {
            engineScope.cancelAndJoin()
            dir.deleteRecursively()
        }
    }
}
