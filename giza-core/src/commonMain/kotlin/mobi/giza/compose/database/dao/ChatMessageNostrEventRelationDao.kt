package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Upsert

@Dao
interface ChatMessageNostrEventRelationDao {

    @Upsert
    suspend fun upsert(chatMessageNostrEventRelation: mobi.giza.compose.database.model.ChatMessageNostrEventRelation)
}