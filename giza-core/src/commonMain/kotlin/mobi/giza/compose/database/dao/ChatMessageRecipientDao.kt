package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.ChatMessageRecipient
import kotlin.time.Instant

@Dao
interface ChatMessageRecipientDao {
    /**
     * Records who a message was for. A row already there is kept as it is: a send that is run
     * again must not wipe a confirmation the first one earned.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(recipients: List<ChatMessageRecipient>)

    @Query("SELECT * FROM ChatMessageRecipient WHERE chatMessageId = :chatMessageId ORDER BY recipientPublicKey")
    suspend fun getByChatMessageId(chatMessageId: Long): List<ChatMessageRecipient>

    /**
     * Confirms [recipientPublicKey] has [chatMessageId] (docs/delivery-receipts.md, D4), keeping
     * the first evidence seen. Returns the number of rows changed: zero when the message was not
     * for them or they were already confirmed.
     */
    @Query(
        "UPDATE ChatMessageRecipient SET confirmedAt = :confirmedAt, confirmedByEventId = :eventId, confirmedByKind = :kind " +
            "WHERE chatMessageId = :chatMessageId AND recipientPublicKey = :recipientPublicKey AND confirmedAt IS NULL"
    )
    suspend fun confirm(
        chatMessageId: Long,
        recipientPublicKey: HexKey,
        confirmedAt: Instant,
        eventId: HexKey,
        kind: Int,
    ): Int
}
