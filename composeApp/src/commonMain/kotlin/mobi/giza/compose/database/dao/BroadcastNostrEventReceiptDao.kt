package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface BroadcastNostrEventReceiptDao {
    @Query("SELECT * FROM BroadcastNostrEventReceipt")
    suspend fun  getAllBroadcastNostrEventReceipts(): List<mobi.giza.compose.database.model.BroadcastNostrEventReceipt>

    @Query("SELECT * FROM BroadcastNostrEventReceipt WHERE id = :id")
    fun getBroadcastNostrEventReceiptById(id: Long): Flow<mobi.giza.compose.database.model.BroadcastNostrEventReceipt?>

    @Query("SELECT * FROM BroadcastNostrEventReceipt WHERE nostrEventId = :nostrEventId")
    fun getBroadcastNostrEventReceiptByNostrEventId(nostrEventId: String): Flow<mobi.giza.compose.database.model.BroadcastNostrEventReceipt?>

    @Query(
        "SELECT * FROM BroadcastNostrEventReceipt " +
            "WHERE nostrEventId = :nostrEventId AND relayURL = :relayURL AND isAccepted = 1 " +
            "ORDER BY id ASC LIMIT 1"
    )
    suspend fun getAcceptedReceiptByEventAndRelay(
        nostrEventId: String,
        relayURL: String,
    ): mobi.giza.compose.database.model.BroadcastNostrEventReceipt?

    @Query(
        "SELECT EXISTS(SELECT 1 FROM BroadcastNostrEventReceipt " +
            "WHERE nostrEventId = :nostrEventId AND isAccepted = 1)"
    )
    suspend fun hasAcceptedReceiptForEvent(nostrEventId: String): Boolean

    @Upsert
    suspend fun upsert(broadcastNostrEventReceipt: mobi.giza.compose.database.model.BroadcastNostrEventReceipt): Long
}