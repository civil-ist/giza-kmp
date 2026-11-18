package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Upsert

@Dao
interface ChatMessageBroadcastNostrEventReceiptRelationDao {
    @Upsert
    suspend fun upsert(chatMessageBroadcastNostrEventReceiptRelation: mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation)
}