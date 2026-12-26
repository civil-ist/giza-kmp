package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Upsert

@Dao
interface NegentropySynchronizeResultDao {
    @Upsert
    suspend fun upsert(negentropySynchronizeResult: mobi.giza.compose.database.model.NegentropySynchronizeResult)
}