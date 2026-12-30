package mobi.giza.compose.database.dao

import androidx.room3.Dao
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
}
