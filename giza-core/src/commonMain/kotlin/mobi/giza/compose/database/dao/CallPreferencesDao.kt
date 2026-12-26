package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.CallPreferences

@Dao
interface CallPreferencesDao {
    @Query("SELECT * FROM CallPreferences WHERE userPublicKey = :userPublicKey")
    fun observe(userPublicKey: HexKey): Flow<CallPreferences?>

    @Query("SELECT * FROM CallPreferences WHERE userPublicKey = :userPublicKey")
    suspend fun get(userPublicKey: HexKey): CallPreferences?

    @Upsert
    suspend fun upsert(preferences: CallPreferences)
}
