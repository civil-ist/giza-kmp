package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.DeliveryReceiptAsk
import mobi.giza.compose.database.model.DeliveryReceiptOwed
import mobi.giza.compose.database.model.DeliveryReceiptSetting
import kotlin.time.Instant

/** The setting and the owed receipts of docs/delivery-receipts.md, Phase 7. */
@Dao
interface DeliveryReceiptDao {

    @Query("SELECT enabled FROM DeliveryReceiptSetting WHERE userPublicKey = :userPublicKey")
    suspend fun getEnabled(userPublicKey: HexKey): Boolean?

    @Query("SELECT enabled FROM DeliveryReceiptSetting WHERE userPublicKey = :userPublicKey")
    fun observeEnabled(userPublicKey: HexKey): Flow<Boolean?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSetting(setting: DeliveryReceiptSetting)

    /** Owes a receipt, unless one is already owed or sent for that message. Returns -1 when it was. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOwed(owed: DeliveryReceiptOwed): Long

    @Query("SELECT * FROM DeliveryReceiptOwed WHERE userPublicKey = :userPublicKey AND sentAt IS NULL ORDER BY owedAt ASC, chatMessageId ASC")
    suspend fun getUnsent(userPublicKey: HexKey): List<DeliveryReceiptOwed>

    /** The oldest receipt still owed, which is what the batching window counts from. */
    @Query("SELECT MIN(owedAt) FROM DeliveryReceiptOwed WHERE userPublicKey = :userPublicKey AND sentAt IS NULL")
    fun observeOldestUnsent(userPublicKey: HexKey): Flow<Instant?>

    @Query("SELECT * FROM DeliveryReceiptOwed WHERE chatMessageId = :chatMessageId")
    suspend fun getByChatMessageId(chatMessageId: Long): DeliveryReceiptOwed?

    /** Settles debts: sent in [receiptEventId], or withheld when that is null (R2). */
    @Query(
        "UPDATE DeliveryReceiptOwed SET sentAt = :sentAt, receiptEventId = :receiptEventId " +
            "WHERE chatMessageId IN (:chatMessageIds) AND sentAt IS NULL"
    )
    suspend fun markSent(chatMessageIds: List<Long>, sentAt: Instant, receiptEventId: HexKey?): Int

    /** Everything still owed, dropped: what turning receipts off does to what was not sent yet. */
    @Query("DELETE FROM DeliveryReceiptOwed WHERE userPublicKey = :userPublicKey AND sentAt IS NULL")
    suspend fun dropUnsent(userPublicKey: HexKey): Int

    @Query("SELECT * FROM DeliveryReceiptAsk WHERE chatRoomId = :chatRoomId AND memberPublicKey = :memberPublicKey")
    suspend fun getAsk(chatRoomId: String, memberPublicKey: HexKey): DeliveryReceiptAsk?

    @Query("SELECT * FROM DeliveryReceiptAsk WHERE chatRoomId = :chatRoomId")
    suspend fun getAsks(chatRoomId: String): List<DeliveryReceiptAsk>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAsk(ask: DeliveryReceiptAsk)
}
