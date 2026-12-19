package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState

@Dao
interface MarmotDeviceGroupBlobDao {
    @Query("SELECT * FROM MarmotDeviceGroupBlob WHERE ownerPublicKey = :ownerPublicKey AND name = :name")
    suspend fun get(ownerPublicKey: String, name: String): MarmotDeviceGroupBlob?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: MarmotDeviceGroupBlob)

    @Query("DELETE FROM MarmotDeviceGroupBlob WHERE ownerPublicKey = :ownerPublicKey AND name = :name")
    suspend fun delete(ownerPublicKey: String, name: String)
}

@Dao
interface MarmotDeviceGroupStateDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(row: MarmotDeviceGroupState)

    @Query("UPDATE MarmotDeviceGroupState SET state = :state WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateState(ownerPublicKey: String, nostrGroupId: String, state: ByteArray)

    @Query("UPDATE MarmotDeviceGroupState SET senderRatchet = :record WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateSenderRatchet(ownerPublicKey: String, nostrGroupId: String, record: ByteArray)

    @Query("UPDATE MarmotDeviceGroupState SET convergenceWindow = :window WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateConvergenceWindow(ownerPublicKey: String, nostrGroupId: String, window: ByteArray)

    @Query("SELECT * FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun get(ownerPublicKey: String, nostrGroupId: String): MarmotDeviceGroupState?

    @Query("SELECT nostrGroupId FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey")
    suspend fun listGroups(ownerPublicKey: String): List<String>

    @Query("SELECT nostrGroupId FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey")
    fun observeGroups(ownerPublicKey: String): Flow<List<String>>

    @Query("DELETE FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun delete(ownerPublicKey: String, nostrGroupId: String)
}

@Dao
interface MarmotDeviceGroupRetainedEpochDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: MarmotDeviceGroupRetainedEpoch)

    @Query("SELECT * FROM MarmotDeviceGroupRetainedEpoch WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId ORDER BY epoch")
    suspend fun get(ownerPublicKey: String, nostrGroupId: String): List<MarmotDeviceGroupRetainedEpoch>

    @Query("DELETE FROM MarmotDeviceGroupRetainedEpoch WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun delete(ownerPublicKey: String, nostrGroupId: String)
}
