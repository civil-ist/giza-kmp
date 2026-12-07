package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.FrostSigningSessionLedger

@Dao
interface FrostSigningSessionLedgerDao {
    @Query("SELECT stateAuthMac FROM FrostSigningSessionLedger WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getMac(sessionId: String): String?

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM FrostSigningSessionLedger l " +
            "LEFT JOIN FrostSigningSession s ON s.id = l.sessionId " +
            "WHERE s.id IS NULL" +
            ") OR EXISTS(" +
            "SELECT 1 FROM FrostSigningSession s " +
            "LEFT JOIN FrostSigningSessionLedger l ON l.sessionId = s.id " +
            "WHERE l.sessionId IS NULL" +
            ")",
    )
    suspend fun hasSessionSetDivergence(): Boolean

    @Upsert
    suspend fun upsert(entry: FrostSigningSessionLedger)

    @Query(
        "DELETE FROM FrostSigningSessionLedger " +
            "WHERE sessionId IN (SELECT id FROM FrostSigningSession WHERE chatRoomId = :chatRoomId)",
    )
    suspend fun deleteForChatRoomId(chatRoomId: String): Int
}
