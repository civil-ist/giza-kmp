package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.repository.GroupInboxRepository

class DatabaseGroupInboxRepository(
    private val database: GizaDatabase,
    @Suppress("unused") private val scope: CoroutineScope,
) : GroupInboxRepository {
    override fun observeUnpublished(): Flow<List<GroupInboxPublication>> =
        database.groupInboxDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.groupInboxDao().markPublished(eventId, at)
}
