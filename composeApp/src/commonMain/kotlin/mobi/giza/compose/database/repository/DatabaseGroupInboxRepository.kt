package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.managers.GroupInboxManager
import mobi.giza.compose.managers.InboxAnnouncements
import mobi.giza.compose.repository.GroupInboxRepository

class DatabaseGroupInboxRepository(
    private val database: GizaDatabase,
    @Suppress("unused") private val scope: CoroutineScope,
) : GroupInboxRepository {
    override fun observeUnpublished(): Flow<List<GroupInboxPublication>> =
        database.groupInboxDao().observeUnpublished()

    override suspend fun markPublished(eventId: HexKey, at: Instant) =
        database.groupInboxDao().markPublished(eventId, at)

    override fun observeRoutes(userPublicKey: HexKey): Flow<List<GroupInboxRepository.Route>> =
        database.inboxKeyDao().observeHeldKeys(userPublicKey)
            .map { keys -> keys.groupBy({ it.chatRoomId }, { it.publicKey }).toSortedMap() }
            .distinctUntilChanged()
            .map { byRoom -> byRoom.map { (room, keys) -> GroupInboxRepository.Route(room, keys, InboxAnnouncements.relaysOf(database, room)) } }

    override suspend fun receive(wrap: Event, userPublicKey: HexKey): GroupInboxMessage? =
        GroupInboxManager.receive(database, wrap, userPublicKey)
}
