package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
interface ChatMessageBroadcastNostrEventReceiptRelationDao {
    @Query(
        "SELECT * FROM ChatMessageBroadcastNostrEventReceiptRelation " +
            "WHERE chatMessageId = :chatMessageId AND broadcastNostrEventReceiptId = :broadcastNostrEventReceiptId " +
            "LIMIT 1"
    )
    suspend fun getByChatMessageAndReceipt(
        chatMessageId: Long,
        broadcastNostrEventReceiptId: Long,
    ): mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation?

    @Upsert
    suspend fun upsert(chatMessageBroadcastNostrEventReceiptRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation)
}