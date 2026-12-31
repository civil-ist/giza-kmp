package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
interface NostrEventRelayDao {

    @Upsert
    suspend fun upsert(nostrEventRelay: mobi.giza.compose.database.model.NostrEventRelay)

    /**
     * Records a relay that delivered an event already held, keeping the time it first did. A
     * gift wrap's arrivals are all kept, so a reader can tell whether a peer's inbox delivered
     * it or only a shared default did (docs/nip17-inbox-routing.md, Phase 0).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(nostrEventRelay: mobi.giza.compose.database.model.NostrEventRelay)

    /** The relays an event was seen on, oldest first. */
    @Query("SELECT relayURL FROM NostrEventRelay WHERE nostrEventId = :nostrEventId ORDER BY createdAt ASC")
    suspend fun getRelayUrls(nostrEventId: String): List<String>

}