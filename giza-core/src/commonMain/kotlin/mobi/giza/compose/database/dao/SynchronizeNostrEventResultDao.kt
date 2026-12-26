package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Upsert

@Dao
interface SynchronizeNostrEventResultDao {
    @Upsert
    suspend fun upsert(synchronizeNostrEventResult: mobi.giza.compose.database.model.SynchronizeNostrEventResult)
}