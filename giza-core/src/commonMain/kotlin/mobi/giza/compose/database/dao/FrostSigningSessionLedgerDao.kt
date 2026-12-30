package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.FrostSigningSessionLedger

@Dao
interface FrostSigningSessionLedgerDao {
    @Query("SELECT stateAuthMac FROM FrostSigningSessionLedger WHERE sessionId = :sessionId AND userPublicKey = :userPublicKey LIMIT 1")
    suspend fun getMac(sessionId: String, userPublicKey: String): String?

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM FrostSigningSessionLedger l " +
            "LEFT JOIN FrostSigningSession s ON s.id = l.sessionId AND s.userPublicKey = l.userPublicKey " +
            "WHERE s.id IS NULL" +
            ") OR EXISTS(" +
            "SELECT 1 FROM FrostSigningSession s " +
            "LEFT JOIN FrostSigningSessionLedger l ON l.sessionId = s.id AND l.userPublicKey = s.userPublicKey " +
            "WHERE l.sessionId IS NULL" +
            ")",
    )
    suspend fun hasSessionSetDivergence(): Boolean

    @Upsert
    suspend fun upsert(entry: FrostSigningSessionLedger)

    @Query(
        "DELETE FROM FrostSigningSessionLedger " +
            "WHERE EXISTS (SELECT 1 FROM FrostSigningSession s WHERE s.chatRoomId = :chatRoomId " +
            "AND s.id = FrostSigningSessionLedger.sessionId AND s.userPublicKey = FrostSigningSessionLedger.userPublicKey)",
    )
    suspend fun deleteForChatRoomId(chatRoomId: String): Int
}
