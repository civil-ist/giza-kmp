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

    @Query("SELECT * FROM MarmotDeviceGroupBlob WHERE LOWER(ownerPublicKey) = :ownerLower AND name = :name")
    suspend fun getIgnoringOwnerCase(ownerLower: String, name: String): List<MarmotDeviceGroupBlob>

    @Query("SELECT * FROM MarmotDeviceGroupBlob WHERE LOWER(ownerPublicKey) = :ownerLower AND name >= :prefix AND name < :prefixEnd")
    suspend fun getByNameRange(ownerLower: String, prefix: String, prefixEnd: String): List<MarmotDeviceGroupBlob>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: MarmotDeviceGroupBlob)

    @Query("DELETE FROM MarmotDeviceGroupBlob WHERE ownerPublicKey = :ownerPublicKey AND name = :name")
    suspend fun delete(ownerPublicKey: String, name: String)

    @Query("DELETE FROM MarmotDeviceGroupBlob WHERE LOWER(ownerPublicKey) = :ownerLower AND name = :name")
    suspend fun deleteIgnoringOwnerCase(ownerLower: String, name: String)
}

@Dao
interface MarmotDeviceGroupStateDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(row: MarmotDeviceGroupState)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: MarmotDeviceGroupState)

    @Query("UPDATE MarmotDeviceGroupState SET state = :state WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateState(ownerPublicKey: String, nostrGroupId: String, state: ByteArray)

    @Query("UPDATE MarmotDeviceGroupState SET senderRatchet = :record WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateSenderRatchet(ownerPublicKey: String, nostrGroupId: String, record: ByteArray)

    @Query("UPDATE MarmotDeviceGroupState SET convergenceWindow = :window WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun updateConvergenceWindow(ownerPublicKey: String, nostrGroupId: String, window: ByteArray)

    @Query("SELECT * FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun get(ownerPublicKey: String, nostrGroupId: String): MarmotDeviceGroupState?

    @Query("SELECT * FROM MarmotDeviceGroupState WHERE LOWER(ownerPublicKey) = :ownerLower AND LOWER(nostrGroupId) = :groupIdLower")
    suspend fun getIgnoringCase(ownerLower: String, groupIdLower: String): List<MarmotDeviceGroupState>

    @Query("SELECT * FROM MarmotDeviceGroupState WHERE LOWER(ownerPublicKey) = :ownerLower")
    suspend fun getByOwner(ownerLower: String): List<MarmotDeviceGroupState>

    @Query("SELECT nostrGroupId FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey")
    suspend fun listGroups(ownerPublicKey: String): List<String>

    @Query("SELECT DISTINCT LOWER(nostrGroupId) FROM MarmotDeviceGroupState WHERE LOWER(ownerPublicKey) = :ownerLower")
    suspend fun listGroupsNormalized(ownerLower: String): List<String>

    @Query("SELECT nostrGroupId FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey")
    fun observeGroups(ownerPublicKey: String): Flow<List<String>>

    @Query("SELECT DISTINCT LOWER(nostrGroupId) FROM MarmotDeviceGroupState WHERE LOWER(ownerPublicKey) = :ownerLower")
    fun observeGroupsNormalized(ownerLower: String): Flow<List<String>>

    @Query("DELETE FROM MarmotDeviceGroupState WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun delete(ownerPublicKey: String, nostrGroupId: String)

    @Query("DELETE FROM MarmotDeviceGroupState WHERE LOWER(ownerPublicKey) = :ownerLower AND LOWER(nostrGroupId) = :groupIdLower")
    suspend fun deleteIgnoringCase(ownerLower: String, groupIdLower: String)
}

@Dao
interface MarmotDeviceGroupRetainedEpochDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: MarmotDeviceGroupRetainedEpoch)

    @Query("SELECT * FROM MarmotDeviceGroupRetainedEpoch WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId ORDER BY epoch")
    suspend fun get(ownerPublicKey: String, nostrGroupId: String): List<MarmotDeviceGroupRetainedEpoch>

    @Query("SELECT * FROM MarmotDeviceGroupRetainedEpoch WHERE LOWER(ownerPublicKey) = :ownerLower AND LOWER(nostrGroupId) = :groupIdLower ORDER BY epoch")
    suspend fun getIgnoringCase(ownerLower: String, groupIdLower: String): List<MarmotDeviceGroupRetainedEpoch>

    @Query("SELECT * FROM MarmotDeviceGroupRetainedEpoch WHERE ownerPublicKey = :ownerPublicKey ORDER BY nostrGroupId, epoch")
    suspend fun getByOwner(ownerPublicKey: String): List<MarmotDeviceGroupRetainedEpoch>

    @Query("SELECT * FROM MarmotDeviceGroupRetainedEpoch WHERE LOWER(ownerPublicKey) = :ownerLower ORDER BY LOWER(nostrGroupId), epoch")
    suspend fun getByOwnerIgnoringCase(ownerLower: String): List<MarmotDeviceGroupRetainedEpoch>

    @Query("DELETE FROM MarmotDeviceGroupRetainedEpoch WHERE ownerPublicKey = :ownerPublicKey AND nostrGroupId = :nostrGroupId")
    suspend fun delete(ownerPublicKey: String, nostrGroupId: String)

    @Query("DELETE FROM MarmotDeviceGroupRetainedEpoch WHERE LOWER(ownerPublicKey) = :ownerLower AND LOWER(nostrGroupId) = :groupIdLower")
    suspend fun deleteIgnoringCase(ownerLower: String, groupIdLower: String)
}
