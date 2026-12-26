package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
     * cancellation, a settling write that failed, a crash -- and one that is still moving is left be.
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
            )
        )

        assertEquals(2, repository.requeueStaleNegentropySynchronizeRequests(GroupBackfill.SAME_SECOND_PURPOSE, olderThan = now - kotlin.time.Duration.parse("10m")))

        assertEquals(
            mapOf(
                "cut-off" to "pending",
                "overwritten" to "pending",
                "in-flight" to "sent",
                "reconciled" to NegentropySettlement.COMPLETE,
                "refused" to NegentropySettlement.UNRESOLVED,
                "queued" to "pending",
                "other" to "sent",
            ),
            dao.getAll().associate { it.id to it.status },
        )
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
}
