package mobi.giza.compose.managers

import com.vitorpamplona.marmot.protocolCore.MarmotPublishObligationStore
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MarmotOutboundGate
import mobi.giza.compose.database.model.MarmotPublishObligation

/**
 * The publish gate's durable half, over the app's tables. See
 * [mobi.giza.compose.database.model.MarmotPublishObligation].
 */
class RoomPublishObligationStore(
    private val database: GizaDatabase,
) : MarmotPublishObligationStore {
    override suspend fun save(obligationId: HexKey, bytes: ByteArray) {
        database.withMonotonicStateAdvance {
            database.marmotPublishObligationDao().upsert(MarmotPublishObligation(obligationId, bytes))
        }
    }

    override suspend fun delete(obligationId: HexKey) {
        val deleted = database.withMonotonicStateAdvance(shouldAdvance = { it > 0 }) {
            database.marmotPublishObligationDao().delete(obligationId)
        }
        if (deleted > 0) {
            database.scrubFreedPages()
        }
    }

    override suspend fun loadAll(): List<ByteArray> =
        database.marmotPublishObligationDao().getAll().map { it.bytes }

    override suspend fun saveGate(groupId: HexKey, gate: String) {
        database.marmotPublishObligationDao().upsertGate(MarmotOutboundGate(groupId, gate))
    }

    override suspend fun deleteGate(groupId: HexKey) {
        database.marmotPublishObligationDao().deleteGate(groupId)
    }

    override suspend fun loadGates(): Map<HexKey, String> =
        database.marmotPublishObligationDao().getAllGates().associate { it.groupId to it.gate }
}
