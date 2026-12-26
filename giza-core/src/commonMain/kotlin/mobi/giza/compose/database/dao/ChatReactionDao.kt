package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ChatReaction

@Dao
interface ChatReactionDao {

    @Query("SELECT * FROM ChatReaction WHERE chatRoomId = :chatRoomId ORDER BY createdAt ASC, eventId ASC")
    fun observeByChatRoomId(chatRoomId: String): Flow<List<ChatReaction>>

    @Query("SELECT * FROM ChatReaction WHERE chatRoomId = :chatRoomId ORDER BY createdAt ASC, eventId ASC")
    suspend fun getByChatRoomId(chatRoomId: String): List<ChatReaction>

    @Query(
        "SELECT * FROM ChatReaction " +
            "WHERE chatRoomId = :chatRoomId AND targetEventId = :targetEventId " +
            "AND reactorPublicKey = :reactorPublicKey"
    )
    suspend fun getByTargetAndReactor(
        chatRoomId: String,
        targetEventId: HexKey,
        reactorPublicKey: HexKey,
    ): List<ChatReaction>

    @Query("SELECT EXISTS(SELECT 1 FROM ChatReaction WHERE eventId = :eventId)")
    suspend fun existsByEventId(eventId: HexKey): Boolean

    @Upsert
    suspend fun upsert(reaction: ChatReaction)

    @Query(
        "DELETE FROM ChatReaction " +
            "WHERE chatRoomId = :chatRoomId AND eventId IN (:eventIds) " +
            "AND reactorPublicKey = :reactorPublicKey"
    )
    suspend fun deleteByEventIdsAndReactor(
        chatRoomId: String,
        eventIds: List<HexKey>,
        reactorPublicKey: HexKey,
    ): Int

    @Query("DELETE FROM ChatReaction WHERE eventId = :eventId")
    suspend fun deleteByEventId(eventId: HexKey): Int

    @Query("DELETE FROM ChatReaction WHERE targetEventId = :targetEventId")
    suspend fun deleteByTargetEventId(targetEventId: HexKey): Int

    @Query("DELETE FROM ChatReaction WHERE expiresAt IS NOT NULL AND expiresAt <= :now")
    suspend fun deleteExpired(now: Instant): Int

    @Query("UPDATE ChatReaction SET targetEventId = :newId WHERE LOWER(targetEventId) = LOWER(:oldId)")
    suspend fun rekeyTargetEventId(oldId: HexKey, newId: HexKey): Int

    @Query("UPDATE ChatReaction SET eventId = :newId WHERE LOWER(eventId) = LOWER(:oldId)")
    suspend fun rekeyEventId(oldId: HexKey, newId: HexKey): Int
}
