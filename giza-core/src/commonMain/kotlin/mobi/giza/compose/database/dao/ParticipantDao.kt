package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Delete
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.Participant

@Dao
interface ParticipantDao {
    @Query("SELECT * FROM Participant WHERE participantPublicKey = :participantPublicKey")
    suspend fun findParticipantByPublicKey(participantPublicKey: String): List<Participant>

    @Query("SELECT * FROM Participant WHERE chatRoomId = :chatRoomId")
    suspend fun findParticipantsByChatRoomId(chatRoomId: String): List<Participant>

    @Upsert
    suspend fun upsert(participants: List<Participant>)

    @Delete
    suspend fun delete(participants: List<Participant>)


    /**
     * [publicKey]'s hint in every room, set to the first relay of their inbox once it is known
     * (docs/nip17-inbox-routing.md, Phase 4). The number of rows changed.
     */
    @Query("UPDATE Participant SET relayHint = :relayHint WHERE lower(participantPublicKey) = lower(:publicKey) AND (relayHint IS NULL OR relayHint != :relayHint)")
    suspend fun updateRelayHint(publicKey: String, relayHint: String): Int
}
