package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.DatabaseStateEpoch

@Dao
interface DatabaseStateEpochDao {
    @Query("SELECT * FROM DatabaseStateEpoch WHERE id = 0")
    suspend fun get(): DatabaseStateEpoch?

    @Upsert
    suspend fun upsert(stateEpoch: DatabaseStateEpoch)
}
