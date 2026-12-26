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
import kotlin.time.Instant

/**
 * A crowded second's reconciliation is the only record of the events past a relay's cap in that
 * second: the page that queued it is done. So it is settled by how its exchange ended. One that
 * finished, and whose fetches are queued, is complete; one the relay would not reconcile is left as
 * unresolved, which says so; one cut off part-way stays `sent`, and the next run puts it back.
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
        NegentropySettlement.settle(repository, second(), Outcome.SETTLED, followUpsQueued = true)
        assertEquals(listOf("second-1" to NegentropySettlement.COMPLETE), repository.settled)
    }

    @Test
    fun `a crowded second the relay will not reconcile is kept as unresolved`() = runBlocking {
        val repository = Recording()
        NegentropySettlement.settle(repository, second(), Outcome.REFUSED, followUpsQueued = true)
        assertEquals(listOf("second-1" to NegentropySettlement.UNRESOLVED), repository.settled)
    }

    @Test
    fun `a crowded second cut off part-way, or whose fetches were not queued, is left to run again`() = runBlocking {
        val repository = Recording()
        NegentropySettlement.settle(repository, second(), Outcome.INTERRUPTED, followUpsQueued = true)
        NegentropySettlement.settle(repository, second(), Outcome.SETTLED, followUpsQueued = false)
        assertEquals(emptyList(), repository.settled)
    }

    @Test
    fun `another purpose's exchange is not settled here`() = runBlocking {
        val repository = Recording()
        NegentropySettlement.settle(repository, second(purpose = GroupBackfill.RECONCILE_PURPOSE), Outcome.SETTLED, followUpsQueued = true)
        assertEquals(emptyList(), repository.settled)
    }

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `a crowded second a previous run left sent is pending again, and nothing else is`() = runBlocking {
        val repository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))
        val dao = db.negentropySynchronizeRequestDao()
        dao.insert(
            listOf(
                second(id = "cut-off"),
                second(id = "reconciled"),
                second(id = "refused"),
                second(id = "other", purpose = GroupBackfill.RECONCILE_PURPOSE),
            )
        )
        repository.negentropySynchronizeRequestSettled(second(id = "reconciled"), NegentropySettlement.COMPLETE)
        repository.negentropySynchronizeRequestSettled(second(id = "refused"), NegentropySettlement.UNRESOLVED)

        assertEquals(1, repository.requeueStaleSentNegentropySynchronizeRequests(GroupBackfill.SAME_SECOND_PURPOSE))

        assertEquals(
            mapOf(
                "cut-off" to "pending",
                "reconciled" to NegentropySettlement.COMPLETE,
                "refused" to NegentropySettlement.UNRESOLVED,
                "other" to "sent",
            ),
            dao.getAll().associate { it.id to it.status },
        )
    }
}
