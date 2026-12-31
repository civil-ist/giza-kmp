package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert

@Dao
interface ChatMessageNostrEventRelationDao {

    @Upsert
    suspend fun upsert(chatMessageNostrEventRelation: mobi.giza.compose.database.model.ChatMessageNostrEventRelation)

    /** The lines a wrap carries, so a broadcast added later still counts towards their delivery. */
    @Query("SELECT chatMessageId FROM ChatMessageNostrEventRelation WHERE nostrEventId = :nostrEventId")
    suspend fun getChatMessageIdsByNostrEventId(nostrEventId: String): List<Long>
}