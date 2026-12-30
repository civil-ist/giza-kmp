package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.MeshPreferences

@Dao
interface MeshPreferencesDao {
    @Query("SELECT * FROM MeshPreferences WHERE userPublicKey = :userPublicKey")
    suspend fun get(userPublicKey: HexKey): MeshPreferences?

    @Query("SELECT * FROM MeshPreferences WHERE userPublicKey = :userPublicKey")
    fun observe(userPublicKey: HexKey): Flow<MeshPreferences?>

    @Upsert
    suspend fun upsert(preferences: MeshPreferences)

    /** The row with every default, unless there is one already. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDefaults(preferences: MeshPreferences)

    // One column each, so two changes at once never write back each other's stale row.

    @Query("UPDATE MeshPreferences SET enabled = :enabled WHERE userPublicKey = :userPublicKey")
    suspend fun setEnabled(userPublicKey: HexKey, enabled: Boolean)

    @Query("UPDATE MeshPreferences SET visibility = :visibility WHERE userPublicKey = :userPublicKey")
    suspend fun setVisibility(userPublicKey: HexKey, visibility: String)

    @Query("UPDATE MeshPreferences SET gateway = :gateway WHERE userPublicKey = :userPublicKey")
    suspend fun setGateway(userPublicKey: HexKey, gateway: Boolean)

    @Query("UPDATE MeshPreferences SET bitchatChat = :on WHERE userPublicKey = :userPublicKey")
    suspend fun setBitchatChat(userPublicKey: HexKey, on: Boolean)

    @Query("UPDATE MeshPreferences SET nearbyName = :name WHERE userPublicKey = :userPublicKey")
    suspend fun setNearbyName(userPublicKey: HexKey, name: String?)
}
