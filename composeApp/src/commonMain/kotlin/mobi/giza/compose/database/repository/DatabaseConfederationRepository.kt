package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.managers.ConfederationManager
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.repository.ConfederationRepository

class DatabaseConfederationRepository(
    private val database: GizaDatabase,
    private val scope: CoroutineScope,
) : ConfederationRepository {
    override suspend fun record(event: Event): Boolean = ConfederationManager.record(database, event)

    override fun observeUnpublished(): Flow<List<ConfederationEvent>> =
        database.confederationDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.confederationDao().markPublished(eventId, at)

    override fun observeOpenProposalIds(): Flow<List<HexKey>> =
        database.confederationDao().observeProposals()
            .map { rows ->
                val now = Clock.System.now().epochSeconds
                rows.mapNotNull { ConfederationProposalEvent.parse(it.toEvent()) }
                    .filterNot { it.isExpiredAt(now) }
                    .map { it.id }
                    .sorted()
            }
            .distinctUntilChanged()

    override suspend fun relayHintsFor(proposalId: HexKey): List<String> =
        ConfederationManager.proposal(database, proposalId)?.groups?.mapNotNull { it.relayHint }?.distinct().orEmpty()
}
