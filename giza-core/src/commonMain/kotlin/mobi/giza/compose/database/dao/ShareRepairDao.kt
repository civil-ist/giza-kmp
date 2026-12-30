package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import mobi.giza.compose.database.model.ShareRepairMessage
import mobi.giza.compose.database.model.ShareRepairSession

/** Share repairs (docs/frost-share-refresh.md, Phase 10). Read through `ShareRepairManager`. */
@Dao
interface ShareRepairDao {
    @Query("SELECT * FROM ShareRepairSession WHERE id = :id")
    suspend fun getSessionById(id: String): ShareRepairSession?

    @Query("SELECT * FROM ShareRepairSession WHERE dkgSessionId = :dkgSessionId ORDER BY createdAt DESC")
    suspend fun getSessionsForKey(dkgSessionId: String): List<ShareRepairSession>

    @Query("SELECT * FROM ShareRepairSession WHERE userPublicKey = :userPublicKey AND stage NOT IN ('COMPLETE', 'FAILED') ORDER BY createdAt ASC")
    suspend fun getRunningSessionsFor(userPublicKey: HexKey): List<ShareRepairSession>

    @Upsert
    suspend fun upsert(session: ShareRepairSession)

    @Upsert
    suspend fun upsert(message: ShareRepairMessage)

    @Query("SELECT * FROM ShareRepairMessage WHERE sessionId = :sessionId AND kind = :kind")
    suspend fun getMessagesByKind(sessionId: String, kind: Kind): List<ShareRepairMessage>
}
