package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.NostrEventArrival

@Dao
interface NostrEventArrivalDao {
    /** The first arrival by a transport is the one kept. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(arrival: NostrEventArrival)

    @Query("SELECT * FROM NostrEventArrival WHERE nostrEventId IN (:nostrEventIds)")
    suspend fun getByEventIds(nostrEventIds: List<HexKey>): List<NostrEventArrival>
}
